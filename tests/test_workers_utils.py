"""Worker 工具函数单元测试。"""
from __future__ import annotations

import time
import unittest
from datetime import datetime, timedelta, timezone

from app.workers.utils import activity_freshness, job_location, job_relevance, local_filter_matcher, search_combos
from app.workers.utils.account_block_guard import (
    is_blocked_url, is_verify_url, parse_restore_time_from_text, short_url,
)
from app.workers.utils.risk_config import RiskConfig, int_from, long_from
from app.workers.utils.risk_guard import RiskGuard
from app.workers.service.reject_phrases import clean_company_name, is_rejection, is_usable_company_name
from app.services.account_scope import AccountScope
from app.services.account_service import AccountService
from app.services.platform_state_store import PlatformStateStore
from app.workers.service.start_cooldown import StartCooldown
from app.services.boss_service import BossService


class LocalFilterMatcherTest(unittest.TestCase):
    def test_degree(self):
        self.assertTrue(local_filter_matcher.match_degree(["本科"], "本科"))
        self.assertTrue(local_filter_matcher.match_degree(["本科"], "统招本科"))
        self.assertFalse(local_filter_matcher.match_degree(["本科"], "大专"))
        # 本地判定选什么就命中什么：只选具体学历时，岗位写“学历不限”不通过
        self.assertFalse(local_filter_matcher.match_degree(["本科"], "学历不限"))
        self.assertTrue(local_filter_matcher.match_degree(["本科", "不限"], "学历不限"))
        self.assertTrue(local_filter_matcher.match_degree(["不限"], "不限"))
        self.assertFalse(local_filter_matcher.match_degree(["不限"], "本科"))
        self.assertTrue(local_filter_matcher.match_degree(["本科"], "Python"))  # 读不到学历不误杀

    def test_experience(self):
        self.assertTrue(local_filter_matcher.match_experience(["3-5年"], "3-5年"))
        self.assertTrue(local_filter_matcher.match_experience(["3-5年"], "1-3年"))
        self.assertTrue(local_filter_matcher.match_experience(["3-5年"], "5-10年"))  # 区间端点相交
        self.assertFalse(local_filter_matcher.match_experience(["3-5年"], "10年以上"))
        self.assertTrue(local_filter_matcher.match_experience(["不限"], "经验不限"))
        # 本地判定选什么就命中什么：只选具体年限时，岗位写“经验不限”不通过
        self.assertFalse(local_filter_matcher.match_experience(["3-5年"], "经验不限"))
        self.assertFalse(local_filter_matcher.match_experience(["3-5年"], "不限"))
        self.assertTrue(local_filter_matcher.match_experience(["3-5年", "不限"], "经验不限"))
        # 岗位年限读不到也放行
        self.assertTrue(local_filter_matcher.match_experience(["3-5年"], ""))

    def test_scale(self):
        self.assertTrue(local_filter_matcher.match_company_size(["5000-9999人"], "5000-10000人"))
        self.assertTrue(local_filter_matcher.match_company_size(["100-499人"], "100-499人"))
        self.assertFalse(local_filter_matcher.match_company_size(["1-49人"], "100-499人"))

    def test_salary(self):
        self.assertEqual([15, 25], local_filter_matcher.salary_span("15-25K·14薪"))
        self.assertEqual([15, 30], local_filter_matcher.salary_span("1.5-3万"))
        self.assertEqual([8, 12], local_filter_matcher.salary_span("8000-12000元"))
        self.assertTrue(local_filter_matcher.match_salary(15, 25, "20-30K"))
        self.assertFalse(local_filter_matcher.match_salary(15, 25, "30-50K"))
        self.assertTrue(local_filter_matcher.match_salary(15, 25, "薪资面议"))


class JobRelevanceTest(unittest.TestCase):
    def test_direction_whitelist(self):
        self.assertIsNone(job_relevance.direction_skip_reason("大模型应用工程师", ["Agent", "大模型"]))
        self.assertEqual("岗位标题未命中投递方向",
                         job_relevance.direction_skip_reason("Java开发工程师", ["Agent", "大模型"]))
        self.assertIsNone(job_relevance.direction_skip_reason("任意岗位", []))


class ActivityFreshnessTest(unittest.TestCase):
    def test_levels(self):
        self.assertEqual(activity_freshness.ONLINE, activity_freshness.level("13分钟前在线 + 周一活跃"))
        self.assertEqual(activity_freshness.TODAY, activity_freshness.level("今日活跃"))
        self.assertEqual(activity_freshness.THREE_DAYS, activity_freshness.level("3日内活跃"))
        self.assertEqual(activity_freshness.WEEK, activity_freshness.level("本周活跃"))
        self.assertEqual(activity_freshness.STALE, activity_freshness.level("本月活跃"))
        self.assertEqual(activity_freshness.UNKNOWN, activity_freshness.level("张三"))
        self.assertTrue(activity_freshness.within("刚刚活跃", activity_freshness.THREE_DAYS))
        self.assertFalse(activity_freshness.within("本月活跃", activity_freshness.THREE_DAYS))


class SearchCombosTest(unittest.TestCase):
    def test_expand(self):
        combos = search_combos.expand(["Agent", "RAG"], ["上海", "北京"], ["3-5年"], [], ["今日"], ["1", "2"])
        # 城市在外层：2 城 × 2 词 × 1 经 × 1 学 × 1 活 × 2 薪 = 8
        self.assertEqual(8, len(combos))
        self.assertEqual("上海", combos[0].city)
        self.assertEqual("Agent", combos[0].keyword)
        self.assertEqual(7, combos[-1].index)
        self.assertEqual(["1", "2"], search_combos.split_salary_values("1;2"))
        self.assertEqual([], search_combos.split_salary_values("不限"))
        empty = search_combos.expand(["Agent"], [], [], [], [], [])
        self.assertEqual(1, len(empty))
        self.assertIsNone(empty[0].city)


class RejectPhrasesTest(unittest.TestCase):
    def test_rejection(self):
        self.assertTrue(is_rejection("[已读]抱歉，不太合适"))
        self.assertTrue(is_rejection("岗位已招满"))
        self.assertFalse(is_rejection("不支持此消息查看，请登录猎聘APP查看消息内容！"))
        self.assertFalse(is_rejection("不知道你什么时候方便"))
        self.assertFalse(is_rejection("已投递"))
        self.assertEqual("北京直朴阳光健康", clean_company_name("北京直朴阳光健康..."))
        self.assertTrue(is_usable_company_name("北京直朴阳光健康"))
        self.assertFalse(is_usable_company_name("HR"))


class AccountBlockGuardTest(unittest.TestCase):
    def test_url_and_restore_time(self):
        self.assertTrue(is_blocked_url("boss", "https://www.zhipin.com/web/passport/zp/403.html?code=32"))
        self.assertFalse(is_blocked_url("boss", "https://www.zhipin.com/web/geek/jobs"))
        self.assertTrue(is_verify_url("https://safe.liepin.com/verify"))
        self.assertEqual("https://a.com/web/x", short_url("https://a.com/web/x?token=1"))
        shanghai = timezone(timedelta(hours=8))
        future = datetime.now(shanghai) + timedelta(hours=2)
        text = f"将于 {future.year}-{future.month:02d}-{future.day:02d} {future.hour:02d}:{future.minute:02d} 恢复正常"
        parsed = parse_restore_time_from_text(text)
        self.assertGreater(parsed, int(time.time() * 1000))
        past = "将于 2020-01-01 10:00 恢复正常"
        self.assertEqual(0, parse_restore_time_from_text(past))

    def test_extra_signals_and_relative_restore_time(self):
        from app.workers.utils.account_block_guard import is_blocked_page

        self.assertTrue(is_blocked_url("boss", "https://www.zhipin.com/web/passport/zp/deny"))
        now = int(time.time() * 1000)
        rel_hour = parse_restore_time_from_text("您的账号存在风险，预计 2 小时后恢复正常")
        self.assertGreater(rel_hour, now + 60 * 60 * 1000)
        self.assertLess(rel_hour, now + 3 * 60 * 60 * 1000)
        rel_min = parse_restore_time_from_text("将在 30 分钟后解除限制")
        self.assertGreater(rel_min, now + 10 * 60 * 1000)
        self.assertLess(rel_min, now + 45 * 60 * 1000)
        self.assertEqual(0, parse_restore_time_from_text("操作过于频繁"))

        class _BodyPage:
            def __init__(self, url, body):
                self.url = url
                self._body = body

            def is_closed(self):
                return False

            def locator(self, _selector):
                return self

            def inner_text(self, timeout=0):
                return self._body

        self.assertTrue(is_blocked_page(
            "liepin", _BodyPage("https://www.liepin.com/zhaopin/", "系统检测到您的账号存在风险，已被限制访问")))
        # 验证页走验证流程，不能被误判成 403 封禁
        self.assertFalse(is_blocked_page(
            "liepin", _BodyPage("https://safe.liepin.com/verify/index.html", "账号存在风险")))


class RiskGuardTest(unittest.TestCase):
    def test_config_values_and_defaults(self):
        self.assertEqual(5000, int_from({}, "RISK_JOB_WAIT_MIN_MS", 5000))
        self.assertEqual(5000, int_from({"RISK_JOB_WAIT_MIN_MS": "0"}, "RISK_JOB_WAIT_MIN_MS", 5000))
        self.assertEqual(5000, int_from({"RISK_JOB_WAIT_MIN_MS": "abc"}, "RISK_JOB_WAIT_MIN_MS", 5000))
        self.assertEqual(7, long_from({"RISK_BATCH_SIZE": " 7 "}, "RISK_BATCH_SIZE", 18))
        guard = RiskGuard("boss", "Boss直聘", {"RISK_STRICT_BATCH_SIZE": "3"})
        self.assertEqual(3, guard.batch_size)
        self.assertEqual(20000, guard.job_wait_min_ms)
        liepin_guard = RiskGuard("liepin", "猎聘", {"RISK_BATCH_SIZE": "5"})
        self.assertEqual(5, liepin_guard.batch_size)
        self.assertEqual(0, liepin_guard.scan_wait_max_ms)
        self.assertEqual(18, RiskGuard.BATCH_SIZE)
        liepin_default = RiskGuard("liepin", "猎聘")
        self.assertEqual(8_000, liepin_default.job_wait_min_ms)
        self.assertEqual(16_000, liepin_default.job_wait_max_ms)
        self.assertEqual(12, liepin_default.batch_size)
        zhilian_default = RiskGuard("zhilian", "智联招聘")
        self.assertEqual(12, zhilian_default.batch_size)
        self.assertEqual(15 * 60 * 1000, zhilian_default.batch_rest_min)

    def test_natural_pacing_backoff_and_verify_cooldown(self):
        guard = RiskGuard("liepin", "猎聘")
        for _ in range(50):
            value = guard._random_between(5_000, 10_000)
            self.assertGreaterEqual(value, 5_000)
            self.assertLessEqual(value, 10_000)
        self.assertEqual(1_000, guard._random_between(1_000, 1_000))

        sleeps = []
        guard._sleep_interruptible = lambda ms, stop: sleeps.append(ms)
        for _ in range(guard.fail_backoff_threshold):
            guard.on_failure()
        self.assertEqual(guard.fail_backoff_ms, sleeps[-1])
        for _ in range(guard.fail_backoff_threshold):
            guard.on_failure()
        self.assertEqual(guard.fail_backoff_ms * 2, sleeps[-1])
        guard.on_delivered()
        self.assertEqual(0, guard._fail_backoff_level)

        class _VerifyPage:
            def __init__(self, url, body):
                self.url = url
                self._body = body

            def locator(self, _selector):
                return self

            def inner_text(self, timeout=0):
                return self._body

        self.assertTrue(guard.is_verify_page(
            _VerifyPage("https://www.liepin.com/zhaopin/", "请拖动滑块完成安全验证")))
        self.assertTrue(guard.is_verify_page(
            _VerifyPage("https://safe.zhipin.com/captcha", "")))
        self.assertFalse(guard.is_verify_page(
            _VerifyPage("https://www.liepin.com/zhaopin/", "Python 后端开发工程师")))

        page = object()
        sleeps.clear()
        guard._sleep_interruptible = lambda ms, stop: sleeps.append(ms)
        self.assertIs(page, guard._finish_verify(page, lambda: False))
        self.assertEqual(1, len(sleeps))
        self.assertGreaterEqual(sleeps[0], guard.VERIFY_PASS_COOLDOWN_MIN_MS)
        self.assertLessEqual(sleeps[0], guard.VERIFY_PASS_COOLDOWN_MAX_MS)
        # 冷却期间用户点停止：返回 None 让调用方结束本轮
        self.assertIsNone(guard._finish_verify(page, lambda: True))

    def test_protective_limits(self):
        from datetime import datetime as _dt

        guard = RiskGuard("zhilian", "智联招聘")
        # 静默时段：把窗口设为当前小时 [now, now+1)
        now_hour = _dt.now().hour
        guard.quiet_start_hour = now_hour
        guard.quiet_end_hour = now_hour + 1
        reason = guard.check_protective_limits()
        self.assertIsNotNone(reason)
        self.assertIn("静默时段", reason)

        # 关闭静默，测滑动窗口小时配额
        guard.quiet_start_hour = 0
        guard.quiet_end_hour = 0
        guard.hourly_quota = 2
        self.assertIsNone(guard.check_protective_limits())
        guard.delivery_timestamps.append(time.time())
        self.assertIsNone(guard.check_protective_limits())
        guard.delivery_timestamps.append(time.time())
        reason = guard.check_protective_limits()
        self.assertIsNotNone(reason)
        self.assertIn("小时上限", reason)

        # 单轮最长时长
        guard.hourly_quota = 999
        guard.max_round_ms = 1000
        old_start = int(time.time() * 1000) - 5000
        reason = guard.check_protective_limits(old_start)
        self.assertIsNotNone(reason)
        self.assertIn("超过", reason)
        # started_at_ms 为 0 时不做时长判断（兼容未设置开始时间的调用方）
        self.assertIsNone(guard.check_protective_limits(0))

    def test_boss_hourly_quota_uses_risk_guard_account_window(self):
        from app.workers.boss.boss import Boss

        obj = object.__new__(Boss)
        guard = RiskGuard("boss", "Boss直聘")
        obj.risk_guard = guard
        obj._hourly_quota_hit = False
        guard.recent_delivery_count = lambda now=None: 39
        self.assertFalse(obj._hourly_quota_reached())
        guard.recent_delivery_count = lambda now=None: 40
        self.assertTrue(obj._hourly_quota_reached())

    def test_verify_hit_slowdown_and_recovery(self):
        guard = RiskGuard("liepin", "猎聘")
        self.assertEqual(1.0, guard.slowdown_factor)
        guard.note_verify_hit()
        self.assertAlmostEqual(1.25, guard.slowdown_factor, places=4)
        guard.note_verify_hit()
        self.assertAlmostEqual(1.25 * 1.25, guard.slowdown_factor, places=4)
        for _ in range(guard.SLOWDOWN_RECOVER_AFTER):
            guard.on_delivered()
        self.assertLess(guard.slowdown_factor, 1.25 * 1.25)
        # 降速倍率封顶 2 倍
        for _ in range(10):
            guard.note_verify_hit()
        self.assertLessEqual(guard.slowdown_factor, guard.SLOWDOWN_MAX_FACTOR + 1e-9)

    def test_timings_and_humanizer(self):
        guard = RiskGuard("boss", "Boss直聘")
        guard.add_timing("等待", 3.0)
        guard.add_timing("AI匹配", 1.5)
        guard.add_timing("等待", 2.0)
        summary = guard.format_timings()
        self.assertIn("等待 5.0s", summary)
        self.assertIn("AI匹配 1.5s", summary)

        calls = []
        guard.set_humanizer(lambda: calls.append(1))
        guard.maybe_humanize()
        guard.maybe_humanize()  # 间隔未到，不再触发
        self.assertEqual(1, len(calls))

    def test_human_mouse_move_tolerates_fake_page(self):
        from app.workers.utils.playwright_util import human_mouse_move

        class _Mouse:
            def __init__(self):
                self.moves = []

            def move(self, x, y, steps=None):
                self.moves.append((x, y, steps))

        class _Page:
            def __init__(self):
                self.mouse = _Mouse()

            def is_closed(self):
                return False

        page = _Page()
        human_mouse_move(page)
        self.assertEqual(1, len(page.mouse.moves))
        human_mouse_move(None)  # 不应抛异常

    def test_zhilian_merged_multi_filters_in_url(self):
        from app.workers.zhilian.zhilian import ZhiLian

        obj = object.__new__(ZhiLian)
        url = obj.build_search_url("大模型", "530", "1-3年,3-5年", "本科,硕士", None)
        self.assertIn("we=0103,0305", url)
        self.assertIn("el=4,3", url)


class BrowserStealthDefaultsTest(unittest.TestCase):
    def test_launch_args_have_no_automation_marker_and_fix_locale(self):
        from app.workers.manager import playwright_manager as pm

        self.assertNotIn("--test-type", pm.LAUNCH_ARGS)
        self.assertIn("--lang=zh-CN", pm.LAUNCH_ARGS)
        self.assertIn("--disable-blink-features=AutomationControlled", pm.LAUNCH_ARGS)


class StartCooldownTest(unittest.TestCase):
    def test_ban_and_cooldown(self):
        import shutil, tempfile
        from pathlib import Path
        from app import config, db, deps

        tmp = Path(tempfile.mkdtemp(prefix="offerpilot-cd-"))
        try:
            shutil.copy2(config.DB_TEMPLATE_RESOURCE, tmp / "offerpilot.db")
            db.set_db_path(tmp / "offerpilot.db")
            deps.reset()
            acc = deps.get_account_service()
            acc.init()
            scope = AccountScope(acc)
            store = PlatformStateStore(account_scope=scope)
            store.init()
            cooldown = StartCooldown(platform_state_store=store, account_service=acc, account_scope=scope)
            self.assertTrue(cooldown.acquire_and_wait("boss", "Boss直聘"))
            self.assertGreater(cooldown.remaining_wait_ms("boss"), 0)
            # 重启后（新的 StartCooldown 实例）启停冷却仍然生效
            restarted = StartCooldown(platform_state_store=store, account_service=acc, account_scope=scope)
            self.assertGreater(restarted.remaining_wait_ms("boss"), 0)
            # 第二次立即启动会被 acquiring 拦下（并发保护）
            cooldown.mark_finished("boss")
            self.assertGreater(cooldown.remaining_wait_ms("boss"), 0)
            cooldown.mark_banned("boss", 60_000, "403")
            self.assertGreater(cooldown.ban_remaining_ms("boss"), 0)
            cooldown.clear_ban("boss")
            self.assertEqual(0, cooldown.ban_remaining_ms("boss"))
        finally:
            deps.reset()
            db.set_db_path(None)
            shutil.rmtree(tmp, ignore_errors=True)


class JobLocationWhitelistTest(unittest.TestCase):
    """期望城市白名单：拦截站点混入的异地岗位。"""

    def test_city_match_and_mismatch(self):
        allowed = ["北京", "天津", "石家庄"]
        self.assertTrue(job_location.match_location(allowed, "北京", "北京 朝阳区"))
        self.assertTrue(job_location.match_location(allowed, "石家庄", "石家庄 长安区农资大厦"))
        skip = job_location.skip_reason(allowed, "唐山", "唐山 路北区")
        self.assertIsNotNone(skip)
        self.assertTrue(skip.startswith("地域"))

    def test_city_substring_is_not_matched(self):
        # 鞍山 不能误命中 马鞍山
        self.assertFalse(job_location.match_location(["鞍山"], "马鞍山", "马鞍山 花山区"))
        self.assertTrue(job_location.match_location(["鞍山"], "鞍山", "鞍山 铁东区"))

    def test_city_suffix_and_delimiters(self):
        self.assertTrue(job_location.match_location(["北京"], None, "北京-海淀区"))
        self.assertTrue(job_location.match_location(["郑州"], None, "郑州 金水 祭城路"))
        self.assertTrue(job_location.match_location(["北京市"], "北京", "北京 朝阳区"))
        self.assertTrue(job_location.match_location(["上海"], "上海", ""))

    def test_district_requires_area_text(self):
        self.assertTrue(job_location.match_location(["容城县"], "保定", "保定 容城县容东片区"))
        self.assertFalse(job_location.match_location(["容城县"], "保定", "保定 竞秀区"))
        self.assertTrue(job_location.match_location(["容城县"], "保定", "保定 容城 容城镇"))
        self.assertFalse(job_location.match_location(["容城县"], "石家庄", "石家庄 长安区"))

    def test_unlimited_and_unknown_location(self):
        # 未配置城市 = 不限，直接放行
        self.assertTrue(job_location.match_location(None, "石家庄", "石家庄 长安区"))
        self.assertTrue(job_location.match_location([], "石家庄", "石家庄 长安区"))
        # 配置了城市但岗位地域完全缺失时严格不放行
        self.assertFalse(job_location.match_location(["北京"], None, ""))
        self.assertFalse(job_location.match_location(["北京"], "", ""))
        self.assertIn("未知", job_location.skip_reason(["北京"], None, None))


if __name__ == "__main__":
    unittest.main()
