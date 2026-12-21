"""Worker 工具函数单元测试。"""
from __future__ import annotations

import time
import unittest
from datetime import datetime, timedelta, timezone

from app.workers.utils import activity_freshness, job_relevance, local_filter_matcher, search_combos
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
        self.assertTrue(local_filter_matcher.match_degree(["本科"], "学历不限"))
        self.assertTrue(local_filter_matcher.match_degree(["不限"], "不限"))
        self.assertFalse(local_filter_matcher.match_degree(["不限"], "本科"))
        self.assertTrue(local_filter_matcher.match_degree(["本科"], "Python"))  # 读不到学历不误杀

    def test_experience(self):
        self.assertTrue(local_filter_matcher.match_experience(["3-5年"], "3-5年"))
        self.assertTrue(local_filter_matcher.match_experience(["3-5年"], "1-3年"))
        self.assertTrue(local_filter_matcher.match_experience(["3-5年"], "5-10年"))  # 区间端点相交
        self.assertFalse(local_filter_matcher.match_experience(["3-5年"], "10年以上"))
        self.assertTrue(local_filter_matcher.match_experience(["不限"], "经验不限"))
        self.assertFalse(local_filter_matcher.match_experience(["3-5年"], "经验不限"))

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

    def test_needs_ai_context(self):
        self.assertTrue(job_relevance.needs_ai_context("Python开发工程师"))
        self.assertTrue(job_relevance.needs_ai_context("算法工程师"))
        self.assertFalse(job_relevance.needs_ai_context("Java开发工程师"))
        self.assertFalse(job_relevance.needs_ai_context("安卓开发工程师"))
        self.assertTrue(job_relevance.needs_ai_context("大模型算法工程师"))  # 含泛岗位词「算法工程师」

    def test_jd_signal_and_exempt(self):
        self.assertTrue(job_relevance.jd_has_ai_signal("负责 RAG 与 Agent 应用开发"))
        self.assertFalse(job_relevance.jd_has_ai_signal("负责后端接口开发"))
        self.assertTrue(job_relevance.should_exempt_for_jd_confirm("岗位标题未命中投递方向"))
        self.assertFalse(job_relevance.should_exempt_for_jd_confirm("岗位方向无关【销售】"))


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


if __name__ == "__main__":
    unittest.main()
