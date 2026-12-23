"""应用服务层单元测试（对齐原 Java 测试）。"""
from __future__ import annotations

import shutil
import tempfile
import time
import unittest
from pathlib import Path

from app import config, db, deps
from app.services.account_scope import AccountScope
from app.services.account_service import AccountService
from app.services.blacklist_service import BlacklistService
from app.services.boss_service import BossService
from app.services.config_service import ConfigService
from app.services.delivery_stats_service import DeliveryStatsService
from app.services.liepin_service import LiepinService
from app.services.local_filter_service import LocalFilterService
from app.services.platform_state_store import PlatformStateStore
from app.services.zhilian_service import ZhilianService
from app.workers.service.live_activity_store import LiveActivityStore
from app.workers.service.start_cooldown import StartCooldown


class _BaseCase(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.mkdtemp(prefix="offerpilot-test-")
        self.tmp = Path(self._tmp)
        self.db_path = self.tmp / "test.db"
        db.set_db_path(self.db_path)
        deps.reset()

    def tearDown(self):
        deps.reset()
        db.set_db_path(None)
        shutil.rmtree(self._tmp, ignore_errors=True)

    def copy_template(self) -> Path:
        target = self.tmp / "offerpilot.db"
        shutil.copy2(config.DB_TEMPLATE_RESOURCE, target)
        db.set_db_path(target)
        return target


class AccountServiceTest(_BaseCase):
    def setUp(self):
        super().setUp()
        db.execute_script(
            "CREATE TABLE config (id INTEGER PRIMARY KEY AUTOINCREMENT, config_key TEXT, config_value TEXT);"
            "CREATE TABLE cookie (id INTEGER PRIMARY KEY AUTOINCREMENT, platform VARCHAR(50), cookie_value TEXT, "
            "remark TEXT, created_at DATETIME, updated_at DATETIME);"
            "CREATE UNIQUE INDEX idx_cookie_platform ON cookie(platform);"
            "INSERT INTO cookie(platform,cookie_value,remark) VALUES('boss','[{\"name\":\"bst\"}]','旧登录态');")
        self.account_service = AccountService()
        self.account_service.init()

    def test_migrates_legacy_cookie(self):
        boss = self.account_service.get_active("boss")
        self.assertIsNotNone(boss)
        self.assertEqual(AccountService.DEFAULT_NAME, boss["name"])
        self.assertEqual('[{"name":"bst"}]', boss["cookieValue"])
        self.assertTrue(AccountService.is_default_profile(boss))
        for platform in ("liepin", "zhilian"):
            self.assertIsNotNone(self.account_service.get_active(platform), platform)

    def test_create_and_activate(self):
        second = self.account_service.create("boss", "副号", "", "测试")
        self.assertFalse(second["active"])
        self.assertFalse(AccountService.is_default_profile(second))
        self.assertEqual(f"-a{second['id']}", second["profileDir"])
        self.assertTrue(self.account_service.activate(second["id"]))
        self.assertEqual(second["id"], self.account_service.get_active("boss")["id"])
        active_count = db.query_scalar(
            "SELECT COUNT(*) FROM account WHERE platform='boss' AND is_active=1", default=0)
        self.assertEqual(1, active_count)

    def test_cookie_targets_active_account_only(self):
        default_id = self.account_service.get_active("boss")["id"]
        second = self.account_service.create("boss", "副号", "", "")
        self.account_service.activate(second["id"])
        self.assertTrue(self.account_service.save_cookie("boss", "[new]", "切号后保存"))
        self.assertEqual("[new]", self.account_service.get(second["id"])["cookieValue"])
        self.assertEqual('[{"name":"bst"}]', self.account_service.get(default_id)["cookieValue"])
        self.assertTrue(self.account_service.clear_cookie("boss", "logout"))
        self.assertEqual("", self.account_service.get(second["id"])["cookieValue"])

    def test_delete_guards(self):
        default_id = self.account_service.get_active("boss")["id"]
        second = self.account_service.create("boss", "副号", "", "")
        self.assertFalse(self.account_service.delete(default_id))
        self.assertTrue(self.account_service.delete(second["id"]))
        third = self.account_service.create("boss", "第三个", "", "")
        self.account_service.activate(third["id"])
        self.account_service.activate(default_id)
        self.assertTrue(self.account_service.delete(third["id"]))
        self.assertFalse(self.account_service.delete(default_id))

    def test_state_isolation_between_accounts(self):
        scope = AccountScope(self.account_service)
        store = PlatformStateStore(config_service=None, account_scope=scope)
        # 迁移阶段 config 表存在，ConfigService 读取空值
        store.init()
        default_id = self.account_service.get_active("boss")["id"]
        store.save_run_state("boss", "finished", 1, 2, "默认号跑完")
        self.assertEqual("默认号跑完", store.read_run_state("boss").reason)
        second = self.account_service.create("boss", "副号", "", "")
        self.account_service.activate(second["id"])
        self.assertIsNone(store.read_run_state("boss"))
        store.save_ban("boss", 9999, "副号被封")
        self.assertEqual(9999, store.read_ban("boss").untilTs)
        self.assertEqual("副号被封", store.read_ban("boss").reason)
        self.account_service.activate(default_id)
        self.assertIsNone(store.read_ban("boss"))

    def test_risk_guard_state_is_account_scoped(self):
        from app.workers.utils.risk_guard import RiskGuard

        default_id = self.account_service.get_active("liepin")["id"]
        scope = AccountScope(self.account_service)
        store = PlatformStateStore(config_service=None, account_scope=scope)
        store.init()

        guard = RiskGuard("liepin", "猎聘", state_store=store)
        self.assertEqual(1.0, guard.slowdown_factor)
        guard.note_verify_hit()
        guard.on_delivered()
        guard.on_delivered()
        self.assertAlmostEqual(1.25, guard.slowdown_factor)
        self.assertEqual(2, guard.recent_delivery_count())

        # 同一账号新一轮：降速倍率与小时窗口都从账号级状态恢复
        fresh = RiskGuard("liepin", "猎聘", state_store=store)
        self.assertAlmostEqual(1.25, fresh.slowdown_factor)
        self.assertEqual(2, fresh.recent_delivery_count())
        fresh.reset()
        self.assertAlmostEqual(1.25, fresh.slowdown_factor)
        self.assertEqual(2, fresh.recent_delivery_count())

        # 切换副号：状态完全独立，不被默认号的验证降速/小时窗口影响
        second = self.account_service.create("liepin", "猎聘副号", "", "")
        self.account_service.activate(second["id"])
        other = RiskGuard("liepin", "猎聘", state_store=store)
        self.assertEqual(1.0, other.slowdown_factor)
        self.assertEqual(0, other.recent_delivery_count())
        other.note_verify_hit()
        other.note_verify_hit()
        self.assertAlmostEqual(1.5625, other.slowdown_factor)

        # 切回默认号：仍是默认号自己的状态
        self.account_service.activate(default_id)
        back = RiskGuard("liepin", "猎聘", state_store=store)
        self.assertAlmostEqual(1.25, back.slowdown_factor)
        self.assertEqual(2, back.recent_delivery_count())

    def test_legacy_ban_fallback_not_inherited_by_second_account(self):
        default_id = self.account_service.get_active("boss")["id"]
        scope = AccountScope(self.account_service)
        store = PlatformStateStore(config_service=None, account_scope=scope)
        store.init()
        until = int(time.time() * 1000) + 60_000
        db.execute(
            "INSERT INTO config(config_key, config_value) VALUES('BAN_COOLDOWN_boss', ?)",
            (f"{until}|旧平台封禁",),
        )
        # 默认账号可读到旧 config 兜底
        self.assertIsNotNone(store.read_ban("boss"))
        # 副号不应继承旧平台级封禁
        second = self.account_service.create("boss", "Boss副号", "", "")
        self.account_service.activate(second["id"])
        self.assertIsNone(store.read_ban("boss"))
        self.account_service.activate(default_id)
        self.assertIsNotNone(store.read_ban("boss"))

    def test_ban_cooldown_memory_is_account_scoped(self):
        default_id = self.account_service.get_active("boss")["id"]
        scope = AccountScope(self.account_service)
        store = PlatformStateStore(config_service=None, account_scope=scope)
        store.init()
        cooldown = StartCooldown(config_service=None, platform_state_store=store,
                                 account_service=self.account_service, account_scope=scope)
        cooldown.mark_banned("boss", 3_600_000, "A 号被封")
        self.assertGreater(cooldown.ban_remaining_ms("boss"), 0)
        second = self.account_service.create("boss", "副号", "", "")
        self.account_service.activate(second["id"])
        self.assertEqual(0, cooldown.ban_remaining_ms("boss"))
        self.account_service.activate(default_id)
        self.assertGreater(cooldown.ban_remaining_ms("boss"), 0)


class PlatformStateStoreTest(_BaseCase):
    def setUp(self):
        super().setUp()
        db.execute_script(
            "CREATE TABLE config (id INTEGER PRIMARY KEY AUTOINCREMENT, config_key TEXT, config_value TEXT)")
        self.store = PlatformStateStore()
        self.store.init()

    def test_read_write_run_state(self):
        self.assertIsNone(self.store.read_run_state("boss"))
        self.store.save_run_state("boss", "running", 1000, 0, "原因里有|竖线也原样保留")
        st = self.store.read_run_state("boss")
        self.assertEqual("running", st.state)
        self.assertEqual(1000, st.startedAt)
        self.assertEqual("原因里有|竖线也原样保留", st.reason)

    def test_upsert_overwrites(self):
        self.store.save_run_state("boss", "running", 1000, 0, "")
        self.store.save_run_state("boss", "finished", 1000, 2000, "done")
        st = self.store.read_run_state("boss")
        self.assertEqual("finished", st.state)
        self.assertEqual(2000, st.finishedAt)
        self.assertEqual(1, db.query_scalar("SELECT COUNT(*) FROM platform_run_state WHERE platform='boss'"))

    def test_clear_ban(self):
        self.store.save_ban("zhilian", int(time.time() * 1000) + 60_000, "403")
        self.assertIsNotNone(self.store.read_ban("zhilian"))
        self.store.clear_ban("zhilian")
        self.assertIsNone(self.store.read_ban("zhilian"))

    def test_migrates_legacy_config(self):
        db.execute("INSERT INTO config(config_key, config_value) VALUES('TASK_STATE_liepin', ?)",
                   ("stopped|1111|2222|手动停止|原因带竖线",))
        db.execute("INSERT INTO config(config_key, config_value) VALUES('BAN_COOLDOWN_liepin', ?)",
                   ("9999|账号被限制|原因",))
        fresh = PlatformStateStore()
        fresh.init()
        st = fresh.read_run_state("liepin")
        self.assertEqual("stopped", st.state)
        self.assertEqual(1111, st.startedAt)
        self.assertEqual("手动停止|原因带竖线", st.reason)
        ban = fresh.read_ban("liepin")
        self.assertEqual(9999, ban.untilTs)
        self.assertEqual("账号被限制|原因", ban.reason)


class BlacklistScopeTest(_BaseCase):
    def setUp(self):
        super().setUp()
        self.copy_template()
        self.svc = BlacklistService()

    def test_scope_of(self):
        from app.services.blacklist_service import scope_of
        self.assertEqual(["all", "boss"], scope_of("boss"))
        self.assertEqual(["all", "liepin"], scope_of("liepin"))
        self.assertEqual(["all", "zhilian"], scope_of("zhilian"))
        for p in (None, "", "  ", "all"):
            self.assertEqual(["all", "boss", "liepin", "zhilian"], scope_of(p))

    def test_add_writes_global_and_dedupes(self):
        self.assertTrue(self.svc.add("zhilian", "job", " 全栈 "))
        rows = db.query_all("SELECT * FROM boss_blacklist WHERE value='全栈'")
        self.assertEqual(1, len(rows))
        self.assertEqual("all", rows[0]["platform"])
        self.assertFalse(self.svc.add("boss", "job", "全栈"))
        self.assertTrue(self.svc.exists("liepin", "job", "全栈"))

    def test_unified_view_dedupes_and_removes_all_copies(self):
        # 模拟存量：三个平台各一份
        for p in ("boss", "liepin", "zhilian"):
            db.execute("INSERT INTO boss_blacklist(platform, type, value) VALUES(?,?,?)", (p, "company", "外包"))
        db.execute("INSERT INTO boss_blacklist(platform, type, value) VALUES('zhilian','job','JAVA')")
        db.execute("INSERT INTO boss_blacklist(platform, type, value) VALUES('zhilian','job','java')")
        rows = self.svc.list("all", None)
        values = [r["value"].strip().lower() for r in rows if r["value"].strip() == "外包"]
        self.assertEqual(1, len(values))
        target = next(r for r in rows if r["value"].strip() == "外包")
        self.assertTrue(self.svc.remove_by_id("all", target["id"]))
        left = db.query_all("SELECT * FROM boss_blacklist WHERE value='外包'")
        self.assertEqual(0, len(left))
        # 平台视图范围只含全局 + 本平台，不会串入其它平台历史词
        liepin_companies = self.svc.get_values("liepin", "company")
        self.assertNotIn("java", {v.lower() for v in liepin_companies})


class QuotaAndConfigTest(_BaseCase):
    def setUp(self):
        super().setUp()
        self.copy_template()
        deps.reset()
        from app import bootstrap
        bootstrap.initialize_services()

    def test_boss_quota_is_per_account(self):
        today = time.strftime("%Y-%m-%d")
        yesterday = time.strftime("%Y-%m-%d", time.localtime(time.time() - 86400))

        def insert(updated_at, status, account_key):
            db.execute(
                "INSERT INTO boss_data(encrypt_id, delivery_status, updated_at, account_key) VALUES(?,?,?,?)",
                (f"e{time.time_ns()}", status, updated_at, account_key))

        insert(f"{today}T10:00:00", "已投递", None)
        insert(f"{today}T10:00:00", "已投递", None)
        insert(f"{today}T10:00:00", "已投递", "boss")
        insert(f"{today}T10:00:00", "重复沟通", "boss")
        insert(f"{yesterday}T22:00:00", "已投递", "boss")
        scope = AccountScope(deps.get_account_service())
        boss_service = BossService(account_scope=scope)
        self.assertEqual(3, boss_service.count_delivered_today())
        backup = deps.get_account_service().create("boss", "备用号", "", "")
        deps.get_account_service().activate(backup["id"])
        self.assertEqual(0, boss_service.count_delivered_today())
        insert(f"{today}T10:00:00", "已投递", f"boss#{backup['id']}")
        self.assertEqual(1, boss_service.count_delivered_today())
        default = next(a for a in deps.get_account_service().list("boss")
                       if AccountService.is_default_profile(a))
        deps.get_account_service().activate(default["id"])
        self.assertEqual(3, boss_service.count_delivered_today())

    def test_zhilian_quota_is_per_account(self):
        today = time.strftime("%Y-%m-%d")
        main = deps.get_account_service().get_active("zhilian")
        second = deps.get_account_service().create("zhilian", "副号B", "", "")
        for i in range(100):
            db.execute("INSERT INTO zhilian_data(job_id, delivery_status, update_time, account_key) VALUES(?,?,?,?)",
                       (f"j{i}", "已投递", f"{today}T10:00:00", f"zhilian#{second['id']}"))
        scope = AccountScope(deps.get_account_service())
        svc = ZhilianService(account_scope=scope)
        self.assertEqual(0, svc.count_delivered_today())
        deps.get_account_service().activate(second["id"])
        self.assertEqual(100, svc.count_delivered_today())
        deps.get_account_service().activate(main["id"])
        db.execute("INSERT INTO zhilian_data(job_id, delivery_status, update_time, account_key) VALUES(?,?,?,?)",
                   ("jm", "已投递", f"{today}T11:00:00", None))
        self.assertEqual(1, svc.count_delivered_today())

    def test_boss_config_load_and_selective_save(self):
        svc = BossService(account_scope=AccountScope(deps.get_account_service()))
        svc.ensure_repeat_chat_column()
        first = svc.get_first_config()
        self.assertIsNotNone(first)
        cfg = svc.load_boss_config()
        self.assertIn("Agent", cfg.keywords)
        self.assertTrue(len(cfg.city_code) > 0 and all(str(c).isdigit() for c in cfg.city_code))
        self.assertTrue(cfg.repeat_chat_messages)
        saved = svc.save_or_update_first_selective({"allowRepeatChat": 1, "repeatChatMessages": "第一条\n第二条"})
        self.assertEqual(1, saved["allowRepeatChat"])
        self.assertEqual("第一条\n第二条", saved["repeatChatMessages"])
        saved2 = svc.save_or_update_first_selective({})
        self.assertEqual(1, saved2["allowRepeatChat"])
        self.assertEqual("第一条\n第二条", saved2["repeatChatMessages"])
        saved3 = svc.save_or_update_first_selective({"allowRepeatChat": 0, "repeatChatMessages": ""})
        self.assertEqual(0, saved3["allowRepeatChat"])
        self.assertEqual("", saved3["repeatChatMessages"])

    def test_boss_repeat_chat_column_migration_keeps_data(self):
        tmp2 = self.tmp / "legacy.db"
        db.set_db_path(tmp2)
        db.execute_script("CREATE TABLE boss_config (id INTEGER PRIMARY KEY, say_hi TEXT);"
                          "INSERT INTO boss_config VALUES (1, '原有招呼语');")
        svc = BossService()
        svc.ensure_repeat_chat_column()
        row = db.query_one("SELECT say_hi, allow_repeat_chat FROM boss_config WHERE id=1")
        self.assertEqual("原有招呼语", row["say_hi"])
        self.assertEqual(0, row["allow_repeat_chat"])
        db.execute("UPDATE boss_config SET allow_repeat_chat=1, repeat_chat_messages='用户编辑的消息' WHERE id=1")
        svc.ensure_repeat_chat_column()
        row = db.query_one("SELECT allow_repeat_chat, repeat_chat_messages FROM boss_config WHERE id=1")
        self.assertEqual(1, row["allow_repeat_chat"])
        self.assertEqual("用户编辑的消息", row["repeat_chat_messages"])

    def test_city_whitelist_names_for_three_platforms(self):
        boss_svc = BossService(account_scope=AccountScope(deps.get_account_service()))
        boss_svc.save_or_update_first_selective({"keywords": '["Agent"]', "cityCode": "[北京,容城县]"})
        self.assertEqual(["北京", "容城县"], boss_svc.load_boss_config().city_names)

        deps.get_liepin_service().save_or_update_first_selective({"keywords": '["Agent"]', "city": "上海,容城县"})
        self.assertEqual(["上海", "容城县"], ConfigService().get_liepin_config().city_names)

        deps.get_zhilian_service().save_or_update_first_selective({"keywords": "Agent", "cityCode": "530,130629"})
        self.assertEqual(["北京", "容城县"], ConfigService().get_zhilian_config().city_names)

    def test_city_whitelist_disabled_when_unlimited(self):
        boss_svc = BossService(account_scope=AccountScope(deps.get_account_service()))
        boss_svc.save_or_update_first_selective({"keywords": '["Agent"]', "cityCode": "[不限]"})
        self.assertIsNone(boss_svc.load_boss_config().city_names)

        deps.get_liepin_service().save_or_update_first_selective({"keywords": '["Agent"]', "city": "不限"})
        self.assertIsNone(ConfigService().get_liepin_config().city_names)

        deps.get_zhilian_service().save_or_update_first_selective({"keywords": "Agent", "cityCode": "0"})
        self.assertIsNone(ConfigService().get_zhilian_config().city_names)

    def test_boss_load_config_area_filter_and_codes(self):
        svc = BossService(account_scope=AccountScope(deps.get_account_service()))
        svc.save_or_update_first_selective({
            "keywords": '["Agent"]', "cityCode": "[北京,容城县]", "experience": "[3-5年]",
            "degree": "[本科]", "salary": "[20-50K]", "jobType": "不限",
            "deadStatus": '["今日活跃"]'})
        cfg = svc.load_boss_config()
        self.assertIn("101090200", cfg.city_code)
        self.assertIn("容城县", cfg.area_filter)
        self.assertEqual(["101090200"], cfg.area_filter_scope)
        self.assertTrue(all(c.isdigit() for c in cfg.city_code))

    def test_liepin_config_build(self):
        deps.get_liepin_service().save_or_update_first_selective({
            "keywords": '["Agent","大模型"]', "city": "上海,容城县",
            "salaryCode": "15$30", "blacklist": "外包,某公司", "sendResume": 1})
        cs = ConfigService()
        cfg = cs.get_liepin_config()
        self.assertEqual(["Agent", "大模型"], cfg.keywords)
        self.assertIn("140030", cfg.city_code)
        self.assertNotIn("130629", cfg.city_code)
        self.assertEqual(["容城县"], cfg.area_filter)
        self.assertEqual(["140030"], cfg.area_filter_scope)
        self.assertEqual("15$30", cfg.salary)
        self.assertTrue(cfg.send_resume)
        self.assertIn("外包", cfg.blacklist)

    def test_zhilian_config_build(self):
        deps.get_zhilian_service().save_or_update_first_selective({
            "keywords": "Agent,大模型", "cityCode": "538,130629", "salary": "不限",
            "experience": "3-5年", "degree": "本科"})
        cs = ConfigService()
        cfg = cs.get_zhilian_config()
        self.assertEqual(["Agent", "大模型"], cfg.keywords)
        self.assertIn("570", cfg.city_code)
        self.assertNotIn("130629", cfg.city_code)
        self.assertEqual(["容城县"], cfg.area_filter)
        self.assertEqual(["570"], cfg.area_filter_scope)
        self.assertEqual("0", cfg.salary)
        self.assertEqual("3-5年", cfg.experience)

    def test_delivery_stats_counts_epoch_millis(self):
        from datetime import date, datetime, timedelta
        today = date.today()
        today_str = today.isoformat()
        yesterday_str = (today - timedelta(days=1)).isoformat()
        today_eight = int(datetime(today.year, today.month, today.day, 8, 0).timestamp() * 1000)
        yesterday_noon = int((datetime(today.year, today.month, today.day, 12, 0) - timedelta(days=1)).timestamp() * 1000)
        db.execute("INSERT INTO boss_data(delivery_status, updated_at) VALUES('已投递', ?)", (f"{today_str}T10:00:00",))
        db.execute("INSERT INTO boss_data(delivery_status, updated_at) VALUES('已投递', ?)", (f"{yesterday_str}T10:00:00",))
        db.execute("INSERT INTO boss_data(delivery_status, updated_at) VALUES('未投递', ?)", (f"{today_str}T11:00:00",))
        db.execute("INSERT INTO liepin_data(job_id, delivered, update_time) VALUES(1, 1, ?)", (f"{today_str}T09:00:00",))
        db.execute("INSERT INTO liepin_data(job_id, delivered, update_time) VALUES(2, 1, ?)", (yesterday_noon,))
        db.execute("INSERT INTO liepin_data(job_id, delivered, update_time) VALUES(3, 1, ?)", (today_eight,))
        db.execute("INSERT INTO liepin_data(job_id, delivered, update_time) VALUES(4, 0, ?)", (f"{today_str}T00:00:00",))
        db.execute("INSERT INTO zhilian_data(job_id, delivery_status, update_time) VALUES('a','已投递',?)",
                   (f"{today_str}T12:00:00",))
        db.execute("INSERT INTO zhilian_data(job_id, delivery_status, update_time) VALUES('b','已投递',?)",
                   (f"{yesterday_str}T12:00:00",))

        class FakeTaskState:
            def last_run(self, platform):
                return None

        svc = DeliveryStatsService(task_state_store=FakeTaskState(), live_activity_store=LiveActivityStore())
        ov = svc.overview()
        self.assertEqual(1, ov["today"]["byPlatform"]["boss"])
        self.assertEqual(2, ov["today"]["byPlatform"]["liepin"])
        self.assertEqual(1, ov["today"]["byPlatform"]["zhilian"])
        self.assertEqual(4, ov["today"]["total"])
        self.assertEqual(2, ov["total"]["byPlatform"]["boss"])
        self.assertEqual(3, ov["total"]["byPlatform"]["liepin"])
        self.assertEqual(2, ov["total"]["byPlatform"]["zhilian"])
        self.assertEqual(7, ov["total"]["total"])


class LocalFilterServiceTest(_BaseCase):
    def test_default_row_and_split(self):
        svc = LocalFilterService()
        svc.ensure_table_exists()
        data = svc.get()
        self.assertEqual(0, data["relevance"])
        self.assertEqual("", data["relevanceInclude"])
        saved = svc.save({"degree": "本科", "salaryMin": 15, "salaryMax": 30, "relevance": 1})
        self.assertEqual("本科", svc.get()["degree"])
        self.assertEqual(15, svc.get()["salaryMin"])
        self.assertEqual(["本科", "5000-9999人", "不限"], LocalFilterService.split("本科,5000-10000人,不限"))

    def test_options_union_of_three_platforms(self):
        svc = LocalFilterService()
        svc.ensure_table_exists()
        opts = svc.options()
        # 学历：BOSS/猎聘/智联并集
        self.assertIn("博士", opts["degree"])
        self.assertIn("中专/中技", opts["degree"])
        # 经验：三平台不同叫法都在（BOSS 在校生/应届毕业生/经验不限，猎聘 应届生/1年以内，智联 1年以下）
        for name in ("不限", "经验不限", "在校生", "应届生", "应届毕业生", "1年以内", "1年以下", "3-5年"):
            self.assertIn(name, opts["experience"])
        # 公司规模：三平台不同档位都在
        for name in ("0-20人", "20人以下", "1-49人", "20-99人", "1000-2000人", "2000-5000人",
                     "5000-10000人", "1000-9999人", "10000人以上"):
            self.assertIn(name, opts["companySize"])
        # 活跃度：三平台不同文案都在
        for name in ("在线", "今日活跃", "一日内活跃", "三日内活跃", "一天以内", "三天以内", "一周以内", "一个月以内"):
            self.assertIn(name, opts["activity"])

        # 每个选项都要标注平台来源，且展示用选项与平台映射保持一致
        platforms = svc.option_platforms()
        for key in ("degree", "experience", "companySize", "activity"):
            self.assertEqual(set(opts[key]), set(platforms[key].keys()))
            for name in opts[key]:
                self.assertTrue(platforms[key][name], f"{key}/{name} 缺少平台标注")
        self.assertEqual(["BOSS", "猎聘"], platforms["degree"]["博士"])
        self.assertEqual(["BOSS", "猎聘", "智联"], platforms["degree"]["本科"])
        self.assertEqual(["BOSS"], platforms["experience"]["在校生"])
        self.assertEqual(["猎聘"], platforms["experience"]["应届生"])
        self.assertEqual(["BOSS"], platforms["experience"]["应届毕业生"])
        self.assertEqual(["BOSS", "智联"], platforms["experience"]["经验不限"])
        self.assertEqual(["猎聘"], platforms["experience"]["1年以内"])
        self.assertEqual(["BOSS", "智联"], platforms["experience"]["1年以下"])
        self.assertEqual(["BOSS", "猎聘", "智联"], platforms["experience"]["3-5年"])
        self.assertEqual(["BOSS"], platforms["companySize"]["0-20人"])
        self.assertEqual(["智联"], platforms["companySize"]["20人以下"])
        self.assertEqual(["猎聘"], platforms["companySize"]["1-49人"])
        self.assertEqual(["BOSS", "智联"], platforms["companySize"]["20-99人"])
        self.assertEqual(["BOSS", "猎聘"], platforms["companySize"]["100-499人"])
        self.assertEqual(["智联"], platforms["activity"]["在线"])
        self.assertEqual(["BOSS", "智联"], platforms["activity"]["今日活跃"])
        self.assertEqual(["BOSS"], platforms["activity"]["一日内活跃"])
        self.assertEqual(["BOSS"], platforms["activity"]["三日内活跃"])
        self.assertEqual(["猎聘"], platforms["activity"]["一天以内"])
        self.assertEqual(["猎聘"], platforms["activity"]["一个月以内"])

    def test_legacy_default_directions_migrated_to_unlimited(self):
        svc = LocalFilterService()
        svc.ensure_table_exists()
        db.execute(
            "UPDATE local_filter_config SET relevance=1, relevance_include=? WHERE id=1",
            ("Agent,智能体,大模型,LLM,RAG,AI应用",),
        )
        svc.ensure_table_exists()
        data = svc.get()
        self.assertEqual(0, data["relevance"])
        self.assertEqual("", data["relevanceInclude"])
        # 用户自定义方向词不会被迁移清掉
        db.execute(
            "UPDATE local_filter_config SET relevance=1, relevance_include=? WHERE id=1",
            ("Python,后端",),
        )
        svc.ensure_table_exists()
        data = svc.get()
        self.assertEqual(1, data["relevance"])
        self.assertEqual("Python,后端", data["relevanceInclude"])


if __name__ == "__main__":
    unittest.main()
