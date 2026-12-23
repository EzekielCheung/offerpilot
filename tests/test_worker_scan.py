"""Worker 扫描循环级测试：单组合加深、组合产出排序、跨平台去重。"""
from __future__ import annotations

import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from app import db
from app.services.combo_stats_service import ComboStatsService
from app.services.seen_job_service import SeenJobService, cross_key

from app.workers.boss.boss_config import BossConfig
from app.workers.liepin.liepin_config import LiepinConfig
from app.workers.boss.boss import Boss
from app.workers.liepin.liepin import Liepin
from app.workers.liepin.locators import JOB_CARDS, PAGINATION_BOX
from app.workers.utils import search_combos
from app.workers.zhilian.zhilian import ZhiLian
from app.workers.zhilian.zhilian_config import ZhilianConfig


class _FakeRiskGuard:
    """最小风控替身：扫描循环只要求这些方法可用。"""

    def __init__(self):
        self.deliveries = 0

    def check_protective_limits(self, started_at_ms=None):
        return None

    def can_deliver(self):
        return True

    def add_timing(self, name, seconds):
        pass

    def pause_between_pages(self, should_stop=None):
        pass

    def pause_between_combos(self, should_stop=None):
        pass

    def pause_between_keywords(self, should_stop=None):
        pass

    def pause_between_scans(self, should_stop=None):
        pass

    def on_delivered(self):
        self.deliveries += 1

    def is_verify_page(self, page):
        return False


class _FakeLocator:
    def __init__(self, items=None, count_value=None):
        self._items = items or []
        self._count = len(self._items) if count_value is None else count_value

    def count(self):
        return self._count

    def nth(self, i):
        if self._items:
            return self._items[i % len(self._items)]
        return object()

    @property
    def first(self):
        return self.nth(0)


class _FakePage:
    def __init__(self, locators=None):
        self._locators = locators or {}
        self.goto_calls = []
        self.evaluated = []

    def locator(self, selector):
        val = self._locators.get(selector)
        if callable(val):
            return val()
        return val if val is not None else _FakeLocator(count_value=0)

    def goto(self, url, **kwargs):
        self.goto_calls.append(url)

    def wait_for_selector(self, *args, **kwargs):
        return None

    def evaluate(self, script):
        self.evaluated.append(script)


class WorkerComboOrderTest(unittest.TestCase):
    """组合产出排序与探索保底在 worker 方法里的行为。"""

    def setUp(self):
        self._tmp = tempfile.mkdtemp(prefix="offerpilot-wcombo-")
        self._db = Path(self._tmp) / "combo.db"
        db.set_db_path(self._db)
        self.svc = ComboStatsService(db_path=self._db)
        self.svc.ensure_tables()

    def tearDown(self):
        db.set_db_path(None)
        shutil.rmtree(self._tmp, ignore_errors=True)

    def _run_worker_order(self, cls, platform):
        obj = object.__new__(cls)
        obj._combo_stats_service = self.svc
        self.svc.record(platform, "A", "530", 5)
        self.svc.record(platform, "A", "530", 5)
        self.svc.record(platform, "B", "530", 0)
        self.svc.record(platform, "B", "530", 0)
        combos = search_combos.expand(["C", "B", "A"], ["530"], [], [], [], [])
        for _ in range(4):
            ordered = obj._order_combos(combos)
            self.assertEqual(["A", "C", "B"], [c.keyword for c in ordered])
        # 第 5 轮由 worker 方法触发探索保底
        ordered = obj._order_combos(combos)
        self.assertEqual(["B", "A", "C"], [c.keyword for c in ordered])
        # worker 记录本轮产出后，统计落到对应平台（C 原本未探索，记录 3 个产出后得分 3.0）
        obj._record_combo(combos[0], 3)
        self.assertEqual(3.0, self.svc.load_scores(platform)[("C", "530")])

    def test_zhilian_worker_order_and_explore(self):
        self._run_worker_order(ZhiLian, "zhilian")

    def test_liepin_worker_order_and_explore(self):
        self._run_worker_order(Liepin, "liepin")

    def test_boss_worker_order_and_explore(self):
        self._run_worker_order(Boss, "boss")


class WorkerSingleComboDepthTest(unittest.TestCase):
    """单组合加深：智联/猎聘分页与空闲早停、BOSS 单关键词上限与空闲早停。"""

    def test_zhilian_screen_loop_stops_after_idle_screens(self):
        obj = object.__new__(ZhiLian)
        obj.is_limit = False
        obj.result_list = []
        obj.risk_guard = _FakeRiskGuard()
        obj.should_stop = lambda: False
        obj.send_progress = lambda *a, **k: None
        obj.ensure_page_alive = lambda: True
        obj.build_search_url = lambda *a, **k: "https://sou.zhaopin.com/?jl=530"
        obj.dismiss_delivery_modal = lambda *a: None
        obj.check_account_blocked = lambda *a: None
        obj.page = _FakePage()
        counts = [0]

        def count_cards():
            counts[0] += 5
            return counts[0]

        obj.count_cards = count_cards
        obj.load_more_by_scroll = lambda prev: True
        calls = []

        def fake_deliver_range(keyword, start, end, city_code):
            calls.append((start, end))
            return end  # 没有投递产出

        obj.deliver_range = fake_deliver_range
        combo = search_combos.expand(["AI"], ["530"], [], [], [], [])[0]
        with mock.patch("app.workers.zhilian.zhilian.sleep", lambda *a: None):
            obj.deliver_by_keyword(combo)
        self.assertEqual(ZhiLian.MAX_IDLE_SCREENS, len(calls))
        self.assertEqual(2, ZhiLian.MAX_IDLE_SCREENS)

    def test_zhilian_screen_loop_respects_max_pages(self):
        obj = object.__new__(ZhiLian)
        obj.is_limit = False
        obj.result_list = []
        obj.risk_guard = _FakeRiskGuard()
        obj.should_stop = lambda: False
        obj.send_progress = lambda *a, **k: None
        obj.ensure_page_alive = lambda: True
        obj.build_search_url = lambda *a, **k: "https://sou.zhaopin.com/?jl=530"
        obj.dismiss_delivery_modal = lambda *a: None
        obj.check_account_blocked = lambda *a: None
        obj.page = _FakePage()
        counts = [0]

        def count_cards():
            counts[0] += 5
            return counts[0]

        obj.count_cards = count_cards
        obj.load_more_by_scroll = lambda prev: True
        calls = []

        def fake_deliver_range(keyword, start, end, city_code):
            calls.append((start, end))
            obj.result_list.append(object())  # 每屏都有产出
            return end

        obj.deliver_range = fake_deliver_range
        combo = search_combos.expand(["AI"], ["530"], [], [], [], [])[0]
        with mock.patch("app.workers.zhilian.zhilian.sleep", lambda *a: None):
            obj.deliver_by_keyword(combo)
        self.assertEqual(ZhiLian.MAX_PAGES_PER_KEYWORD, len(calls))
        self.assertEqual(3, ZhiLian.MAX_PAGES_PER_KEYWORD)

    def test_liepin_pagination_stops_after_idle_pages(self):
        obj = self._liepin_for_pagination()
        calls = []

        def fake_submit_job(city_code):
            calls.append(city_code)  # 没有投递产出

        obj.submit_job = fake_submit_job
        combo = search_combos.expand(["AI"], ["530"], [], [], [], [])[0]
        obj.submit(combo)
        self.assertEqual(Liepin.MAX_IDLE_PAGES, len(calls))
        self.assertEqual(2, Liepin.MAX_IDLE_PAGES)

    def test_liepin_pagination_respects_max_pages(self):
        obj = self._liepin_for_pagination()
        calls = []

        def fake_submit_job(city_code):
            calls.append(city_code)
            obj.result_list.append(object())  # 每页都有产出

        obj.submit_job = fake_submit_job
        combo = search_combos.expand(["AI"], ["530"], [], [], [], [])[0]
        obj.submit(combo)
        self.assertEqual(Liepin.MAX_PAGES_PER_KEYWORD, len(calls))
        self.assertEqual(3, Liepin.MAX_PAGES_PER_KEYWORD)

    @staticmethod
    def _liepin_for_pagination():
        obj = object.__new__(Liepin)
        obj.result_list = []
        obj.last_api_entities = [{"jobId": 1, "jobTitle": "AI", "compName": "公司",
                                  "jobArea": "北京", "jobPublishTime": "今日更新"}]
        obj.risk_guard = _FakeRiskGuard()
        obj.should_stop = lambda: False
        obj.daily_limit_reached = False
        obj._stop_reason = None
        obj.page_switched_during_verify = False
        obj.info = lambda *a, **k: None
        obj.get_search_url = lambda *a, **k: "https://www.liepin.com/zhaopin/"
        obj.navigate_and_capture = lambda url: None
        obj.parse_search_response = lambda resp: None
        obj.check_account_blocked = lambda *a: None
        obj.detect_daily_limit = lambda: False
        obj.click_and_capture = lambda action: None
        obj.set_max_page = lambda lis: setattr(obj, "max_page", obj.MAX_PAGES_PER_KEYWORD)

        class _NextButton:
            def get_attribute(self, name):
                return ""

            def locator(self, selector):
                return _FakeLocator(count_value=0)

            def click(self):
                return None

        class _NextLi:
            def __init__(self):
                self.first = _NextButton()

            def count(self):
                return 1

        class _Pagination:
            def count(self):
                return 1

            def locator(self, selector):
                return _NextLi()

        seed_entity = dict(obj.last_api_entities[0])
        obj.parse_search_response = lambda resp: setattr(
            obj, "last_api_entities", [dict(seed_entity)]
        )
        obj.page = _FakePage(locators={
            JOB_CARDS: _FakeLocator(count_value=0),
            PAGINATION_BOX: _Pagination(),
        })
        # wait_for_result_list 返回一个分页容器；page.locator(PAGINATION_BOX) 也走同一个假对象
        obj.wait_for_result_list = lambda keyword: _Pagination()
        return obj


class WorkerLocalSkipPendingTest(unittest.TestCase):
    """本地判定过滤的岗位进入待投递；黑名单/地域/方向未命中仍直接跳过。"""

    def test_liepin_skip_reason_classification(self):
        self.assertFalse(Liepin._skip_should_pending("公司黑名单命中【外包】"))
        self.assertFalse(Liepin._skip_should_pending("岗位黑名单命中【销售】"))
        self.assertFalse(Liepin._skip_should_pending("HR黑名单命中【某HR】"))
        self.assertFalse(Liepin._skip_should_pending("地域【北京】不在指定范围[上海]"))
        # 方向相关的岗位其他条件未命中进入待投递；黑名单/地域/方向未命中直接跳过
        self.assertTrue(Liepin._skip_should_pending("工作年限【3-5年】不在所选范围"))
        self.assertTrue(Liepin._skip_should_pending("学历要求【博士】不在所选范围"))
        self.assertTrue(Liepin._skip_should_pending("薪资【10-15K】与期望 20-30k 无交集"))
        self.assertTrue(Liepin._skip_should_pending("招聘者活跃度【】不满足一天以内"))
        self.assertFalse(Liepin._skip_should_pending("岗位标题未命中投递方向"))
        # AI 硬过滤已取消
        self.assertFalse(hasattr(Liepin, "ai_hard_filter_skip_reason"))

    def test_liepin_pending_reads_jd_by_opening_detail(self):
        clicks = []

        class _Node:
            def count(self):
                return 0

        class _Card:
            def evaluate(self, script):
                return None

            def locator(self, selector):
                return _Node()

            def click(self, timeout=0):
                clicks.append(timeout)

        class _Panel:
            @property
            def first(self):
                return self

            def wait_for(self, **kwargs):
                return None

            def inner_text(self):
                return "Java开发工程师 详情面板"

        class _Page:
            def locator(self, selector):
                return _Panel()

        obj = object.__new__(Liepin)
        obj.page = _Page()
        obj.should_stop = lambda: False
        obj.read_detail_job_description = lambda panel=None: "岗位职责：负责Java后端开发，要求3-5年经验。"
        jd = obj._read_jd_for_pending(_Card(), "Java开发工程师")
        self.assertEqual(1, len(clicks))
        self.assertIn("Java后端开发", jd)

    def test_zhilian_record_pending_with_jd(self):
        calls = []

        class _FakeZhiLian(ZhiLian):
            pass

        obj = object.__new__(ZhiLian)
        obj._open_card_for_pending = lambda card, title: (
            "岗位职责：负责大模型应用开发", "https://www.zhaopin.com/jobdetail/CC123.htm", "CC123"
        )
        obj._card_job_link = lambda card: ""
        obj._record_pending_skip = lambda *a, **k: calls.append((a, k))
        obj._record_pending_with_jd(
            object(), "大模型工程师", "测试公司", "20-30K", "北京", "本科", "3-5年", "学历不符"
        )
        self.assertEqual(1, len(calls))
        args, kwargs = calls[0]
        self.assertEqual("学历不符", args[6])
        self.assertEqual("岗位职责：负责大模型应用开发", kwargs.get("jd_text"))
        self.assertEqual("https://www.zhaopin.com/jobdetail/CC123.htm", kwargs.get("job_link"))
        self.assertEqual("CC123", kwargs.get("job_id"))

    def test_liepin_record_pending_skip(self):
        calls = []

        class _FakeMatch:
            def record_pending(self, platform, job, reason):
                calls.append((platform, job, reason))
                return 1

        obj = object.__new__(Liepin)
        obj.match_service = _FakeMatch()
        obj.safe_text = lambda v: "" if v is None else str(v)
        obj._record_pending_skip({
            "jobId": 12345,
            "jobTitle": "Java开发工程师",
            "compName": "测试公司",
            "jobSalaryText": "15-20K",
            "jobArea": "上海",
            "jobExpReq": "3-5年",
            "jobEduReq": "本科",
            "jobLink": "https://www.liepin.com/job/12345.shtml",
            "hrName": "张三",
            "hrTitle": "HR",
        }, "工作年限【3-5年】不在所选范围")
        self.assertEqual(1, len(calls))
        platform, job, reason = calls[0]
        self.assertEqual("liepin", platform)
        self.assertEqual(12345, job["jobKey"])
        self.assertEqual("Java开发工程师", job["jobTitle"])
        self.assertEqual("https://www.liepin.com/job/12345.shtml", job["jobUrl"])
        self.assertIn("工作年限", reason)


class WorkerCrossPlatformScanTest(unittest.TestCase):
    """跨平台去重在 worker 扫描循环中的真实跳过行为。"""

    def setUp(self):
        self._tmp = tempfile.mkdtemp(prefix="offerpilot-wscan-")
        self._db = Path(self._tmp) / "seen.db"
        db.set_db_path(self._db)
        self.svc = SeenJobService(db_path=self._db)
        self.svc.ensure_tables()

    def tearDown(self):
        db.set_db_path(None)
        shutil.rmtree(self._tmp, ignore_errors=True)

    def _seen_row(self, platform, key):
        return db.query_one(
            "SELECT job_title, company_name, city, skip_reason FROM seen_jobs WHERE platform=? AND job_key=?",
            (platform, key),
        )

    def test_zhilian_scan_loop_skips_cross_seen_card(self):
        obj = object.__new__(ZhiLian)
        obj.cross_seen_keys = {cross_key("北京", "AI工程师", "某某科技")}
        obj.delivered_keys = set()
        obj.judged_skip_keys = set()
        obj.result_list = []
        obj._seen_job_service = self.svc
        obj.playwright_manager = None
        obj.should_stop = lambda: False
        obj.send_progress = lambda *a, **k: None
        obj.risk_guard = _FakeRiskGuard()
        obj._run_start_ms = 0
        obj.already_delivered_skips = 0
        obj._stop_reason = None
        obj.count_cards = lambda: 1
        obj.check_is_limit = lambda: False
        obj.hit_blacklist = lambda t, c: False
        obj.is_already_delivered = lambda t, c: False
        obj.is_judged_skip = lambda t, c: False
        values = {
            ".job-card__title-main": "AI工程师",
            ".job-card__salary": "20-30K",
            ".job-card__company-name": "某某科技",
            ".job-card__location span": "北京·朝阳区",
            "span.job-card__skill-tag >> nth=0": "本科",
            "span.job-card__skill-tag >> nth=1": "3-5年",
        }
        obj.safe_get_text = lambda card, selector: values.get(selector, "")
        obj.page = _FakePage(locators={"div.job-card": _FakeLocator([object()])})

        result = obj.deliver_range("AI", 0, 1, "530")
        self.assertEqual(1, result)
        self.assertEqual(0, len(obj.result_list))
        row = self._seen_row("zhilian", "AI工程师\u0001某某科技")
        self.assertIsNotNone(row)
        self.assertEqual("北京·朝阳区", row["city"])
        self.assertEqual("跨平台去重", row["skip_reason"])

    def test_liepin_scan_loop_skips_cross_seen_entity(self):
        obj = object.__new__(Liepin)
        obj.cross_seen_keys = {cross_key("北京", "AI工程师", "某某科技")}
        obj.judged_job_ids = set()
        obj.result_list = []
        obj._seen_job_service = self.svc
        obj.playwright_manager = None
        obj.should_stop = lambda: False
        obj.risk_guard = _FakeRiskGuard()
        obj._run_start_ms = 0
        obj.account_blocked = False
        obj.page_switched_during_verify = False
        obj.scanned_count = 0
        obj.already_judged_skips = 0
        obj.last_api_entities = [{
            "jobId": 9001,
            "jobTitle": "AI工程师",
            "compName": "某某科技",
            "jobArea": "北京·朝阳区",
            "jobPublishTime": "今日更新",
        }]
        obj.safe_text = lambda v: "" if v is None else str(v)
        obj.page = _FakePage(locators={JOB_CARDS: _FakeLocator([object()])})

        obj.submit_job("530")
        self.assertEqual(1, obj.scanned_count)
        self.assertEqual(0, len(obj.result_list))
        self.assertIn(9001, obj.judged_job_ids)
        row = self._seen_row("liepin", "9001")
        self.assertIsNotNone(row)
        self.assertEqual("AI工程师", row["job_title"])
        self.assertEqual("北京·朝阳区", row["city"])
        self.assertEqual("已判定", row["skip_reason"])

    def test_boss_scan_loop_skips_cross_seen_and_stops_when_idle(self):
        obj = object.__new__(Boss)
        obj._cross_seen_keys = {cross_key("北京", "AI工程师", "某某科技")}
        obj._judged_skip_ids = set()
        obj._seen_job_service = self.svc
        obj._platform_state_store = None
        obj._combo_stats_service = None
        obj._result_list = []
        obj.config = None
        obj.risk_guard = _FakeRiskGuard()
        obj._round_started_at = __import__("time").time()
        obj._daily_limit_reached = False
        obj._account_blocked = False
        obj._risk_control_abort = False
        obj._navigation_count = 0
        obj._black_jobs = set()
        obj._black_companies = set()
        obj._black_recruiters = set()
        obj._is_stopped = lambda: False
        obj._progress = lambda *a, **k: None
        obj._heartbeat = lambda: None
        obj._run_quota_reached = lambda: False
        obj._describe_quota_stop = lambda: ""
        obj._ensure_page_alive = lambda: True
        obj._open_job_list_with_retry = lambda *a: None
        obj._count_job_cards = lambda: 1
        obj._has_daily_limit_signal = lambda page: False
        obj._is_page_dead = lambda: False
        obj._ai_match_ready = lambda: False
        obj._active_fresh_max_level = lambda: -1
        obj._area_filter_active = lambda city: False
        obj._record_combo = lambda *a: None
        obj.is_stale_object_error = lambda e: False
        obj.build_search_url = lambda *a, **k: "https://www.zhipin.com/web/geek/job?query=AI"
        obj.safe_text = lambda card, sel: {
            "a.job-name": "AI工程师",
            "span.boss-name": "某某科技",
            "span.company-location": "北京·朝阳区",
        }.get(sel, "")
        clicks = []
        progress_messages = []

        class _CardNode:
            @property
            def first(self):
                return self

            def get_attribute(self, name):
                return "https://www.zhipin.com/job_detail/enc-boss-1.html"

            def locator(self, selector):
                return _CardNode()

            def click(self):
                clicks.append(1)

        class _ExpectInfo:
            value = None

        class _ExpectCtx:
            def __enter__(self):
                return _ExpectInfo()

            def __exit__(self, *args):
                return False

        class _BossPage:
            def __init__(self):
                self.job_list_calls = 0

            def locator(self, selector):
                if "rec-job-list" in selector:
                    self.job_list_calls += 1
                    # 第一次是滚动探测（24 条即达到单页上限），之后是投递遍历（也 24 条）
                    return _FakeLocator([_CardNode()], count_value=24)
                return _FakeLocator(count_value=0)

            def evaluate(self, script):
                return None

            def expect_response(self, predicate, **kwargs):
                return _ExpectCtx()

        obj.page = _BossPage()
        obj._progress = lambda msg, *a: progress_messages.append(msg)
        combo = search_combos.expand(["AI"], ["北京"], [], [], [], [])[0]
        with mock.patch("app.workers.boss.boss.sleep", lambda *a: None):
            obj._post_job_by_city("北京", [combo], 1)

        self.assertEqual(0, len(obj._result_list))
        # 第一张卡进入详情点击流程（首卡切到第二张再切回 = 2 次点击，
        # 详情响应为空再重试 1 次）；后续卡片因已判定跳过不再点击
        self.assertEqual(3, len(clicks))
        row = self._seen_row("boss", "enc-boss-1")
        self.assertIsNotNone(row)
        self.assertEqual("北京·朝阳区", row["city"])
        self.assertEqual("跨平台去重", row["skip_reason"])
        # 连续无投递达到 MAX_IDLE_JOBS 后提前结束该关键词
        self.assertTrue(any("连续无产出" in str(m) for m in progress_messages))
        self.assertEqual(10, Boss.MAX_IDLE_JOBS)
        self.assertEqual(24, Boss.MAX_JOBS_PER_KEYWORD)


class LocationWhitelistWorkerTest(unittest.TestCase):
    """期望城市白名单在各平台 Worker 过滤入口的生效情况。"""

    def test_boss_location_skip_reason(self):
        obj = object.__new__(Boss)
        obj.config = BossConfig(city_names=["北京", "保定", "容城县"])
        self.assertIsNone(obj.location_skip_reason("北京", "北京 海淀区"))
        self.assertIsNone(obj.location_skip_reason("保定", "保定 容城县容东片区"))
        skip = obj.location_skip_reason("石家庄", "石家庄 长安区农资大厦")
        self.assertIsNotNone(skip)
        self.assertTrue(skip.startswith("地域"))
        # 配置了区县但岗位只在保定其他区 → 只有在同时配置了保定时才放行
        obj.config = BossConfig(city_names=["北京", "容城县"])
        self.assertIsNotNone(obj.location_skip_reason("保定", "保定 竞秀区"))

    def test_boss_location_skip_reason_falls_back_to_card_area(self):
        # 详情接口没给地域时，job_area_raw 可能为空，只看 job_city 也要能判断
        obj = object.__new__(Boss)
        obj.config = BossConfig(city_names=["成都"])
        self.assertIsNone(obj.location_skip_reason("成都", None))
        self.assertIsNotNone(obj.location_skip_reason("石家庄", None))
        # 未配置城市（不限）不拦截
        obj.config = BossConfig(city_names=None)
        self.assertIsNone(obj.location_skip_reason("石家庄", "石家庄 长安区"))

    def test_liepin_multi_filter_rejects_other_city_and_not_pending(self):
        obj = object.__new__(Liepin)
        obj.config = LiepinConfig(city_names=["北京", "天津", "容城县"])
        entity = {"jobArea": "石家庄-长安区", "jobTitle": "智能体工程师", "compName": "硕芯未来"}
        reason = obj.multi_filter_skip_reason(entity, "530")
        self.assertIsNotNone(reason)
        self.assertTrue(reason.startswith("地域"))
        # 地域不满足不进待投递区
        self.assertFalse(Liepin._skip_should_pending(reason))
        # 命中白名单的不返回地域原因（后续流程再判其他条件）
        obj.black_cache = {}
        obj.blacklist_service = None
        obj._ai_ready_cache = True  # AI 就绪时过完黑名单即返回 None
        glimpse = obj.multi_filter_skip_reason(
            {"jobArea": "北京-海淀区", "jobTitle": "AI工程师", "compName": "某公司"}, "530"
        )
        self.assertIsNone(glimpse)

    def test_zhilian_config_names_loaded(self):
        obj = object.__new__(ZhiLian)
        obj.config = ZhilianConfig(city_code="530,570", city_names=["北京", "容城县"])
        self.assertTrue(obj.config.city_names)
        # 白名单语义与 Boss/猎聘一致：容城县岗位通过，保定其他区不通过
        from app.workers.utils import job_location
        self.assertIsNone(job_location.skip_reason(obj.config.city_names, None, "北京 朝阳 建外"))
        self.assertIsNone(job_location.skip_reason(obj.config.city_names, None, "保定 容城 容城镇"))
        self.assertIsNotNone(job_location.skip_reason(obj.config.city_names, None, "保定 竞秀 东风"))


if __name__ == "__main__":
    unittest.main()
