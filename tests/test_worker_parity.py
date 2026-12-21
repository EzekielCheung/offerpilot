"""对照原 Java 测试用例的行为一致性测试（搜索 URL / JD 确认 / 相关性 / 封禁识别 / 暂停闸门 / 默认配置）。"""

from __future__ import annotations

import shutil
import tempfile
import threading
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

from app import bootstrap, config, db, deps
from app.services.blacklist_service import BlacklistService
from app.services.liepin_service import LiepinService
from app.services.local_filter_service import LocalFilterService
from app.services.task_cursor_service import TaskCursorService
from app.workers.boss.boss_config import DEFAULT_REPEAT_CHAT_MESSAGES, BossConfig
from app.workers.liepin.liepin import Liepin
from app.workers.service.delivery_pause_gate import DeliveryPauseGate
from app.workers.utils import account_block_guard as abg
from app.workers.utils import job_relevance
from app.workers.utils.account_blocked import AccountBlockedException
from app.workers.zhilian.zhilian import ZhiLian


class LiepinSearchUrlParityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.lp = Liepin(
            liepin_service=LiepinService(),
            blacklist_service=BlacklistService(),
            cursor_service=TaskCursorService(),
            local_filter_service=LocalFilterService(),
            playwright_manager=object(),
            risk_config=object(),
        )

    def build(self, city="410", exp=None, deg=None, act=None, salary=None):
        return self.lp.get_search_url(city, exp, deg, act, salary)

    def test_single_value_codes(self):
        u = self.build("410", "1-3年", "本科", "今日活跃")
        for part in ("city=410&dq=410", "workYearCode=1%243", "eduLevel=040", "pubTime=1", "scene=condition"):
            self.assertIn(part, u)
        self.assertTrue(u.endswith("currentPage=0"))

    def test_unknown_value_skipped(self):
        u = self.build("410", "1-3年", "本科", "明天")
        self.assertNotIn("pubTime=", u)
        self.assertIn("workYearCode=1%243", u)
        self.assertIn("eduLevel=040", u)
        self.assertIn("scene=condition", u)
        self.assertNotIn("null", u)

    def test_salary_codes(self):
        self.assertIn("salaryCode=3&", self.build("410", salary="3"))
        self.assertIn("salaryCode=10$25&", self.build("410", salary="10$25"))
        self.assertIn("salaryCode=10$25&", self.build("410", salary="10-25"))
        self.assertNotIn("salaryCode=", self.build("410", salary="不限"))
        self.assertNotIn("salaryCode=", self.build("410", salary=" "))
        bad = self.build("410", salary="abc-xyz")
        self.assertNotIn("salaryCode=", bad)
        self.assertNotIn("null", bad)

    def test_empty_config(self):
        self.assertEqual(
            "https://www.liepin.com/zhaopin/?scene=condition&currentPage=0", self.build(None, None, None, None)
        )


class _ZLocator:
    def __init__(self, text):
        self._text = text
        self.first = self

    def count(self):
        return 0 if self._text is None else 1

    def inner_text(self):
        return "" if self._text is None else self._text


class _ZPage:
    def __init__(self, mapping):
        self.mapping = mapping
        self.asked = []

    def locator(self, selector):
        self.asked.append(selector)
        return _ZLocator(self.mapping.get(selector))

    def wait_for_selector(self, *args, **kwargs):
        return None


class ZhilianJdConfirmParityTest(unittest.TestCase):
    def test_reads_first_non_empty_selector(self):
        self.assertEqual(
            "岗位职责：负责大模型应用开发",
            ZhiLian.read_job_description_from(_ZPage({".job-description__content": "岗位职责：负责大模型应用开发"})),
        )
        self.assertEqual(
            "大模型应用开发", ZhiLian.read_job_description_from(_ZPage({".job-description": "大模型应用开发"}))
        )
        self.assertEqual(
            "Agent 平台开发", ZhiLian.read_job_description_from(_ZPage({".job-detail-card__body": "Agent 平台开发"}))
        )

    def test_empty_returns_empty_and_never_whole_container(self):
        page = _ZPage({})
        self.assertEqual("", ZhiLian.read_job_description_from(page))
        self.assertNotIn(".jobs-split-page", page.asked)
        self.assertNotIn(".jobs-split-page", ZhiLian.JD_CONTENT_SELECTORS)
        self.assertNotIn(".job-detail-summary__content", ZhiLian.JD_CONTENT_SELECTORS)
        self.assertIn(".job-description__content", ZhiLian.JD_CONTENT_SELECTORS)

    def test_skip_reasons(self):
        self.assertEqual("JD正文读取失败", ZhiLian.jd_confirm_skip_reason(None))
        self.assertEqual("JD正文读取失败", ZhiLian.jd_confirm_skip_reason(""))
        self.assertEqual("JD正文读取失败", ZhiLian.jd_confirm_skip_reason("   "))
        self.assertEqual("JD无AI信号", ZhiLian.jd_confirm_skip_reason("岗位职责：负责公司ERP系统的日常维护与二次开发"))
        self.assertIsNone(ZhiLian.jd_confirm_skip_reason("岗位职责：负责大模型应用与 Agent 平台开发"))
        self.assertIsNone(ZhiLian.jd_confirm_skip_reason("参与 RAG 知识库与智能体工作流建设"))


class JobRelevanceParityTest(unittest.TestCase):
    def test_off_target_titles_do_not_enter_jd_confirm(self):
        titles = [
            "NC开发工程师",
            "后端开发工程师(信创适配方向)",
            "WMS开发工程师",
            "安卓开发工程师",
            "CATIA二次开发工程师-9411",
            "视觉算法工程师",
            "图像算法工程师",
            "数据开发工程师",
            "devops运维开发工程师",
            "web开发工程师",
            "ERP开发工程师",
            "EAP开发工程师",
            "java后端工程师",
            "测试开发工程师",
            "嵌入式开发工程师",
            "机器人算法工程师",
            "自动驾驶应用算法工程师",
            "OA系统开发工程师",
            "PLM开发工程师",
            "MES开发工程师",
            "单片机开发工程师",
            "硬件开发工程师",
            "Python实施工程师",
            "技术专员（售前）",
        ]
        for title in titles:
            self.assertFalse(job_relevance.needs_ai_context(title), title)

    def test_generic_titles_still_enter_jd_confirm(self):
        for title in (
            "开发工程师",
            "软件开发工程师",
            "算法工程师",
            "python开发工程师",
            "智能化工程师",
            "技术专员",
            "AI人工智能技术专员",
        ):
            self.assertTrue(job_relevance.needs_ai_context(title), title)

    def test_blank_or_explicit_titles(self):
        for title in (None, "   ", "大模型应用工程师", "Agent研发工程师"):
            self.assertFalse(job_relevance.needs_ai_context(title), repr(title))

    def test_ascii_short_tokens_respect_word_boundary(self):
        self.assertTrue(job_relevance.needs_ai_context("Advanced开发工程师"))
        self.assertTrue(job_relevance.needs_ai_context("Roadmap开发工程师"))
        self.assertTrue(job_relevance.needs_ai_context("Times算法工程师"))
        self.assertFalse(job_relevance.needs_ai_context("NC 开发工程师"))
        self.assertFalse(job_relevance.needs_ai_context("Web3开发工程师"))
        self.assertFalse(job_relevance.needs_ai_context("ERP系统开发工程师"))

    def test_direction_gate(self):
        dirs = ["Agent", "智能体", "大模型", "LLM", "RAG", "AI应用"]
        self.assertEqual("岗位标题未命中投递方向", job_relevance.direction_skip_reason("NC开发工程师", dirs))
        self.assertEqual(
            "岗位标题未命中投递方向", job_relevance.direction_skip_reason("后端开发工程师(信创适配方向)", dirs)
        )
        self.assertIsNone(job_relevance.direction_skip_reason("Agent开发工程师", dirs))
        self.assertIsNone(job_relevance.direction_skip_reason("大模型应用开发", dirs))
        self.assertIsNone(job_relevance.direction_skip_reason("NC开发工程师", []))
        self.assertIsNone(job_relevance.direction_skip_reason("", dirs))


class _BodyLocator:
    def __init__(self, text):
        self.text = text

    def inner_text(self, **kwargs):
        return self.text


class _BodyPage:
    def __init__(self, url, body):
        self.url = url
        self.body = body

    def is_closed(self):
        return False

    def locator(self, selector):
        return _BodyLocator(self.body)


class AccountBlockGuardParityTest(unittest.TestCase):
    def test_urls(self):
        self.assertTrue(
            abg.is_blocked_url("boss", "https://www.zhipin.com/web/passport/zp/403.html?callbackUrl=x&code=32")
        )
        self.assertTrue(abg.is_blocked_url("boss", "https://www.zhipin.com/web/passport/zp/403.html"))
        self.assertTrue(abg.is_blocked_url("boss", "https://www.zhipin.com/web/passport/zp/deny?code=32"))
        self.assertFalse(abg.is_blocked_url("boss", "https://www.zhipin.com/web/geek/job?query=Java&city=101020100"))
        self.assertFalse(abg.is_blocked_url("liepin", "https://www.liepin.com/zhaopin/?key=Agent&city=410"))
        self.assertFalse(abg.is_blocked_url("zhilian", "https://sou.zhaopin.com/?jl=530&kw=大模型"))
        self.assertFalse(abg.is_blocked_url("zhilian", "https://jobs.zhaopin.com/CC403123456J00000000000.htm"))
        self.assertTrue(abg.is_blocked_url("liepin", "https://www.liepin.com/403.html?from=search"))
        self.assertTrue(abg.is_blocked_url("zhilian", "https://sou.zhaopin.com/access-denied"))
        self.assertTrue(abg.is_blocked_url("zhilian", "https://www.zhaopin.com/forbidden"))
        self.assertTrue(abg.is_verify_url("https://safe.liepin.com/verify/index.html"))
        self.assertFalse(abg.is_blocked_url("liepin", "https://safe.liepin.com/verify/index.html"))
        self.assertTrue(abg.is_verify_url("https://www.zhipin.com/web/passport/zp/verify.html"))

    def test_restore_time(self):
        sh = timezone(timedelta(hours=8))
        future = (datetime.now(sh) + timedelta(days=2)).replace(second=0, microsecond=0)
        expected = int(future.timestamp() * 1000)
        text = future.strftime("%Y-%m-%d %H:%M")
        self.assertEqual(
            expected,
            abg.parse_restore_time_from_text("您的账户存在异常行为，已暂时被限制访问！\n将于 " + text + " 恢复正常"),
        )
        cn = future.strftime("%Y年%m月%d日 %H：%M")
        self.assertEqual(expected, abg.parse_restore_time_from_text("账号异常，将于" + cn + "解除限制"))
        self.assertEqual(0, abg.parse_restore_time_from_text("将于 2020-01-01 08:00 恢复正常"))
        self.assertEqual(0, abg.parse_restore_time_from_text("账号存在异常行为"))
        self.assertEqual(0, abg.parse_restore_time_from_text(""))
        self.assertEqual(0, abg.parse_restore_time_from_text(None))

    def test_exception_short_url(self):
        ex = AccountBlockedException("liepin", "https://www.liepin.com/403.html?token=secret&from=search")
        self.assertIn("www.liepin.com/403.html", str(ex))
        self.assertNotIn("token=secret", str(ex))

    def test_blocked_page_text_rules(self):
        self.assertTrue(
            abg.is_blocked_page(
                "liepin",
                _BodyPage(
                    "https://www.liepin.com/zhaopin/?key=Agent",
                    "您的账户存在异常行为，已暂时被限制访问！\n将于 2099-01-01 08:00 恢复正常",
                ),
            )
        )
        long_body = (
            "岗位职责：负责公司系统的访问控制，禁止访问未授权资源。" + "熟悉分布式系统设计，具备良好的沟通能力。" * 300
        )
        self.assertFalse(abg.is_blocked_page("zhilian", _BodyPage("https://www.zhaopin.com/job/CC123.htm", long_body)))
        self.assertFalse(
            abg.is_blocked_page(
                "liepin",
                _BodyPage(
                    "https://safe.liepin.com/verify/index.html", "为保障账号安全，请完成验证（账号异常时需重新登录）"
                ),
            )
        )


class DeliveryPauseGateParityTest(unittest.TestCase):
    def test_not_paused_passes_without_heartbeat(self):
        gate = DeliveryPauseGate()
        hb = []
        gate.await_if_paused("boss", lambda: False, lambda: hb.append(1))
        self.assertEqual(0, len(hb))

    def test_pause_blocks_heartbeats_and_resume_releases(self):
        gate = DeliveryPauseGate()
        entered = threading.Event()
        released = threading.Event()
        hb = []

        def worker():
            gate.await_if_paused("boss", lambda: False, lambda: (hb.append(1), entered.set()))
            released.set()

        gate.pause("boss")
        th = threading.Thread(target=worker, name="test-worker", daemon=True)
        th.start()
        self.assertTrue(entered.wait(2.0))
        time.sleep(1.1)
        self.assertFalse(released.is_set())
        self.assertGreaterEqual(len(hb), 2)
        gate.resume("boss")
        th.join(3)
        self.assertTrue(released.is_set())
        self.assertFalse(gate.is_paused("boss"))

    def test_stop_interrupts_pause(self):
        gate = DeliveryPauseGate()
        stop = [False]
        released = threading.Event()
        gate.pause("boss")
        th = threading.Thread(
            target=lambda: (gate.await_if_paused("boss", lambda: stop[0], lambda: None), released.set()), daemon=True
        )
        th.start()
        time.sleep(0.2)
        self.assertFalse(released.is_set())
        stop[0] = True
        th.join(3)
        self.assertTrue(released.is_set())

    def test_platform_independent_and_clear(self):
        gate = DeliveryPauseGate()
        gate.pause("boss")
        self.assertTrue(gate.is_paused("boss"))
        self.assertFalse(gate.is_paused("liepin"))
        self.assertFalse(gate.is_paused("zhilian"))
        gate.resume("boss")
        self.assertFalse(gate.is_paused("boss"))
        gate.pause("boss")
        self.assertGreaterEqual(gate.paused_for_millis("boss"), 0)
        gate.clear("boss")
        self.assertFalse(gate.is_paused("boss"))
        self.assertEqual(0, gate.paused_for_millis("boss"))


class BossRepeatChatConfigParityTest(unittest.TestCase):
    def test_random_repeat_message_trims_blank_lines(self):
        cfg = BossConfig(repeat_chat_messages="\r\n 第一条 \r\n\t\r\n第二条？\r\n")
        msgs = {cfg.random_repeat_chat_message() for _ in range(100)}
        self.assertTrue(msgs <= {"第一条", "第二条？"} and len(msgs) > 0, msgs)
        self.assertIsNone(BossConfig(repeat_chat_messages=" \n\t\r\n").random_repeat_chat_message())
        self.assertIsNone(BossConfig(repeat_chat_messages=None).random_repeat_chat_message())
        self.assertEqual(6, len(DEFAULT_REPEAT_CHAT_MESSAGES.splitlines()))
        self.assertIn("请问贵公司还招人吗？", DEFAULT_REPEAT_CHAT_MESSAGES)


class DefaultPageConfigParityTest(unittest.TestCase):
    def test_fresh_database_seeded_once_and_upgrade_preserved(self):
        tmp = Path(tempfile.mkdtemp(prefix="offerpilot-parity-"))
        try:
            shutil.copy2(config.DB_TEMPLATE_RESOURCE, tmp / "offerpilot.db")
            db.set_db_path(tmp / "offerpilot.db")
            deps.reset()
            bootstrap.initialize_services()
            row = db.query_one("SELECT city_code, keywords FROM boss_config")
            self.assertEqual("上海", row["city_code"])
            self.assertIn("大模型", row["keywords"])
            self.assertGreater(db.query_scalar("SELECT COUNT(*) FROM boss_blacklist"), 0)
            db.execute("UPDATE boss_config SET city_code='用户修改的城市'")
            db.execute("DELETE FROM boss_blacklist")
            bootstrap.init_default_page_config()
            self.assertEqual("用户修改的城市", db.query_one("SELECT city_code FROM boss_config")["city_code"])
            self.assertEqual(0, db.query_scalar("SELECT COUNT(*) FROM boss_blacklist"))
        finally:
            deps.reset()
            db.set_db_path(None)
            shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
