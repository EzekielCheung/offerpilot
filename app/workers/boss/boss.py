"""Boss直聘自动投递 Worker（对应原 worker/boss/Boss.java）。

OfferPilot 职航 - 求职自动化控制台
Boss直聘自动投递：搜索组合展开与轮转、岗位列表滚动加载、详情接口解析与入库、
黑名单/相关性/本地判定/活跃度/地域过滤、沟通弹窗识别、打招呼、日额度与小时节流、
403 账号级封禁处理等。
"""

from __future__ import annotations

import json
import logging
import math
import os
import random
import re
import threading
import time
from collections import deque
from datetime import date, datetime
from decimal import ROUND_HALF_UP, Decimal
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set
from urllib.parse import quote_plus

from patchright.sync_api import Error as PlaywrightError
from patchright.sync_api import (
    Frame,
    Locator,
    Page,
    Response,
)
from patchright.sync_api import TimeoutError as PlaywrightTimeoutError

from app import deps
from app.services.local_filter_service import LocalFilterService
from app.workers.boss.boss_chat_navigator import BossChatNavigator
from app.workers.boss.boss_config import BossConfig
from app.workers.boss.locators import (
    CHAT_LIST_ITEM,
    COMPANY_NAME_IN_CHAT,
    ERROR_PAGE_LOGIN,
    FINISHED_TEXT,
    HOME_SEARCH_BUTTON,
    HOME_SEARCH_INPUT,
    JOB_LIST_SELECTOR,
    LAST_MESSAGE,
    LOGIN_BTNS,
    PAGE_HEADER,
    SCROLL_LOAD_MORE,
)
from app.workers.service import reject_phrases
from app.workers.utils import (
    account_block_guard,
    activity_freshness,
    job_location,
    job_relevance,
    job_utils,
    local_filter_matcher,
    search_combos,
)
from app.workers.utils.account_blocked import AccountBlockedException
from app.workers.utils.constant import UNLIMITED_CODE
from app.workers.utils.job import Job
from app.workers.utils.playwright_util import human_mouse_move, sleep, sleep_ms
from app.workers.utils.risk_guard import RiskGuard

log = logging.getLogger(__name__)


def _now_ms() -> float:
    """当前时间（epoch 毫秒，对应 System.currentTimeMillis()）。"""
    return time.time() * 1000.0


def _jstr(value: Any) -> str:
    """模拟 Java 字符串拼接中 null → "null" 的行为。"""
    return "null" if value is None else str(value)


def _opt_obj(obj: Any, key: str) -> Optional[Dict[str, Any]]:
    """对应 org.json JSONObject.optJSONObject。"""
    if not isinstance(obj, dict):
        return None
    v = obj.get(key)
    return v if isinstance(v, dict) else None


def _opt_str(obj: Any, key: str, default: Optional[str] = None) -> Optional[str]:
    """对应 org.json JSONObject.optString(key, default)。"""
    if not isinstance(obj, dict) or key not in obj:
        return default
    v = obj.get(key)
    if v is None:
        return default
    if isinstance(v, str):
        return v
    return str(v)


class Boss:
    """Boss直聘自动投递。"""

    # 单轮最多跑多少个搜索组合（2026-12-09，与猎聘/智联口径一致）
    MAX_COMBOS_PER_ROUND = 8

    # 组合轮转游标 key（2026-12-09 落盘，存 SQLite 的 task_cursor）
    COMBO_CURSOR_KEY = "boss.combo"

    # `boss_data.delivery_status` 的两个取值
    DELIVERY_STATUS_DELIVERED = "已投递"
    DELIVERY_STATUS_REPEAT = "重复沟通"

    # 连续多少个岗位都是"已沟通过"就认定该关键词已投完、结束本关键词
    MAX_CONSECUTIVE_ALREADY_CHAT = 15

    # 单个关键词内，过验证后重载岗位列表的最大次数
    MAX_VERIFY_RELOAD = 3

    # 每个关键词最多扫多少个岗位（第 1 页的量）
    # 2026-12-22：从 8 提到 24（组合已压缩为关键词 × 城市，单组合加深覆盖；也让"连续 15 个已沟通"提前退出生效）
    MAX_JOBS_PER_KEYWORD = 24

    # 2026-12-22：连续多少个岗位没有投递产出就提前结束该关键词
    MAX_IDLE_JOBS = 10

    # 站点没有"最新发布"排序：用本地已见集合做增量，最近多少天内见过的岗位直接跳过
    SEEN_SKIP_DAYS = 3

    # 2026-12-22：单轮时长预算（投递量预算沿用 RUN_DELIVERY_QUOTA）
    ROUND_TIME_BUDGET_MS = 60 * 60 * 1000

    # 扫描节流：连扫这么多个岗位就喘一口气（仅 Boss）
    SCAN_THROTTLE_EVERY = 1

    # HR 活跃度允许的最大新鲜度等级：今日 / 一日内 / 三日内
    ACTIVE_FRESH_MAX_LEVEL = activity_freshness.THREE_DAYS

    # Boss 首页，UI 搜索的入口
    BOSS_HOME_URL = "https://www.zhipin.com"

    # true=先回首页、在搜索框里做一次真实 UI 搜索再进列表页；false=直接拼 URL 跳转
    USE_UI_SEARCH = False

    # 等待页面加载状态的超时（毫秒），绝不能不设
    LOAD_STATE_TIMEOUT = 10_000

    # 图片选择完成后，等待聊天区出现本人图片消息的最长时间（保留常量）
    IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS = 45

    # 连续多少个岗位出现"页面级故障"才认定为整轮不可用
    MAX_CONSECUTIVE_PAGE_FAILURES = 3

    # 聊天输入框点击的超时（毫秒）
    INPUT_CLICK_TIMEOUT_MS = 5_000

    # 发送按钮点击超时（毫秒）
    SEND_CLICK_TIMEOUT_MS = 8_000

    # 单轮投递量上限：30 个
    RUN_DELIVERY_QUOTA = 30

    # 单日投递量上限：150 个
    DAILY_DELIVERY_QUOTA = 150

    # 最近 60 分钟内的投递数上限（P1-2）
    HOURLY_DELIVERY_QUOTA = 40

    # 静默时段：凌晨 1 点到 7 点不投递（P1-2）
    QUIET_START_HOUR = 1
    QUIET_END_HOUR = 7

    # wait_time 没配或配得不合法时用的秒数
    DEFAULT_WAIT_TIME_SECONDS = 10

    # 薪资上限兜底倍数（保留常量，当前为纯交集判定）
    SALARY_UPPER_RATIO = 2.0

    # 人工过验证的最长等待（2026-12-06 P1-3）
    SLIDER_MANUAL_WAIT_MAX_MS = 15 * 60_000
    # 等待期间重复提示的间隔
    SLIDER_VERIFY_NOTIFY_INTERVAL_MS = 20_000
    # 自动过滑块的尝试次数
    AUTO_SLIDER_ATTEMPTS = 1
    # 是否允许机器去拖滑块。默认关闭，即纯人工。
    AUTO_SLIDER_PASS_ENABLED = False

    # 站点「今天已与 M 位BOSS沟通，还剩 N 次沟通机会。」的数字提取
    SITE_QUOTA_PATTERN = re.compile(r"已与\s*(\d+)\s*位\s*BOSS\s*沟通[^\d]{0,12}(\d+)\s*次")
    # 从详情接口响应里取第一个 encryptId
    RAW_ENCRYPT_ID_PATTERN = re.compile(r'"encryptId"\s*:\s*"([^"]+)"')

    def __init__(
        self,
        boss_service=None,
        cursor_service=None,
        playwright_manager=None,
        risk_config=None,
        local_filter_service=None,
        match_service=None,
    ):
        # 延迟到实例化时解析依赖，避免导入阶段触碰数据库/浏览器
        if boss_service is None:
            boss_service = deps.get_boss_service()
        if cursor_service is None:
            cursor_service = deps.get_task_cursor_service()
        if playwright_manager is None:
            playwright_manager = deps.get_playwright_manager()
        if risk_config is None:
            risk_config = deps.get_risk_config()
        if local_filter_service is None:
            local_filter_service = deps.get_local_filter_service()
        if match_service is None:
            match_service = deps.get_job_match_service()

        self.boss_service = boss_service
        self.cursor_service = cursor_service
        self.playwright_manager = playwright_manager
        self.risk_config = risk_config
        self.local_filter_service = local_filter_service
        self.match_service = match_service
        self._ai_ready_cache: Optional[bool] = None

        # 统一风控：单次上限、失败退避（岗位间隔沿用 wait_time 随机停顿）
        self.risk_guard = RiskGuard("boss", "Boss直聘")

        # 以下属性可直接赋值（对齐 Java @Setter）
        self.page: Optional[Page] = None
        self.config: Optional[BossConfig] = None
        self.progress_callback: Optional[Callable[[str, Optional[int], Optional[int]], None]] = None
        self.should_stop_callback: Optional[Callable[[], bool]] = None

        # ===== 运行状态 =====
        self._risk_control_abort = False
        self._account_blocked = False
        self._account_blocked_url = ""
        self._account_blocked_until = 0
        self._delivered_this_run = 0
        self._quota_probe_tick = 0
        self._quota_drift_detected = False
        self._daily_limit_reached = False
        self._local_quota_reached = False
        self._navigation_count = 0

        self._black_companies: Optional[Set[str]] = None
        self._black_recruiters: Optional[Set[str]] = None
        self._black_jobs: Optional[Set[str]] = None
        # encryptId -> encryptUserId 的映射，用于后续更新投递状态
        self._encrypt_id_to_user_id: Dict[str, str] = {}

        self._result_list: List[Job] = []
        self._last_skip_was_already_chat = False
        self._chatted_encrypt_ids: Optional[Set[str]] = None
        # 已判定跳过岗位的 encryptId 集合（跨轮从 job_evaluation 加载，本轮新判定的补进来）
        self._judged_skip_ids: Optional[Set[str]] = None
        # 跨平台统一去重键（归一化的「标题\u0001公司」）：其他平台已投递/最近已见的岗位
        self._cross_seen_keys: Optional[Set[str]] = None
        self._pre_skipped_already_chat = 0

        # 本地判定配置快照（一轮内不变）
        self._local_filter_snapshot: Optional[Dict[str, Any]] = None

        # target/job.txt 当日已写过的岗位键
        self._raw_json_written_keys: Set[str] = set()
        self._raw_json_lock = threading.Lock()

        # 小时级/静默时段标记
        self._hourly_quota_hit = False
        self._quiet_hours_hit = False

        # 响应监听回调引用
        self._detail_response_handler: Optional[Callable[[Response], None]] = None

    # ==================== 兼容 Java setter 形式 ====================

    def set_page(self, page: Optional[Page]) -> None:
        self.page = page

    def set_config(self, config: Optional[BossConfig]) -> None:
        self.config = config

    def set_progress_callback(self, callback: Optional[Callable[[str, Optional[int], Optional[int]], None]]) -> None:
        self.progress_callback = callback

    def set_should_stop_callback(self, callback: Optional[Callable[[], bool]]) -> None:
        self.should_stop_callback = callback

    def set_chatted_encrypt_ids(self, chatted_encrypt_ids: Optional[Set[str]]) -> None:
        """注入跨轮共享的「已沟通」集合（由 BossJobService 持有，一轮跑完不清空）。"""
        self._chatted_encrypt_ids = chatted_encrypt_ids

    def get_pre_skipped_already_chat(self) -> int:
        """本次任务因"已沟通过"在打开详情页之前就跳过的岗位数。"""
        return self._pre_skipped_already_chat

    # ==================== 内部小工具 ====================

    def _progress(self, message: str, current: Optional[int] = 0, total: Optional[int] = 0) -> None:
        if self.progress_callback is not None:
            self.progress_callback(message, current, total)

    def _is_stopped(self) -> bool:
        if self.should_stop_callback is None:
            return False
        return bool(self.should_stop_callback())

    def _heartbeat(self) -> None:
        if self.playwright_manager is not None:
            try:
                self.playwright_manager.heartbeat("boss")
            except Exception:
                pass

    # ==================== 准备 ====================

    def prepare(self) -> None:
        # 每轮重新读取本地判定配置，保证与 Java 每轮新建实例的行为一致
        self._local_filter_snapshot = None
        self._ai_ready_cache = None
        # 每轮用 config 表最新值重建风控参数：下一轮自动热更新
        snapshot = {}
        if self.risk_config is not None:
            try:
                snapshot = self.risk_config.snapshot()
            except Exception:
                snapshot = {}
        # 账号级风控状态（小时投递窗口 / 降速倍率）持久化，按当前账号作用域隔离
        self.risk_guard = RiskGuard(
            "boss", "Boss直聘", snapshot, state_store=self._state_store()
        )
        # 风控等待（退避/过验证/批次休整）期间也要打心跳，否则会被卡死看门狗误判
        self.risk_guard.set_heartbeat(
            lambda: self.playwright_manager.heartbeat("boss") if self.playwright_manager is not None else None
        )
        # 批次休整 / 等待验证期间响应停止指令
        self.risk_guard.set_stop_checker(
            lambda: bool(self.should_stop_callback is not None and self.should_stop_callback())
        )
        # 等待期间周期性做拟人动作（鼠标小幅移动），降低页面长时间静止带来的机器特征
        self.risk_guard.set_humanizer(lambda: human_mouse_move(self.page))
        # 2026-12-22：加载 AI 已判定跳过的岗位（job_evaluation）与最近已见岗位，跨轮不再重复评估
        try:
            skipped: Set[str] = set()
            if self.match_service is not None and hasattr(self.match_service, "list_skipped_keys"):
                skipped = set(self.match_service.list_skipped_keys("boss") or set())
            try:
                svc = self._seen_svc()
                if svc is not None:
                    skipped |= set(svc.list_recent_keys("boss", self.SEEN_SKIP_DAYS) or set())
            except Exception as e:
                log.debug("Boss 加载最近已见岗位失败（忽略）：%s", e)
            self._judged_skip_ids = set(self._judged_skip_ids or set()) | skipped
            log.info("Boss 已判定跳过/最近已见岗位集合加载完成：%d 条", len(self._judged_skip_ids))
        except Exception as e:
            log.debug("Boss 加载已判定跳过集合失败（忽略）：%s", e)
            if self._judged_skip_ids is None:
                self._judged_skip_ids = set()
        # 2026-12-22：跨平台统一去重（其他平台已投递 + 最近已见，归一化「标题\u0001公司」）
        try:
            svc = self._seen_svc()
            self._cross_seen_keys = (
                set(svc.list_cross_platform_keys(self.SEEN_SKIP_DAYS) or set()) if svc else set()
            )
            log.info("Boss 已加载 %d 条跨平台已投递/最近已见岗位用于去重", len(self._cross_seen_keys))
        except Exception as e:
            log.debug("Boss 加载跨平台去重集合失败（忽略）：%s", e)
            self._cross_seen_keys = set()
        # 调整 boss_data 表结构：将 encrypt_id、encrypt_user_id 前置
        try:
            self.boss_service.ensure_boss_data_column_order()
        except Exception:
            pass
        # 2026-12-06：建索引
        try:
            self.boss_service.ensure_boss_data_indexes()
        except Exception:
            pass
        # 从数据库加载黑名单
        self._black_companies = self.boss_service.get_black_companies()
        self._black_recruiters = self.boss_service.get_black_recruiters()
        self._black_jobs = self.boss_service.get_black_jobs()

        log.info(
            "黑名单加载完成: 公司(%d) 招聘者(%d) 职位(%d)",
            len(self._black_companies) if self._black_companies is not None else 0,
            len(self._black_recruiters) if self._black_recruiters is not None else 0,
            len(self._black_jobs) if self._black_jobs is not None else 0,
        )
        # 不在页面初始化阶段入库，仅用于后续点击卡片时按需入库

    # ==================== 页面自愈 ====================

    def _is_page_dead(self) -> bool:
        """浏览器页面是否已不可用（窗口被关掉 / Chrome 崩溃）。"""
        try:
            return self.page is None or self.page.is_closed()
        except Exception:
            return True

    def recover_page_if_dead(self) -> bool:
        """页面失效时重建浏览器并刷新页面引用。"""
        if self.playwright_manager is None:
            return False
        for attempt in range(1, 3):
            if self._is_stopped():
                return False
            try:
                log.info("Boss浏览器已关闭，正在重建（第%d/2次）", attempt)
                self.playwright_manager.ensure_ready("boss")
                fresh = self.playwright_manager.get_boss_page()
                if fresh is not None and not fresh.is_closed():
                    self.page = fresh
                    # 新页面没有任何监听，重新注册一遍
                    self.prepare()
                    log.info("Boss浏览器重建完成，继续投递")
                    self._progress("Boss浏览器已恢复，继续投递", 0, 0)
                    return True
            except Exception as e:
                log.warn("Boss浏览器第 %d 次重建失败：%s", attempt, e)
            sleep(5 if attempt == 1 else 15)
        return False

    def _ensure_page_alive(self) -> bool:
        """本轮开始/每个关键词前确认页面还活着；死了就重建。"""
        if not self._is_page_dead():
            return True
        return self.recover_page_if_dead()

    # ==================== 执行投递 ====================

    def execute(self) -> int:
        """执行投递，返回本轮成功结果列表长度。"""
        # 复位风控计数（批次计数 / 连续失败）
        self.risk_guard.reset()
        self._risk_control_abort = False
        self._account_blocked = False
        self._account_blocked_url = ""
        self._account_blocked_until = 0
        self._delivered_this_run = 0
        self._daily_limit_reached = False
        self._local_quota_reached = False
        self._navigation_count = 0

        config = self.config
        # 2026-12-22：检索与判定解耦——组合只按「关键词 × 城市」展开；
        # 经验 / 学历 / 薪资全部交给本地判定与 AI 过滤（URL 不再带这些筛选）。
        all_combos = search_combos.expand(
            config.keywords,
            config.city_code,
            [],
            [],
            [],
            [],
        )
        total_combos = len(all_combos)
        if total_combos == 0:
            self._progress("未配置关键词，执行结束", 0, 0)
            return len(self._result_list)
        log.info(
            "[Boss] 搜索组合展开：%d 个组合（关键词 × 城市；经验/学历/薪资交给本地判定与 AI）",
            total_combos,
        )
        # 2026-12-22：按历史产出排序组合（高产出优先、长期零产出降权），取代固定游标轮转
        all_combos = self._order_combos(all_combos)
        run_count = min(self.MAX_COMBOS_PER_ROUND, total_combos)
        if run_count < total_combos:
            log.info(
                "[Boss] 本轮按产出排序取前 %d 个组合（全量 %d 个，其余下一轮继续）",
                run_count,
                total_combos,
            )
        round_combos: List[search_combos.Combo] = list(all_combos[:run_count])
        self._round_started_at = time.time()

        city_codes = config.city_code or []
        for city_code in city_codes:
            if self._is_stopped():
                self._progress("用户取消投递", 0, 0)
                break
            # 今日配额已满：站点亲口说的，继续跑只是空转，主动退出
            if self._daily_limit_reached:
                self._progress("Boss今日沟通次数已达上限，任务结束（等配额恢复后再启动）", 0, 0)
                break
            # 账号级封禁：一个请求都不要再发，连下一个城市也不去
            if self._account_blocked:
                self._progress("Boss账号已被限制访问（403），本次任务立即停止", 0, 0)
                break
            # 投满一批不再结束任务：canDeliver 内部会休整后继续（恒返回 true）
            self.risk_guard.can_deliver()
            # 取本轮切片里属于本城市的组合（保持 expand 的顺序）
            city_combos = [c for c in round_combos if c.city == city_code]
            if not city_combos:
                continue
            self._post_job_by_city(city_code, city_combos, total_combos)
            if self._is_stopped():
                self._progress("用户取消投递", 0, 0)
                break

        if self._account_blocked:
            log.error("Boss账号已被限制访问（403），本次任务终止，共发起 %d 个沟通", len(self._result_list))
        elif self._daily_limit_reached:
            log.info("Boss今日沟通次数已达上限，本次任务结束，共发起 %d 个沟通", len(self._result_list))
        timing = self.risk_guard.format_timings()
        if timing:
            log.info("[Boss] 本轮耗时分布：%s", timing)
        return len(self._result_list)

    def get_result_list(self) -> List[Job]:
        return list(self._result_list)

    def is_daily_limit_reached(self) -> bool:
        """本次任务是否因"今日沟通次数已达上限"而结束。"""
        return self._daily_limit_reached

    # ==================== 从聊天记录更新黑名单 ====================

    def update_blacklist_from_chats(self) -> Dict[str, Set[str]]:
        """扫描 Boss 聊天列表，把 HR 明确拒绝过的公司写进黑名单。

        与猎聘 / 智联保持一致：只有最后一条消息命中拒绝话术才拉黑，
        不会因为会话被归档或平台分类就整公司拉黑。
        """
        if self.page is None:
            log.warning("[Boss] 页面不可用，跳过聊天记录扫描")
            return {
                "blackCompanies": set(self._black_companies or set()),
                "blackRecruiters": set(self._black_recruiters or set()),
                "blackJobs": set(self._black_jobs or set()),
            }
        if self._black_companies is None:
            try:
                self._black_companies = set(self.boss_service.get_black_companies())
            except Exception:
                self._black_companies = set()
        try:
            self._progress("正在扫描 Boss 聊天记录，自动整理黑名单…", 0, 0)
            self.page.goto("https://www.zhipin.com/web/geek/chat", timeout=30000, wait_until="domcontentloaded")
            sleep(3)
        except Exception as e:
            log.warning("[Boss] 打开聊天页失败，跳过黑名单扫描：%s", e)
            return {
                "blackCompanies": set(self._black_companies or set()),
                "blackRecruiters": set(self._black_recruiters or set()),
                "blackJobs": set(self._black_jobs or set()),
            }

        new_blacklist_count = 0
        should_break = False
        scroll_rounds = 0
        last_item_count = -1
        stalled_rounds = 0
        while not should_break and scroll_rounds < 30:
            try:
                bottom_locator = self.page.locator(FINISHED_TEXT)
                if bottom_locator.count() > 0 and bottom_locator.text_content() == "没有更多了":
                    should_break = True
            except Exception:
                pass

            items = self.page.locator(CHAT_LIST_ITEM)
            item_count = items.count()
            if item_count == last_item_count:
                stalled_rounds += 1
            else:
                stalled_rounds = 0
                last_item_count = item_count
            if stalled_rounds >= 2:
                break

            for i in range(item_count):
                try:
                    company_elements = self.page.locator(COMPANY_NAME_IN_CHAT)
                    message_elements = self.page.locator(LAST_MESSAGE)

                    if i >= company_elements.count() or i >= message_elements.count():
                        break

                    company_name = None
                    message = None
                    retry_count = 0

                    while True:
                        try:
                            company_name = company_elements.nth(i).text_content()
                            message = message_elements.nth(i).text_content()
                            break
                        except Exception:
                            retry_count += 1
                            if retry_count >= 2:
                                log.info("尝试获取元素文本2次失败，放弃本次获取")
                                break
                            log.info("页面元素已变更，正在重试第%d次获取元素文本...", retry_count)
                            sleep(1)

                    if company_name is not None and message is not None:
                        # 判定规则统一走 reject_phrases
                        if reject_phrases.is_rejection(message):
                            cleaned = reject_phrases.clean_company_name(company_name)
                            if cleaned is None:
                                continue
                            if self._black_companies and any(p in cleaned for p in self._black_companies):
                                continue
                            if reject_phrases.is_usable_company_name(cleaned):
                                if self._black_companies is None:
                                    self._black_companies = set()
                                self._black_companies.add(cleaned)
                                # 保存到数据库（统一黑名单）
                                self.boss_service.add_blacklist("boss", "company", cleaned)
                                new_blacklist_count += 1
                                log.info("[Boss] 自动加入黑名单：%s（回复：%s）", cleaned, message)
                except Exception as e:
                    log.error("寻找黑名单公司异常...: %s", e)

            if should_break:
                break
            scroll_rounds += 1
            try:
                scroll_element = self.page.locator(SCROLL_LOAD_MORE)
                if scroll_element.count() > 0:
                    scroll_element.scroll_into_view_if_needed()
                else:
                    self.page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)")
                sleep(1)
            except Exception as e:
                log.error("滚动元素出错: %s", e)
                break
        log.info(
            "[Boss] 黑名单公司数量：%d，本次新增：%d",
            len(self._black_companies) if self._black_companies is not None else 0,
            new_blacklist_count,
        )
        if new_blacklist_count > 0:
            self._progress("黑名单已更新：新增 %d 家聊天记录明确拒绝的公司" % new_blacklist_count, 0, 0)
        else:
            self._progress("聊天记录里没有新的明确拒绝信息，黑名单未变更", 0, 0)

        result: Dict[str, Set[str]] = {}
        result["blackCompanies"] = set(self._black_companies) if self._black_companies is not None else set()
        result["blackRecruiters"] = set(self._black_recruiters) if self._black_recruiters is not None else set()
        result["blackJobs"] = set(self._black_jobs) if self._black_jobs is not None else set()
        return result

    # ==================== 城市内组合处理 ====================

    def _post_job_by_city(
        self,
        city_code: str,
        combos: List[search_combos.Combo],
        total_combos: int,
    ) -> None:
        for combo in combos:
            # 2026-12-22：单轮时长预算（投递量预算由 RUN_DELIVERY_QUOTA 控制）
            if (time.time() - getattr(self, "_round_started_at", time.time())) * 1000 >= self.ROUND_TIME_BUDGET_MS:
                log.info("[Boss] 本轮已达单轮时长预算，结束剩余组合")
                self._progress("本轮已达单轮时长预算，收尾", 0, 0)
                return
            delivered_before = len(self._result_list)
            keyword = combo.keyword
            # 2026-12-14：每个组合的年限/学历/薪资单独下发，URL 必须在循环内按 combo 重算
            search_url = self.build_search_url(
                self.config, city_code, combo.experience, combo.degree, None, combo.salary
            )
            # 检查是否需要停止
            if self._is_stopped():
                self._progress("用户取消投递", 0, 0)
                return
            # 今日配额已满：整轮退出，不再换关键词空转
            if self._daily_limit_reached:
                quota_reason = self._describe_quota_stop()
                log.warn("【%s】%s，结束剩余关键词", keyword, quota_reason)
                self._progress(quota_reason + "，任务结束", 0, 0)
                return
            # 账号级封禁：不再处理任何后续关键词
            if self._account_blocked:
                log.error("【%s】账号已被站点拦截，跳过剩余全部关键词", keyword)
                self._progress("Boss账号已被限制访问（403），本次任务立即停止", 0, 0)
                return
            # 投递量到阈值：我们自己的刹车，不依赖站点弹窗
            if self._run_quota_reached():
                quota_reason = self._describe_quota_stop()
                log.warn("【%s】%s，主动收尾不再换关键词", keyword, quota_reason)
                self._progress(quota_reason + "，任务收尾", 0, 0)
                return
            # 风控闸门已取消：这里只兜底处理"验证期间页面彻底不可用"的极端情况
            if self._risk_control_abort:
                log.warn("【%s】检测到验证中断标记，重置后继续", keyword)
                self._risk_control_abort = False

            post_count = 0
            encoded_keyword = quote_plus(keyword if keyword is not None else "")
            url = search_url + ("&" if "?" in search_url else "?") + "query=" + encoded_keyword
            # 每次进入一个新的「关键词 + 城市」组合都要重新导航一次列表页，先随机停
            prev_navigation_count = self._navigation_count
            self._navigation_count += 1
            if prev_navigation_count > 0:
                self.risk_guard.pause_between_keywords(self._is_stopped)
                if self._is_stopped():
                    self._progress("用户取消投递", 0, 0)
                    return

            # 单个关键词失败不该让整个投递任务中止，下面整段都包在 try 里
            try:
                # 页面要是被关掉了，先重建再进列表
                if not self._ensure_page_alive():
                    log.error("【%s】浏览器页面不可用且重建失败，本次任务无法继续", keyword)
                    self._progress("浏览器多次重建失败，本次任务结束", 0, 0)
                    return
                # 进列表页 + 等列表渲染，整段带重试
                self._open_job_list_with_retry(keyword, url, city_code)

                # 1. 滚动加载岗位列表
                last_count = -1
                stable_tries = 0
                stale_hits = 0
                loaded_all = False
                for i in range(300):
                    # 滚动加载最长可能跑几分钟，同样要打心跳
                    self._heartbeat()
                    # 停止检查
                    if self._is_stopped():
                        self._progress("用户取消投递", 0, 0)
                        return
                    # 今日配额已满：不必再加载列表，直接退出整轮
                    if self._daily_limit_reached:
                        self._progress("Boss今日沟通次数已达上限，任务结束", 0, 0)
                        return
                    # 每滚 5 轮看一次列表页有没有配额横幅
                    if i > 0 and i % 5 == 0 and self._has_daily_limit_signal(self.page):
                        log.warn("列表页出现今日上限提示，结束本关键词加载")
                        self._daily_limit_reached = True
                        self._progress("Boss今日沟通次数已达上限，任务结束", 0, 0)
                        return
                    try:
                        footer_visible = False
                        footer = self.page.locator("div#footer, #footer")
                        if footer.count() > 0 and footer.first.is_visible():
                            footer_visible = True
                        if footer_visible and stable_tries >= 2:
                            log.info("【%s】已滚动到底部且连续 %d 轮无新增，判定加载完毕", keyword, stable_tries)
                            loaded_all = True
                            break
                        # 按视口高度的90%渐进滚动，触发懒加载
                        self.page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))")

                        cards_probe = self.page.locator(
                            "//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]"
                        )
                        current_count = cards_probe.count()
                        # 已加载够第 1 页的量就停止滚动
                        if current_count >= self.MAX_JOBS_PER_KEYWORD:
                            log.info("【%s】已加载 %d 个岗位（第 1 页），停止滚动进入投递", keyword, current_count)
                            loaded_all = True
                            break
                        if current_count == last_count:
                            stable_tries += 1
                        else:
                            stable_tries = 0
                        last_count = current_count

                        if stable_tries >= 3:  # 连续多次无新增，则强制触底一次
                            self.page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)")

                        if stable_tries >= 8:
                            log.info("【%s】连续 %d 轮没有新增岗位，判定已加载完毕", keyword, stable_tries)
                            loaded_all = True
                            break
                    except Exception as e:
                        if not self.is_stale_object_error(e):
                            raise
                        stale_hits += 1
                        if stale_hits > 20:
                            log.warn("【%s】滚动期间反复出现失效对象异常(%d次)，停止继续加载", keyword, stale_hits)
                            break
                        sleep(1)
                if not loaded_all:
                    log.warn("【%s】滚动到达 300 轮上限仍未确认加载完毕，按当前已加载的岗位继续", keyword)

                # 统计最终岗位数量
                loaded_count = self._count_job_cards()
                log.info("【%s】岗位已全部加载，总数:%d", keyword, loaded_count)
                self._progress("岗位加载完成：" + _jstr(keyword), 0, loaded_count)

                # 2. 回到页面顶部
                self.page.evaluate("() => window.scrollTo(0, 0)")
                sleep(1)

                # 3. 逐个遍历所有岗位
                cards = self.page.locator(
                    "//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]"
                )
                count = min(cards.count(), self.MAX_JOBS_PER_KEYWORD)
                consecutive_failures = 0
                consecutive_already_chat = 0
                verify_reload_count = 0

                i = 0
                last_delivered_count = len(self._result_list)
                consecutive_no_delivery = 0
                while i < count:
                    # 2026-12-22：连续 N 个岗位没有投递产出就提前结束该关键词
                    if i > 0:
                        if len(self._result_list) > last_delivered_count:
                            consecutive_no_delivery = 0
                        else:
                            consecutive_no_delivery += 1
                        last_delivered_count = len(self._result_list)
                        if consecutive_no_delivery >= self.MAX_IDLE_JOBS:
                            log.info(
                                "【%s】连续 %d 个岗位没有投递产出，提前结束该关键词",
                                keyword,
                                consecutive_no_delivery,
                            )
                            self._progress("【" + _jstr(keyword) + "】连续无产出，结束该关键词", i, count)
                            return
                    # 扫描节流（只有 Boss 生效）
                    if i > 0 and i % self.SCAN_THROTTLE_EVERY == 0:
                        self.risk_guard.pause_between_scans(self._is_stopped)
                    # 每处理一个岗位打一次进度心跳
                    self._heartbeat()
                    # 检查是否需要停止
                    if self._is_stopped():
                        self._progress("用户取消投递", i, count)
                        return
                    # 今日配额已满
                    if self._daily_limit_reached:
                        quota_reason = self._describe_quota_stop()
                        log.warn("【%s】%s，结束本关键词剩余 %d 个岗位", keyword, quota_reason, count - i)
                        self._progress(quota_reason + "，任务结束", i, count)
                        return
                    # 账号被 403 拦截：立刻停，剩下的岗位一个都不点
                    if self._account_blocked:
                        log.error("【%s】账号已被站点拦截，结束本关键词剩余 %d 个岗位", keyword, count - i)
                        self._progress("Boss账号已被限制访问（403），本次任务立即停止", i, count)
                        return
                    # 我们自己的量闸
                    if self._run_quota_reached():
                        quota_reason = self._describe_quota_stop()
                        log.warn("【%s】%s，结束本关键词剩余 %d 个岗位", keyword, quota_reason, count - i)
                        self._progress(quota_reason + "，任务收尾", i, count)
                        return
                    # 投满一批不再结束任务
                    self.risk_guard.can_deliver()

                    # 重新获取卡片，避免元素过期
                    cards = self.page.locator(
                        "//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]"
                    )
                    # 点击前先看卡片链接里的 encryptId：最近已见/已判定跳过的岗位不再点开详情（省一次请求）
                    try:
                        probe_href = cards.nth(i).locator("a.more-job-btn").first.get_attribute("href")
                        probe_id = self.extract_encrypt_id(probe_href)
                        if self._is_judged_skip(probe_id):
                            log.debug("岗位已判定跳过/最近已见，跳过点击详情：encryptId=%s", probe_id)
                            i += 1
                            continue
                    except Exception:
                        pass
                    # 在点击卡片时同步等待岗位详情接口返回，随后解析并入库
                    detail_resp: Optional[Response] = None
                    try:
                        if i == 0 and count > 1:
                            # 第一个卡片默认展开不会触发请求：先切到第二个，再切回第一个
                            second_card = cards.nth(1)
                            second_card.click()
                            sleep(1)
                            first_card = cards.nth(0)
                            with self.page.expect_response(self._is_detail_response) as info:
                                first_card.click()
                            detail_resp = info.value
                        else:
                            card_to_click = cards.nth(i)
                            with self.page.expect_response(self._is_detail_response) as info:
                                card_to_click.click()
                            detail_resp = info.value
                    except Exception:
                        pass
                    if detail_resp is None:
                        try:
                            log.warning(
                                "【%s】第 %d 个岗位未捕获到详情接口响应，重试点击卡片获取岗位JD",
                                keyword, i + 1,
                            )
                            card_retry = cards.nth(i)
                            with self.page.expect_response(self._is_detail_response, timeout=8000) as info:
                                card_retry.click()
                            detail_resp = info.value
                        except Exception as retry_err:
                            log.warning(
                                "【%s】第 %d 个岗位重试后仍无法获取详情响应，JD 将缺失：%s",
                                keyword, i + 1, retry_err,
                            )
                    sleep(1)

                    # 统一从请求返回的 JSON 中获取数据并做过滤
                    job_name: Optional[str] = None
                    job_salary: Optional[str] = None
                    tags: List[str] = []
                    job_desc: Optional[str] = None
                    boss_name: Optional[str] = None
                    boss_active: Optional[str] = None
                    boss_company: Optional[str] = None
                    boss_job_title: Optional[str] = None
                    job_encrypt_id: Optional[str] = None
                    job_area_raw: Optional[str] = None
                    job_city: Optional[str] = None
                    job_exp: Optional[str] = None
                    job_deg: Optional[str] = None
                    job_scale: Optional[str] = None

                    if detail_resp is not None:
                        try:
                            body = detail_resp.text()
                            # 保存原始 JSON 便于调试
                            self._append_raw_json(body)
                            # 解析并入库（仅在点击卡片触发时执行）
                            self._process_job_detail_json_and_insert(body)

                            # 从 JSON 构建用于投递与过滤的字段
                            root = json.loads(body)
                            zp_data = _opt_obj(root, "zpData")
                            job_info = _opt_obj(zp_data, "jobInfo")
                            brand = _opt_obj(zp_data, "brandComInfo")
                            boss_info = _opt_obj(zp_data, "bossInfo")

                            if job_info is not None:
                                job_name = _opt_str(job_info, "jobName", "")
                                job_salary = _opt_str(job_info, "salaryDesc", "")
                                city = _opt_str(job_info, "locationName", "")
                                job_city = city
                                exp = _opt_str(job_info, "experienceName", "")
                                deg = _opt_str(job_info, "degreeName", "")
                                if city:
                                    tags.append(city)
                                if exp:
                                    tags.append(exp)
                                if deg:
                                    tags.append(deg)
                                # 本地判定用：经验/学历原文
                                job_exp = exp
                                job_deg = deg
                                job_desc = _opt_str(job_info, "postDescription", "")
                                # 地域过滤用：locationName(地级市) + address(含区县) 一起拼
                                job_area_raw = _jstr(city) + " " + _jstr(_opt_str(job_info, "address", ""))
                                # 去重用：encryptId 是平台侧稳定的岗位标识
                                job_encrypt_id = _opt_str(job_info, "encryptId", None)

                            if boss_info is not None:
                                boss_name = _opt_str(boss_info, "name", "")
                                boss_active = _opt_str(boss_info, "activeTimeDesc", "")
                                boss_job_title = _opt_str(boss_info, "title", "")

                            if brand is not None:
                                boss_company = _opt_str(brand, "brandName", "")
                                # 企业规模：brandComInfo.scaleName（如 "1000-9999人"）
                                job_scale = _opt_str(brand, "scaleName", "")
                        except Exception as e:
                            log.debug("点击卡片后解析岗位详情用于过滤失败：%s", e)

                    # 接口没抓到详情时，从卡片 DOM 兜底读字段
                    if job_name is None or job_name == "" or boss_company is None or boss_company == "":
                        card = cards.nth(i)
                        if job_name is None or job_name == "":
                            job_name = self.safe_text(card, "a.job-name")
                        if boss_company is None or boss_company == "":
                            boss_company = self.safe_text(card, "span.boss-name")
                        if job_salary is None or job_salary == "":
                            job_salary = self.safe_text(card, ".job-salary, span.salary")
                        if boss_name is None or boss_name == "":
                            boss_name = self.safe_text(card, ".info-public em, .boss-info em")
                        if boss_job_title is None or boss_job_title == "":
                            boss_job_title = self.safe_text(card, ".info-public, .boss-info")

                    # 详情接口没返回时，从卡片链接兜底 encryptId
                    if job_encrypt_id is None or job_encrypt_id == "":
                        for link_sel in ("a.more-job-btn", "a[href*='/job_detail/']", "a[href*='job_detail']"):
                            try:
                                href = cards.nth(i).locator(link_sel).first.get_attribute("href")
                                job_encrypt_id = self.extract_encrypt_id(href)
                                if job_encrypt_id:
                                    break
                            except Exception:
                                continue

                    # 详情接口没返回城市时，从卡片兜底读城市（跨平台去重用）
                    if job_city is None or job_city == "":
                        try:
                            job_city = self.safe_text(cards.nth(i), "span.company-location")
                        except Exception:
                            pass

                    # 地域原文采集（优先读卡片，详情作兜底）；区域过滤或城市白名单启用时都需要
                    if (
                        self._area_filter_active(city_code) or self._location_whitelist_active()
                    ) and (job_area_raw is None or not job_area_raw.strip()):
                        card_area = self.safe_text(cards.nth(i), "span.company-location")
                        if card_area is not None and card_area.strip():
                            job_area_raw = card_area

                    # ===== 过滤 =====
                    if (
                        job_name is not None
                        and self._black_jobs is not None
                        and any(p in job_name for p in self._black_jobs)
                    ):
                        term = self.find_matched_term(self._black_jobs, job_name)
                        log.info(
                            "被过滤：职位黑名单命中 | 公司：%s | 岗位：%s | 关键词：%s",
                            _jstr(boss_company),
                            job_name,
                            term if term is not None else "",
                        )
                        i += 1
                        continue

                    ai_ready = self._ai_match_ready()
                    local_direction_skip = None
                    if not ai_ready:
                        _blf = self._lf()
                        if _blf.get("relevance") is None or _blf.get("relevance") == 1:
                            local_direction_skip = job_relevance.direction_skip_reason(
                                job_name,
                                LocalFilterService.split(_blf.get("relevanceInclude")),
                            )
                    active_max_level = self._active_fresh_max_level()
                    if (
                        not ai_ready
                        and active_max_level >= 0
                        and boss_active is not None
                        and boss_active != ""
                        and not activity_freshness.within(boss_active, active_max_level)
                    ):
                        if local_direction_skip is not None:
                            log.info(
                                "被过滤：HR活跃状态不满足本地判定且方向未命中，跳过 | 公司：%s | 岗位：%s | 活跃：%s | 要求：%s",
                                _jstr(boss_company),
                                _jstr(job_name),
                                boss_active,
                                self._lf().get("activity"),
                            )
                        else:
                            activity_reason = "招聘者活跃度【%s】不满足本地判定要求" % boss_active
                            log.info(
                                "被过滤：HR活跃状态不满足本地判定，已放入待投递区 | 公司：%s | 岗位：%s | 活跃：%s | 要求：%s",
                                _jstr(boss_company),
                                _jstr(job_name),
                                boss_active,
                                self._lf().get("activity"),
                            )
                            self._remember_judged_skip(
                                job_encrypt_id, job_name or "", boss_company or "", job_city or ""
                            )
                            self._record_pending_skip(
                                job_name, boss_company, job_salary, ", ".join(tags),
                                job_exp, job_deg, job_desc, job_encrypt_id, activity_reason,
                            )
                        i += 1
                        continue

                    if (
                        boss_company is not None
                        and self._black_companies is not None
                        and any(p in boss_company for p in self._black_companies)
                    ):
                        term = self.find_matched_term(self._black_companies, boss_company)
                        log.info(
                            "被过滤：公司黑名单命中 | 公司：%s | 岗位：%s | 关键词：%s",
                            boss_company,
                            _jstr(job_name),
                            term if term is not None else "",
                        )
                        i += 1
                        continue

                    if self._black_recruiters is not None and len(self._black_recruiters) > 0:
                        hr_hit = (
                            boss_name is not None
                            and boss_name != ""
                            and any(p in boss_name for p in self._black_recruiters)
                        ) or (
                            boss_job_title is not None
                            and boss_job_title != ""
                            and any(p in boss_job_title for p in self._black_recruiters)
                        )
                        if hr_hit:
                            term = self.find_matched_term(
                                self._black_recruiters, boss_name if boss_name is not None else ""
                            )
                            if term is None:
                                term = self.find_matched_term(
                                    self._black_recruiters,
                                    boss_job_title if boss_job_title is not None else "",
                                )
                            log.info(
                                "被过滤：招聘者黑名单命中 | 公司：%s | 岗位：%s | 招聘者：%s/%s | 关键词：%s",
                                _jstr(boss_company),
                                _jstr(job_name),
                                _jstr(boss_name),
                                _jstr(boss_job_title),
                                term if term is not None else "",
                            )
                            i += 1
                            continue

                    # 地域过滤（可选）
                    if self._area_filter_active(city_code):
                        if job_area_raw is None or not self.contains_any(job_area_raw, self.config.area_filter):
                            log.info(
                                "被过滤：地域不在指定范围%s | 公司：%s | 岗位：%s | 地域：%s",
                                self.config.area_filter,
                                _jstr(boss_company),
                                _jstr(job_name),
                                _jstr(job_area_raw),
                            )
                            i += 1
                            continue

                    # 期望城市白名单（2026-12-23）：拦截搜索列表混入的异地岗位，
                    # 不论当前搜索城市是什么、是否 AI 匹配，都必须在用户选择的城市内
                    location_skip = self.location_skip_reason(job_city, job_area_raw)
                    if location_skip is not None:
                        log.info(
                            "被过滤：%s | 公司：%s | 岗位：%s | 地域：%s",
                            location_skip,
                            _jstr(boss_company),
                            _jstr(job_name),
                            _jstr(job_area_raw or job_city),
                        )
                        i += 1
                        continue

                    # 已判定跳过去重（2026-12-22）：此前 AI 判过 skip/pending 的岗位不再重复评估
                    if self._is_judged_skip(job_encrypt_id):
                        log.info(
                            "已判定跳过（库内/AI记录），跳过 | 公司：%s | 岗位：%s",
                            _jstr(boss_company),
                            _jstr(job_name),
                        )
                        i += 1
                        continue
                    # 跨平台去重（2026-12-22）：其他平台已投递或最近已见的岗位不再重复判定/投递
                    if self._is_cross_seen(job_city, job_name, boss_company):
                        log.info(
                            "跨平台已投递/已见，跳过 | 公司：%s | 岗位：%s",
                            _jstr(boss_company),
                            _jstr(job_name),
                        )
                        self._mark_seen(
                            job_encrypt_id, job_name or "", boss_company or "", "跨平台去重",
                            job_city or "",
                        )
                        i += 1
                        continue
                    # AI 匹配决策：读取 JD 与简历语义匹配；未启用或降级时沿用本地规则兜底
                    decision = None
                    match_result = None
                    if ai_ready and self.match_service is not None:
                        account_key = ""
                        try:
                            account_key = self.boss_service.current_account_key()
                        except Exception:
                            pass
                        match_job = {
                            "jobKey": job_encrypt_id or f"{_jstr(boss_company)}|{_jstr(job_name)}",
                            "jobTitle": _jstr(job_name),
                            "companyName": _jstr(boss_company),
                            "salary": _jstr(job_salary),
                            "location": ", ".join(tags),
                            "experience": _jstr(job_exp),
                            "degree": _jstr(job_deg),
                            "jobUrl": ("https://www.zhipin.com/job_detail/" + job_encrypt_id + ".html")
                            if job_encrypt_id
                            else "",
                            "jdText": job_desc if job_desc is not None else "",
                            "recruiter": boss_name or "",
                            "recruiterTitle": boss_job_title or "",
                            "accountKey": account_key,
                        }
                        match_result = self._evaluate_ai_match(match_job)
                        decision = match_result.get("decision")
                    if decision == "pending":
                        self._remember_judged_skip(
                            job_encrypt_id, job_name or "", boss_company or "", job_city or ""
                        )
                        log.info(
                            "AI匹配进入待投递区（综合 %.1f 分）| 公司：%s | 岗位：%s",
                            float((match_result or {}).get("finalScore") or 0.0),
                            _jstr(boss_company),
                            _jstr(job_name),
                        )
                        i += 1
                        continue
                    if decision == "skip":
                        self._remember_judged_skip(
                            job_encrypt_id, job_name or "", boss_company or "", job_city or ""
                        )
                        log.info(
                            "AI匹配跳过（综合 %.1f 分）| 公司：%s | 岗位：%s | 原因：%s",
                            float((match_result or {}).get("finalScore") or 0.0),
                            _jstr(boss_company),
                            _jstr(job_name),
                            "；".join((match_result or {}).get("reasons") or []),
                        )
                        i += 1
                        continue
                    if decision != "auto_apply":
                        # 方向闸门先判：方向不相关直接跳过，不进待投递
                        relevance_skip = None
                        blf = self._lf()
                        if blf.get("relevance") is None or blf.get("relevance") == 1:
                            relevance_skip = job_relevance.direction_skip_reason(
                                job_name,
                                LocalFilterService.split(blf.get("relevanceInclude")),
                            )
                        if relevance_skip is not None:
                            self._remember_judged_skip(
                                job_encrypt_id, job_name or "", boss_company or "", job_city or ""
                            )
                            log.info(
                                "被过滤：%s | 公司：%s | 岗位：%s",
                                relevance_skip,
                                _jstr(boss_company),
                                _jstr(job_name),
                            )
                            i += 1
                            continue

                        # 方向相关但本地判定（学历 / 经验 / 企业规模 / 薪资）未命中 -> 待投递区
                        local_skip = self.local_filter_skip_reason(job_salary, job_deg, job_exp, job_scale)
                        if local_skip is not None:
                            self._remember_judged_skip(
                                job_encrypt_id, job_name or "", boss_company or "", job_city or ""
                            )
                            log.info(
                                "被过滤：%s，已放入待投递区 | 公司：%s | 岗位：%s",
                                local_skip,
                                _jstr(boss_company),
                                _jstr(job_name),
                            )
                            self._record_pending_skip(
                                job_name, boss_company, job_salary, ", ".join(tags),
                                job_exp, job_deg, job_desc, job_encrypt_id, local_skip,
                            )
                            i += 1
                            continue
                    elif match_result is not None:
                        log.info(
                            "AI匹配通过，自动投递（综合 %.1f 分）| 公司：%s | 岗位：%s",
                            float(match_result.get("finalScore") or 0.0),
                            _jstr(boss_company),
                            _jstr(job_name),
                        )

                    # 创建 Job 对象
                    job = Job()
                    job.jobName = job_name if job_name is not None else ""
                    job.salary = job_salary if job_salary is not None else ""
                    job.jobArea = ", ".join(tags)
                    job.companyName = boss_company if boss_company is not None else ""
                    job.recruiter = boss_name if boss_name is not None else ""
                    job.jobInfo = job_desc if job_desc is not None else ""
                    job.encryptId = job_encrypt_id

                    # 输出
                    self._progress("正在投递：" + _jstr(job_name), i + 1, count)
                    # 单个岗位的失败绝不能冒泡到关键词级（页面级故障除外）
                    try:
                        # 已沟通岗位：不必新开标签页导航详情，直接跳过
                        if self._should_skip_as_already_chat(job):
                            self._last_skip_was_already_chat = True
                            self._pre_skipped_already_chat += 1
                            consecutive_already_chat += 1
                            log.debug(
                                "岗位【%s·%s】已沟通过（库内记录），跳过详情页",
                                job.companyName,
                                job.jobName,
                            )
                            if consecutive_already_chat >= self.MAX_CONSECUTIVE_ALREADY_CHAT:
                                log.info(
                                    "【%s】连续 %d 个岗位都是已沟通过的，判定该关键词已投完，跳过剩余 %d 个岗位",
                                    keyword,
                                    consecutive_already_chat,
                                    count - i - 1,
                                )
                                self._progress("【" + _jstr(keyword) + "】岗位均已沟通过，结束该关键词", i + 1, count)
                                break
                            i += 1
                            continue

                        if self.resume_submission(keyword, job):
                            post_count += 1
                            # 本轮计数：单轮配额刹车用（跨关键词累加）
                            self._delivered_this_run += 1
                            consecutive_failures = 0
                            consecutive_already_chat = 0
                            self.risk_guard.on_delivered()
                            # 记进已沟通集合
                            self._remember_chatted(job)
                        elif self._last_skip_was_already_chat:
                            consecutive_already_chat += 1
                            if consecutive_already_chat >= self.MAX_CONSECUTIVE_ALREADY_CHAT:
                                log.info(
                                    "【%s】连续 %d 个岗位都是已沟通过的，判定该关键词已投完，跳过剩余 %d 个岗位",
                                    keyword,
                                    consecutive_already_chat,
                                    count - i - 1,
                                )
                                self._progress("【" + _jstr(keyword) + "】岗位均已沟通过，结束该关键词", i + 1, count)
                                break
                        else:
                            consecutive_already_chat = 0
                    except Exception as job_error:
                        if self.is_page_broken_error(job_error):
                            # 页面/浏览器级故障
                            consecutive_failures += 1
                            if consecutive_failures >= self.MAX_CONSECUTIVE_PAGE_FAILURES:
                                raise
                        else:
                            consecutive_failures = 0
                        log.warn(
                            "岗位投递异常，跳过继续下一个 | 公司：%s | 岗位：%s | 原因：%s",
                            job.companyName,
                            job.jobName,
                            self.first_line(str(job_error)),
                        )

                    # 为避免点击下面的卡片触发页面刷新：在点击5个卡片之后，每次点击后适度下滑
                    try:
                        if i >= 5:
                            self.page.evaluate("() => window.scrollBy(0, 140)")
                            sleep(1)
                    except Exception:
                        pass

                    # 按 wait_time 降速
                    self._pause_between_jobs()

                    # 停顿期间可能已经被弹到安全验证页
                    if self.is_account_blocked_url(self._safe_url()):
                        self._abort_on_account_blocked(keyword, self._safe_url())
                    if self.is_security_verify_url(self._safe_url()):
                        log.warn("【%s】遍历过程中被跳转到安全验证页：%s", keyword, self._safe_url())
                        self._progress("触发Boss安全校验，请在浏览器中手动完成验证", i + 1, count)
                        self._wait_for_slider_verify(self.page)
                        if self._is_stopped():
                            self._progress("用户取消投递", i, count)
                            return
                        # 2026-12-06 P1-3：人工过验证等待超时 → 硬停本轮
                        if self._risk_control_abort:
                            self._progress("Boss滑块验证等待超时，本轮已停止", i, count)
                            return
                        # 验证通过后当前页面已不是岗位列表，重新进入列表页再接着投剩余的岗位
                        log.info("【%s】验证已通过，重新加载岗位列表继续投递", keyword)
                        if verify_reload_count >= self.MAX_VERIFY_RELOAD:
                            log.warn(
                                "【%s】本关键词已验证重载 %d 次，停止重载、继续下一个关键词",
                                keyword,
                                verify_reload_count,
                            )
                            return
                        verify_reload_count += 1
                        try:
                            self.page.goto(url)
                            sleep(2)
                            self._open_job_list_with_retry(keyword, url, city_code)
                            cards = self.page.locator(
                                "//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]"
                            )
                            refreshed = cards.count()
                            log.info(
                                "【%s】列表已重新加载，共 %d 个岗位（原进度 %d/%d）",
                                keyword,
                                refreshed,
                                i + 1,
                                count,
                            )
                            # 岗位列表重载后下标全部变化，从头重新扫描
                            i = 0
                            count = refreshed
                            consecutive_failures = 0
                            consecutive_already_chat = 0
                            continue
                        except Exception as reload_err:
                            log.warn(
                                "【%s】验证通过后重载列表失败，继续尝试下一个岗位：%s",
                                keyword,
                                self.first_line(str(reload_err)),
                            )
                    i += 1

                log.info("【%s】岗位已投递完毕！已投递岗位数量:%d", keyword, post_count)
            except Exception as e:
                msg = "" if e is None else str(e)
                if "重建失败" in msg:
                    # 进来时 ensurePageAlive 已经试过重建且失败，不再重复尝试
                    log.error("【%s】浏览器不可用，本次任务无法继续", keyword)
                    self._progress("浏览器多次重建失败，本次任务结束", 0, 0)
                    return
                # 必须排在 isPageDead() 之前：403 时页面常常同时"看起来死了"
                if self._account_blocked:
                    log.error("【%s】账号已被站点拦截，结束整轮投递（不再换关键词重试）：%s", keyword, str(e))
                    return
                if self._is_page_dead():
                    log.warn("【%s】浏览器页面已关闭，尝试重建后继续：%s", keyword, str(e))
                    self._progress("浏览器已关闭，正在重建...", 0, 0)
                    if not self.recover_page_if_dead():
                        log.error("【%s】浏览器多次重建失败，本次任务无法继续", keyword)
                        self._progress("浏览器多次重建失败，本次任务结束", 0, 0)
                        return
                    log.info("【%s】浏览器已重建，继续下一个关键词", keyword)
                elif self._risk_control_abort:
                    self._risk_control_abort = False
                    log.warn("【%s】发生验证相关中断，已重置标记并继续下一个关键词：%s", keyword, str(e))
                    self._progress("关键词[" + _jstr(keyword) + "]中断已跳过：" + str(e), 0, 0)
                else:
                    log.error("【%s】处理失败，跳过该关键词继续下一个：%s", keyword, str(e), exc_info=True)
                    self._progress("关键词[" + _jstr(keyword) + "]失败已跳过：" + str(e), 0, 0)
            # 记录本次组合产出（用于下一轮排序）
            if not self._is_stopped() and not self._account_blocked and not self._daily_limit_reached:
                self._record_combo(combo, len(self._result_list) - delivered_before)

    @staticmethod
    def _is_detail_response(resp: Response) -> bool:
        try:
            return (
                resp.url is not None
                and "/wapi/zpgeek/job/detail.json" in resp.url
                and resp.request.method.upper() == "GET"
            )
        except Exception:
            return False

    # ==================== 详情 JSON 解析与入库 ====================

    def _process_job_detail_json_and_insert(self, body: Optional[str]) -> None:
        """解析岗位详情 JSON 并进行入库与黑名单处理（只在点击卡片时调用）。"""
        if body is None or body == "":
            return
        try:
            root = json.loads(body)
            zp_data = _opt_obj(root, "zpData")
            if zp_data is None:
                return

            job_info = _opt_obj(zp_data, "jobInfo")
            brand = _opt_obj(zp_data, "brandComInfo")
            boss_info = _opt_obj(zp_data, "bossInfo")
            if job_info is None:
                return

            encrypt_id = _opt_str(job_info, "encryptId", None)
            encrypt_user_id = _opt_str(job_info, "encryptUserId", None)
            if encrypt_user_id is None and boss_info is not None:
                # 兼容部分页面字段落在 bossInfo 内
                encrypt_user_id = _opt_str(boss_info, "encryptUserId", None)
                if encrypt_user_id is None:
                    encrypt_user_id = _opt_str(boss_info, "encryptBossId", None)
            if encrypt_id is not None and encrypt_user_id is not None:
                self._encrypt_id_to_user_id[encrypt_id] = encrypt_user_id

            entity: Dict[str, Any] = {
                "jobName": _opt_str(job_info, "jobName", None),
                "salary": _opt_str(job_info, "salaryDesc", None),
                "location": _opt_str(job_info, "locationName", None),
                "experience": _opt_str(job_info, "experienceName", None),
                "degree": _opt_str(job_info, "degreeName", None),
                "jobDescription": _opt_str(job_info, "postDescription", None),
                "recruitmentStatus": _opt_str(job_info, "jobStatusDesc", None),
                "companyAddress": _opt_str(job_info, "address", None),
                "encryptId": encrypt_id,
                "encryptUserId": encrypt_user_id,
                "companyName": _opt_str(brand, "brandName", None) if brand is not None else None,
                "industry": _opt_str(brand, "industryName", None) if brand is not None else None,
                "introduce": _opt_str(brand, "introduce", None) if brand is not None else None,
                "financingStage": _opt_str(brand, "stageName", None) if brand is not None else None,
                "companyScale": _opt_str(brand, "scaleName", None) if brand is not None else None,
                "hrName": _opt_str(boss_info, "name", None) if boss_info is not None else None,
                "hrPosition": _opt_str(boss_info, "title", None) if boss_info is not None else None,
                "hrActiveStatus": (_opt_str(boss_info, "activeTimeDesc", None) if boss_info is not None else None),
            }

            if encrypt_id is not None and encrypt_id != "":
                entity["jobUrl"] = "https://www.zhipin.com/job_detail/" + encrypt_id + ".html"

            # 黑名单处理
            filtered = False
            company_name = entity.get("companyName") if entity.get("companyName") is not None else ""
            position_name = entity.get("jobName") if entity.get("jobName") is not None else ""
            hr_position = entity.get("hrPosition") if entity.get("hrPosition") is not None else ""
            hr_name = entity.get("hrName") if entity.get("hrName") is not None else ""
            try:
                if self._black_companies is not None and any(p in company_name for p in self._black_companies):
                    filtered = True
                if not filtered and self._black_jobs is not None and any(p in position_name for p in self._black_jobs):
                    filtered = True
                # HR 黑名单：姓名和职位都比（2026-12-09）
                if (
                    not filtered
                    and self._black_recruiters is not None
                    and (
                        (hr_name != "" and any(p in hr_name for p in self._black_recruiters))
                        or (hr_position != "" and any(p in hr_position for p in self._black_recruiters))
                    )
                ):
                    filtered = True
            except Exception:
                pass

            entity["deliveryStatus"] = "已过滤" if filtered else "未投递"

            # 入库（若不存在），优先以 encrypt_id + encrypt_user_id 去重
            if encrypt_id is not None:
                try:
                    if encrypt_user_id is not None:
                        exists = self.boss_service.exists_boss_job(encrypt_id, encrypt_user_id)
                    else:
                        exists = self.boss_service.exists_boss_job_by_encrypt_id(encrypt_id)
                    if not exists:
                        self.boss_service.insert_boss_job(entity)
                        log.debug(
                            "岗位入库：%s | 公司：%s | HR：%s | 状态：%s",
                            entity.get("jobName"),
                            entity.get("companyName"),
                            entity.get("hrName"),
                            entity.get("deliveryStatus"),
                        )
                except Exception as e:
                    log.warn("岗位入库失败：%s", e)
        except Exception as e:
            log.debug("解析岗位详情 JSON 失败：%s", e)

    # ==================== 文本 / 薪资 / URL 工具 ====================

    @staticmethod
    def decode_salary(text: Optional[str]) -> str:
        """把 Boss 字体反爬的私用区数字字符还原为普通数字。"""
        if text is None:
            return ""
        font_map: Dict[str, str] = {chr(0xE8F0 + i): str(i) for i in range(10)}
        return "".join(font_map.get(c, c) for c in text)

    def safe_text(self, root: Locator, selector: str) -> str:
        """安全获取单个文本内容。"""
        node = root.locator(selector)
        try:
            if node.count() > 0 and node.inner_text() is not None:
                return node.inner_text().strip()
        except Exception:
            pass
        return ""

    def safe_all_text(self, root: Locator, selector: str) -> List[str]:
        """安全获取多个文本内容。"""
        try:
            return root.locator(selector).all_inner_texts()
        except Exception:
            return []

    @staticmethod
    def split_boss_name(raw: str) -> List[str]:
        """Boss姓名+活跃状态拆分。"""
        boss_parts = re.split(r"\s+", raw.strip())
        boss_name = boss_parts[0]
        boss_active = " ".join(boss_parts[1:]) if len(boss_parts) > 1 else ""
        return [boss_name, boss_active]

    @staticmethod
    def split_boss_title(raw: str) -> List[str]:
        """Boss公司+职位拆分。"""
        parts = raw.strip().split(" · ")
        company = parts[0]
        job = parts[1] if len(parts) > 1 else ""
        return [company, job]

    @staticmethod
    def find_matched_term(patterns, text: Optional[str]) -> Optional[str]:
        """匹配命中词条（用于日志输出过滤原因）。"""
        if patterns is None or text is None:
            return None
        try:
            for p in patterns:
                if p is not None and p != "" and p in text:
                    return p
        except Exception:
            pass
        return None

    @staticmethod
    def build_search_url(
        config: Optional[BossConfig],
        city_code: Optional[str],
        experience: Optional[str] = None,
        degree: Optional[str] = None,
        scale: Optional[str] = None,
        salary: Optional[str] = None,
    ) -> str:
        """构造岗位列表 URL：只带城市与当前组合的单值筛选参数。

        值为 null / 空 / 「不限」/「0」时不带该参数，交给本地判定。
        """
        base_url = "https://www.zhipin.com/web/geek/jobs"
        if config is None:
            return base_url
        params: List[str] = []

        def add_param(p: Optional[str]) -> None:
            if p is None or p == "":
                return
            params.append(p[1:] if p.startswith("&") else p)

        add_param(job_utils.append_param("city", city_code))
        if Boss._has_value(experience):
            add_param(job_utils.append_list_param("experience", [experience]))
        if Boss._has_value(degree):
            add_param(job_utils.append_list_param("degree", [degree]))
        if Boss._has_value(scale):
            add_param(job_utils.append_list_param("scale", [scale]))
        if Boss._has_value(salary):
            add_param(job_utils.append_list_param("salary", [salary]))
        if not params:
            return base_url
        return base_url + "?" + "&".join(params)

    @staticmethod
    def _has_value(v: Optional[str]) -> bool:
        return v is not None and v.strip() != "" and v.strip() != "不限" and v.strip() != UNLIMITED_CODE

    @staticmethod
    def _add_param(params: List[str], param: Optional[str]) -> None:
        if param is None or param == "":
            return
        params.append(param[1:] if param.startswith("&") else param)

    # ==================== 本地判定 ====================

    def _active_fresh_max_level(self) -> int:
        """统一活跃度配置 → 新鲜度等级上限；-1 表示不限。"""
        sel = LocalFilterService.split(self._lf().get("activity"))
        if not sel:
            return -1
        if "不限" in sel:
            return -1
        max_level = -1
        for s in sel:
            if "在线" in s or "刚刚" in s:
                max_level = max(max_level, activity_freshness.ONLINE)
            elif "一天" in s or "一日" in s or "今日" in s or "今天" in s:
                max_level = max(max_level, activity_freshness.TODAY)
            elif "三天" in s or "三日" in s or "3日" in s:
                max_level = max(max_level, activity_freshness.THREE_DAYS)
            elif "一周" in s or "本周" in s or "7日" in s or "周" in s:
                max_level = max(max_level, activity_freshness.WEEK)
            elif "一个月" in s or "本月" in s or "30日" in s or "月" in s:
                max_level = max(max_level, activity_freshness.STALE)
        return max_level

    def _lf(self) -> Dict[str, Any]:
        """读取统一本地判定配置；未注入时返回空对象（等价"全部不限"）。"""
        if getattr(self, "local_filter_service", None) is None:
            return {
                "degree": None,
                "experience": None,
                "companySize": None,
                "salaryMin": None,
                "salaryMax": None,
                "activity": None,
                "relevance": 1,
                "relevanceInclude": None,
            }
        if getattr(self, "_local_filter_snapshot", None) is None:
            self._local_filter_snapshot = self.local_filter_service.get()
        return self._local_filter_snapshot

    def _ai_match_ready(self) -> bool:
        if self._ai_ready_cache is None:
            try:
                self._ai_ready_cache = bool(self.match_service is not None and self.match_service.is_ready())
            except Exception:
                self._ai_ready_cache = False
        return self._ai_ready_cache

    def _evaluate_ai_match(self, job_data: Dict[str, Any]) -> Dict[str, Any]:
        started = time.time()
        try:
            return self.match_service.evaluate("boss", job_data)
        except Exception as exc:
            log.warning("Boss AI匹配评估失败，降级本地规则：%s", exc)
            return {"decision": "fallback", "fallbackReason": str(exc)}
        finally:
            rg = getattr(self, "risk_guard", None)
            if rg is not None:
                rg.add_timing("AI匹配", time.time() - started)

    def local_filter_skip_reason(
        self,
        salary_text: Optional[str],
        degree: Optional[str],
        exp: Optional[str],
        scale: Optional[str],
    ) -> Optional[str]:
        """学历 / 经验 / 企业规模 / 薪资 的本地判定。返回 None 表示通过。"""
        f = self._lf()
        if not local_filter_matcher.match_degree(LocalFilterService.split(f.get("degree")), degree):
            return "学历要求【" + _jstr(degree) + "】不在所选范围"
        if not local_filter_matcher.match_experience(LocalFilterService.split(f.get("experience")), exp):
            return "工作年限【" + _jstr(exp) + "】不在所选范围"
        if not local_filter_matcher.match_company_size(LocalFilterService.split(f.get("companySize")), scale):
            return "公司人数【" + _jstr(scale) + "】不在所选范围"
        return local_filter_matcher.salary_skip_reason(f.get("salaryMin"), f.get("salaryMax"), salary_text)

    # ==================== 列表页导航 ====================

    def _open_job_list(self, keyword: str, target_url: str, city_code: str) -> None:
        ui_search_done = self.USE_UI_SEARCH and self._search_from_home_page(keyword)
        if not ui_search_done:
            self._navigate_to_job_list(target_url)
        elif self._needs_url_filters(target_url, city_code):
            log.info("【%s】UI搜索已落地，补充筛选条件跳转：%s", keyword, target_url)
            self._navigate_to_job_list(target_url)
        self._warn_if_security_check(keyword)

    def _search_from_home_page(self, keyword: str) -> bool:
        """在 Boss 首页搜索框里做一次真实的 UI 搜索。"""
        try:
            current = self.page.url
            if current is None or not current.startswith(self.BOSS_HOME_URL) or "/web/geek/" in current:
                self._navigate_to(self.BOSS_HOME_URL)
            self._wait_for_page_settled()

            input_loc = self.page.locator(HOME_SEARCH_INPUT).first
            input_loc.wait_for(timeout=10_000)
            input_loc.click()
            input_loc.fill("")
            # 逐字输入，模拟真人打字节奏
            input_loc.press_sequentially(keyword, delay=140)
            sleep(1)

            search_btn = self.page.locator(HOME_SEARCH_BUTTON).first
            if search_btn.count() > 0:
                search_btn.click()
            else:
                input_loc.press("Enter")
            self.page.wait_for_url("**/web/geek/jobs**", timeout=15_000)
            log.info("【%s】已通过首页搜索框进入岗位列表：%s", keyword, self.page.url)
            return True
        except Exception as e:
            log.warn("【%s】首页UI搜索失败，退回直接跳转：%s", keyword, e)
            return False

    def _needs_url_filters(self, target_url: str, city_code: Optional[str]) -> bool:
        """UI 搜索落地后，判断还需不需要用 URL 把筛选条件补上。"""
        landed = self.page.url
        if landed is None:
            return True
        if city_code is not None and city_code != "" and ("city=" + city_code) not in landed:
            return True
        query_start = target_url.find("?")
        if query_start < 0:
            return False
        for param in target_url[query_start + 1 :].split("&"):
            eq = param.find("=")
            name = param if eq < 0 else param[:eq]
            value = "" if eq < 0 else param[eq + 1 :]
            if value == "" or name == "city" or name == "query":
                continue
            return True
        return False

    def _navigate_to_job_list(self, url: str) -> None:
        self._navigate_to(url)

    def _navigate_to(self, url: str) -> None:
        """导航并重试一次。"""
        # Boss 的 SPA 在网络不佳或被限流时，15 秒常常不够，这里给 45 秒
        try:
            self.page.goto(url, wait_until="domcontentloaded", timeout=45_000)
        except Exception as first:
            # 导航期间页面自己又跳了一次时，先看落地 URL
            if self._landed_on(url):
                log.debug("导航报了失效对象异常但页面已到位，忽略：%s", first)
                self._settle_after_navigation()
                return
            log.warn("导航失败，1秒后重试一次：%s | %s", url, first)
            sleep(1)
            try:
                self.page.goto(url, wait_until="domcontentloaded", timeout=45_000)
            except Exception as second:
                if not self._landed_on(url):
                    raise
                log.debug("重试同样报失效对象异常但页面已到位，忽略：%s", second)
        self._settle_after_navigation()

    def _landed_on(self, target_url: str) -> bool:
        """判断页面是否已经落在目标地址上（只比较路径）。"""
        try:
            current = self.page.url
            if current is None:
                return False
            target_path = target_url.split("?")[0]
            return current.startswith(target_path)
        except Exception:
            return False

    def _settle_after_navigation(self) -> None:
        self._wait_for_page_settled()

    def _wait_for_page_settled(self) -> None:
        """等页面进入 domcontentloaded，最多等 LOAD_STATE_TIMEOUT 毫秒。"""
        try:
            self.page.wait_for_load_state("domcontentloaded", timeout=self.LOAD_STATE_TIMEOUT)
        except Exception:
            pass
        sleep(2)

    @staticmethod
    def is_stale_object_error(e: BaseException) -> bool:
        """判断是不是 Playwright 的"对象已失效"异常。"""
        message = str(e) if e is not None else None
        if message is None:
            return False
        return ("Object doesn't exist" in message) or ("Execution context was destroyed" in message)

    def _open_job_list_with_retry(self, keyword: str, target_url: str, city_code: str) -> None:
        """进入岗位列表并等列表渲染出来，整段带重试。"""
        last: Optional[Exception] = None
        for attempt in range(1, 3):
            self._heartbeat()
            try:
                self._open_job_list(keyword, target_url, city_code)
                self._wait_for_job_list()
                return
            except Exception as e:
                last = e
                # 账号级封禁：不重试、不换关键词，直接往上抛
                if self._account_blocked:
                    raise
                if self._risk_control_abort:
                    raise
                # 重试前再看一眼落地页：403 经常是"导航成功了、列表页换成了拦截页"
                if self.is_account_blocked_url(self._safe_url()):
                    self._abort_on_account_blocked(keyword, self._safe_url())
                log.warn(
                    "【%s】进入岗位列表失败（第%d/2次）：%s",
                    keyword,
                    attempt,
                    self.first_line(str(e)) if str(e) is not None else str(e),
                )
                if attempt < 2:
                    sleep(3)
        if last is not None:
            raise last

    def _count_job_cards(self) -> int:
        """统计当前列表里的岗位卡片数量，对失效对象异常做重试。"""
        for attempt in range(1, 4):
            try:
                return self.page.locator(JOB_LIST_SELECTOR).count()
            except Exception as e:
                if not self.is_stale_object_error(e) or attempt == 3:
                    if self.is_stale_object_error(e):
                        log.warn("统计岗位数量始终失败，按 0 处理：%s", e)
                        return 0
                    raise
                sleep(1)
        return 0

    def _wait_for_job_list(self) -> None:
        """等待岗位列表容器出现，带重试。"""
        containers = ", ".join([
            "ul.rec-job-list",
            "ul.job-list-box",
            ".job-list-box",
            ".search-job-result",
            "li.job-card-box",
            "li.job-card-wrapper",
        ])
        for attempt in range(1, 4):
            self._heartbeat()
            # 列表等不到，最常见的原因就是被弹到了安全验证页 —— 先识别再等
            if self.is_account_blocked_url(self._safe_url()):
                self._abort_on_account_blocked("(等待列表)", self._safe_url())
            if self.is_security_verify_url(self._safe_url()):
                log.warn("等待列表期间检测到安全验证页，转去等待验证：%s", self._safe_url())
                self._wait_for_slider_verify(self.page)
                if self._is_stopped():
                    raise RuntimeError("用户取消投递")
            try:
                self.page.wait_for_selector(containers, state="visible", timeout=15_000)
                log.info("岗位列表容器已出现（第%d次尝试）", attempt)
                return
            except Exception:
                log.warn("等待岗位列表失败（第%d/3次），当前页面: %s", attempt, self._safe_url())
                self._settle_after_navigation()
        self._dump_list_page_structure()
        raise RuntimeError("岗位列表始终未出现，当前页面: " + self._safe_url())

    def _safe_url(self) -> str:
        try:
            url = self.page.url
            return url if url is not None else ""
        except Exception:
            return "(取不到URL)"

    def _dump_list_page_structure(self) -> None:
        """列表容器一个都没命中时，把页面上的候选列表结构打出来。"""
        try:
            info = self.page.evaluate(
                r"""
                () => {
                  const uls = Array.from(document.querySelectorAll('ul,div'))
                    .filter(el => el.className && typeof el.className === 'string'
                               && /job|list|rec/i.test(el.className))
                    .slice(0, 15)
                    .map(el => el.tagName.toLowerCase() + '.' + el.className.trim().replace(/\s+/g, '.')
                             + ' (children=' + el.childElementCount + ')');
                  return { title: document.title, url: location.href, candidates: uls };
                }
                """
            )
            log.warn("列表页结构快照: %s", info)
        except Exception as e:
            log.warn("抓取列表页结构失败: %s", e)

    def _warn_if_security_check(self, keyword: str) -> None:
        """落地后检查是否被弹到风控/验证页。"""
        url = self.page.url
        if url is None:
            return
        # 403 账号封禁必须先判
        if self.is_account_blocked_url(url):
            self._abort_on_account_blocked(keyword, url)
            return
        if self.is_security_verify_url(url):
            log.warn("【%s】进入岗位列表时被跳转到验证页：%s", keyword, url)
            self._progress("触发Boss安全校验，请手动完成验证", 0, 0)
            self._wait_for_slider_verify(self.page)

    def _abort_on_account_blocked(self, keyword: str, url: Optional[str]) -> None:
        """命中账号级封禁：置位并抛异常，让整轮立刻结束。"""
        self._account_blocked = True
        self._account_blocked_url = "" if url is None else url
        # 顺手把站点给的解封时刻读出来，供上层按真实时间记冷却
        self._account_blocked_until = self._parse_restore_time_from_block_page()
        short = "?" if url is None else re.sub(r"\?.*", "", url)
        log.error("【%s】命中Boss账号级封禁（403），立即停止整轮，不再换关键词重试：%s", keyword, short)
        if self._account_blocked_until > 0:
            log.warn(
                "站点页面给出的解封时间：%s（冷却将按此设置，而非固定 8 小时）",
                datetime.fromtimestamp(self._account_blocked_until / 1000.0).isoformat(),
            )
        self._progress("Boss账号已被限制访问（403），本次任务立即停止，请勿重启重试", 0, 0)
        raise AccountBlockedException("boss", url)

    def _parse_restore_time_from_block_page(self) -> int:
        """从 403 拦截页读取站点给出的解封时刻（epoch 毫秒）；解析不到返回 0。"""
        try:
            if self.page is None:
                return 0
            return account_block_guard.parse_restore_time(self.page)
        except Exception as e:
            log.debug("解析 403 页面解封时间失败（回落默认冷却）：%s", e)
            return 0

    @staticmethod
    def is_page_broken_error(error: BaseException) -> bool:
        """判断异常是否属于"页面/浏览器级故障"。"""
        cur: Optional[BaseException] = error
        while cur is not None:
            name = type(cur).__name__
            msg = str(cur) if str(cur) is not None else ""
            if (
                "TargetClosed" in name
                or "Target page, context or browser has been closed" in msg
                or "has been closed" in msg
                or "Browser has been closed" in msg
                or "Connection closed" in msg
            ):
                return True
            cur = getattr(cur, "__cause__", None)
        return False

    @staticmethod
    def first_line(msg: Optional[str]) -> str:
        """只取异常首行。"""
        if msg is None:
            return ""
        nl = msg.find("\n")
        return msg if nl < 0 else msg[:nl].strip()

    def _should_skip_as_already_chat(self, job: Optional[Job]) -> bool:
        """这个岗位是否可以凭库内记录直接判定为"已沟通过"。"""
        if self.config is not None and bool(self.config.allow_repeat_chat):
            return False
        if not self._chatted_encrypt_ids or job is None:
            return False
        job_id = job.encryptId
        return job_id is not None and job_id.strip() != "" and job_id in self._chatted_encrypt_ids

    def _is_judged_skip(self, encrypt_id: Optional[str]) -> bool:
        """该岗位是否此前已被 AI 判定跳过/待定（跨轮从 job_evaluation 加载，本轮动态补录）。"""
        ids = getattr(self, "_judged_skip_ids", None)
        if not ids or not encrypt_id:
            return False
        return encrypt_id.strip() in ids

    def _is_cross_seen(
        self, city: Optional[str], job_title: Optional[str], company_name: Optional[str]
    ) -> bool:
        """跨平台去重：该岗位是否在其他平台已投递或最近已见（归一化的「城市\u0001标题\u0001公司」）。"""
        keys = getattr(self, "_cross_seen_keys", None)
        if not keys:
            return False
        try:
            from app.services.seen_job_service import cross_key

            k = cross_key(city, job_title, company_name)
            return bool(k) and k in keys
        except Exception:
            return False

    def _remember_judged_skip(
        self, encrypt_id: Optional[str], job_title: str = "", company_name: str = "",
        city: str = "",
    ) -> None:
        """把刚被 AI 判定跳过/待定的岗位记入本轮集合（后续关键词不再重复评估）。

        同时带上标题/公司写入 recently-seen，供其他平台跨平台去重。
        """
        if getattr(self, "_judged_skip_ids", None) is None:
            self._judged_skip_ids = set()
        if encrypt_id and encrypt_id.strip():
            self._judged_skip_ids.add(encrypt_id.strip())
            self._mark_seen(encrypt_id, job_title or "", company_name or "", "已判定", city or "")

    def _state_store(self):
        """懒加载平台状态存储（测试裸对象/未初始化场景返回 None）。"""
        svc = getattr(self, "_platform_state_store", None)
        if svc is None:
            try:
                from app import deps

                svc = deps.get_platform_state_store()
            except Exception:
                svc = None
            self._platform_state_store = svc
        return svc

    def _seen_svc(self):
        """懒加载已见岗位服务（测试裸对象/未初始化场景返回 None）。"""
        svc = getattr(self, "_seen_job_service", None)
        if svc is None:
            try:
                from app import deps

                svc = deps.get_seen_job_service()
            except Exception:
                svc = None
            self._seen_job_service = svc
        return svc

    def _combo_stats_svc(self):
        """懒加载组合产出统计服务。"""
        svc = getattr(self, "_combo_stats_service", None)
        if svc is None:
            try:
                from app import deps

                svc = deps.get_combo_stats_service()
            except Exception:
                svc = None
            self._combo_stats_service = svc
        return svc

    def _order_combos(self, combos):
        """按历史产出排序组合；没有统计或服务不可用时保持原顺序。"""
        svc = self._combo_stats_svc()
        if svc is None:
            return list(combos)
        try:
            return svc.order_combos("boss", combos)
        except Exception:
            return list(combos)

    def _record_combo(self, combo, delivered: int) -> None:
        svc = self._combo_stats_svc()
        if svc is None or combo is None:
            return
        try:
            svc.record("boss", combo.keyword, combo.city, delivered)
        except Exception:
            pass

    def _record_pending_skip(
        self, job_name: Optional[str], company_name: Optional[str], salary: Optional[str],
        location: Optional[str], experience: Optional[str], degree: Optional[str],
        jd_text: Optional[str], encrypt_id: Optional[str], reason: str,
    ) -> None:
        """本地判定/AI 降级过滤掉的岗位写入待投递区，供人工确认。"""
        svc = getattr(self, "match_service", None)
        if svc is None or not hasattr(svc, "record_pending"):
            return
        try:
            job_key = encrypt_id or f"{company_name or ''}|{job_name or ''}"
            job_url = ("https://www.zhipin.com/job_detail/" + str(encrypt_id) + ".html") if encrypt_id else ""
            svc.record_pending("boss", {
                "jobKey": job_key,
                "jobTitle": job_name or "",
                "companyName": company_name or "",
                "salary": salary or "",
                "location": location or "",
                "experience": experience or "",
                "degree": degree or "",
                "jobUrl": job_url,
                "jdText": jd_text or "",
            }, reason)
        except Exception as exc:
            log.debug("记录待投递岗位失败（忽略）：%s", exc)

    def _mark_seen(
        self, encrypt_id: Optional[str], job_title: str = "", company_name: str = "",
        reason: str = "", city: str = ""
    ) -> None:
        """记录岗位最近见过（写库 + 加入本轮内存集合），用于后续轮次的增量跳过。"""
        if not encrypt_id or not encrypt_id.strip():
            return
        key = encrypt_id.strip()
        svc = self._seen_svc()
        if svc is not None:
            try:
                svc.mark_seen("boss", key, job_title or "", company_name or "", reason, city or "")
            except Exception:
                pass
        if getattr(self, "_judged_skip_ids", None) is not None:
            self._judged_skip_ids.add(key)

    def _remember_chatted(self, job: Optional[Job]) -> None:
        """把刚沟通成功的岗位记进集合，供同一轮后续关键词跳过。"""
        if job is not None and self._chatted_encrypt_ids is not None:
            job_id = job.encryptId
            if job_id is not None and job_id.strip() != "":
                self._chatted_encrypt_ids.add(job_id)
                self._mark_seen(
                    job_id, job.jobName or "", job.companyName or "", "已投递", job.jobArea or ""
                )

    # ==================== 单岗位投递 ====================

    def resume_submission(self, keyword: str, job: Job) -> bool:
        """在详情页完成：打开详情 → 识别沟通按钮 → 点击/进聊天页 → 发送招呼语 → 记账。"""
        # 每次进入先复位，只有真的命中"已沟通"分支才会置 true
        self._last_skip_was_already_chat = False
        if self._is_stopped():
            log.info("停止指令已触发，跳过投递 | 公司：%s | 岗位：%s", job.companyName, job.jobName)
            return False
        # 调试模式：仅遍历不投递
        if self.config is not None and bool(self.config.debugger):
            log.info("调试模式：仅遍历岗位，不投递 | 公司：%s | 岗位：%s", job.companyName, job.jobName)
            return False

        # 1. 查找"查看更多信息"按钮（必须存在且新开页）
        more_info_btn = self.page.locator("a.more-job-btn")
        if more_info_btn.count() == 0:
            log.warn('未找到"查看更多信息"按钮，跳过...')
            return False
        # 强制用js新开tab
        href = more_info_btn.first.get_attribute("href")
        if href is None or not href.startswith("/job_detail/"):
            log.warn("未获取到岗位详情链接，跳过...")
            return False
        detail_url = "https://www.zhipin.com" + href
        job_context = (
            "公司："
            + _jstr(job.companyName)
            + " | 岗位："
            + _jstr(job.jobName)
            + " | encryptId："
            + _jstr(job.encryptId)
        )
        # 2. 在新窗口打开详情页
        detail_page = self.page.context.new_page()
        with BossChatNavigator(detail_page, job_context) as navigator:
            detail_page.goto(detail_url)
            # 详情页停留 3-8 秒随机（debugger 模式 1 秒）
            self._dwell_on_detail_page()
            detail_opened_at = _now_ms()

            # 详情页打开后先看有没有配额提示
            if self._check_daily_limit(detail_page):
                try:
                    detail_page.close()
                except Exception:
                    pass
                return False
            # 每 10 个岗位用站点数字与库内计数对一次账
            self._probe_quota_baseline(detail_page)

            # 3. 根据开关选择是否允许对已沟通过的Boss再次发送消息
            chat_btn = detail_page.locator("a.btn-startchat, a.op-btn-chat")
            found_chat_btn = False
            repeat_chat = False
            repeat_message: Optional[str] = None
            previous_button_text: Optional[str] = None
            stable_button_text: Optional[str] = None
            for i in range(8):
                if self._is_stopped():
                    log.info(
                        "停止指令已触发，结束查找聊天按钮 | 公司：%s | 岗位：%s",
                        job.companyName,
                        job.jobName,
                    )
                    try:
                        detail_page.close()
                    except Exception:
                        pass
                    return False
                button_text = None
                if chat_btn.count() > 0:
                    button_text = chat_btn.first.text_content()
                    log.debug(
                        "[采样] 按钮轮询 #%d | 距打开详情页 %dms | %s",
                        i + 1,
                        int(_now_ms() - detail_opened_at),
                        self._sample_button_state(chat_btn.first),
                    )
                # 文案要"连续两次读到同一个值"才算稳定
                normalized = None if button_text is None else re.sub(r"\s+", "", button_text)
                stable = normalized is not None and normalized == previous_button_text
                previous_button_text = normalized
                if stable:
                    stable_button_text = normalized
                    break
                sleep(1)
            # 兜底：8 次轮询都没读到连续两次相同，用最后读到的值判定，但只用来"跳过"
            if stable_button_text is None:
                if previous_button_text is not None and (
                    "继续沟通" in previous_button_text
                    or "已沟通过" in previous_button_text
                    or "已沟通" in previous_button_text
                    or "已投递" in previous_button_text
                ):
                    stable_button_text = previous_button_text
            if stable_button_text is not None:
                allow_repeat_chat = bool(self.config.allow_repeat_chat) if self.config is not None else False
                if "继续沟通" in stable_button_text and not allow_repeat_chat:
                    log.info("已关闭重复沟通，跳过已沟通Boss | 公司：%s | 岗位：%s", job.companyName, job.jobName)
                    self._last_skip_was_already_chat = True
                    try:
                        detail_page.close()
                    except Exception:
                        pass
                    return False
                if "已沟通过" in stable_button_text or "已沟通" in stable_button_text or "已投递" in stable_button_text:
                    log.info(
                        "详情页按钮显示【%s】，该 BOSS 此前已沟通过，跳过 | 公司：%s | 岗位：%s",
                        stable_button_text,
                        job.companyName,
                        job.jobName,
                    )
                    self._last_skip_was_already_chat = True
                    try:
                        detail_page.close()
                    except Exception:
                        pass
                    return False
                if "立即沟通" in stable_button_text or ("继续沟通" in stable_button_text and allow_repeat_chat):
                    found_chat_btn = True
                    repeat_chat = "继续沟通" in stable_button_text
            if not found_chat_btn:
                # 沟通按钮消失常常就是"今日已达上限"的表现
                if self._check_daily_limit(detail_page):
                    log.warn("未找到沟通按钮，且详情页提示今日已达上限，结束本轮投递 | 岗位：%s", job.jobName)
                    try:
                        detail_page.close()
                    except Exception:
                        pass
                    return False
                log.warn("未找到可用的沟通按钮，跳过岗位: %s", job.jobName)
                try:
                    detail_page.close()
                except Exception:
                    pass
                return False
            if repeat_chat:
                repeat_message = self.config.random_repeat_chat_message() if self.config is not None else None
                if repeat_message is None:
                    log.info("重复沟通文案未配置，该岗位只建立沟通、不发送消息：%s", job.jobName)
            allow_repeat = bool(self.config.allow_repeat_chat) if self.config is not None else False
            log.info(
                "[沟通] 即将点击 | %s | 距打开详情页 %dms | repeatChat=%s | allowRepeat=%s | url=%s",
                job_context,
                int(_now_ms() - detail_opened_at),
                repeat_chat,
                allow_repeat,
                detail_url,
            )
            open_result = navigator.open(
                chat_btn.first,
                repeat_chat,
                allow_repeat,
                self.should_stop_callback,
                20_000,
            )
            chat = open_result.chat
            if chat is None:
                # 明确"此前已沟通过"：不是故障，是本该跳过的岗位
                if open_result.already_chat():
                    self._last_skip_was_already_chat = True
                    log.info("该 BOSS 此前已沟通过，跳过本岗位 | %s | 证据：%s", job_context, open_result.evidence)
                    try:
                        detail_page.close()
                    except Exception:
                        pass
                    return False
                # 点击即记账：投递不可逆
                if open_result.sent():
                    # 唯一需要反悔的情况：没进聊天页、且页面提示今日已达上限
                    if open_result.unconfirmed() and (
                        self._check_daily_limit(detail_page) or self._has_daily_limit_signal(detail_page)
                    ):
                        log.warn("未进入聊天页且提示今日已达上限，判定本次未发出、不记账 | %s", job_context)
                        try:
                            detail_page.close()
                        except Exception:
                            pass
                        return False
                    recorded = self._record_delivery(job, detail_url, repeat_chat, "点击已生效")
                    log.warn(
                        "已点击沟通入口但未进入聊天页，按投递成功记账（不再丢弃） | %s | 结果=%s | 记账=%s | 证据：%s",
                        job_context,
                        open_result.outcome.name if open_result.outcome is not None else "null",
                        recorded,
                        open_result.evidence,
                    )
                    try:
                        detail_page.close()
                    except Exception:
                        pass
                    return recorded
                # 未执行点击（停止指令等）
                log.info(
                    "未执行点击，跳过本岗位 | %s | 结果=%s | 证据：%s",
                    job_context,
                    open_result.outcome.name if open_result.outcome is not None else "null",
                    open_result.evidence,
                )
                self._check_daily_limit(detail_page)
                try:
                    detail_page.close()
                except Exception:
                    pass
                return False

            detail_page = chat.page
            repeat_chat = chat.repeat
            # 重复沟通状态由岗位按钮决定，通知框本身不代表旧会话
            if repeat_chat and repeat_message is None:
                repeat_message = self.config.random_repeat_chat_message() if self.config is not None else None
            input_locator = chat.input

            # 进入聊天页后再确认一次：部分账号是在"建立第 N 个会话"时被卡住的
            if self._check_daily_limit(detail_page) or self._has_daily_limit_signal(detail_page):
                log.warn("聊天页出现今日上限提示，结束本轮投递 | 岗位：%s", job.jobName)
                self._daily_limit_reached = True
                try:
                    detail_page.close()
                except Exception:
                    pass
                return False

            # 5. 招呼语：say_hi 为空 = 不发任何文字，只靠点「立即沟通」建立沟通
            message = repeat_message if repeat_chat else (self.config.say_hi if self.config is not None else None)
            want_send = self.is_valid_string(message)

            # 必须先判页面还活着
            if detail_page.is_closed():
                log.warn("聊天页在发送前已被关闭，跳过本岗位 | 公司：%s | 岗位：%s", job.companyName, job.jobName)
                return False

            send_success = False
            if not want_send:
                # 不发消息模式：点「立即沟通」已经把会话建立起来了
                log.info("未配置打招呼语，仅建立沟通、不发送消息 | 公司：%s | 岗位：%s", job.companyName, job.jobName)
                send_success = True
            else:
                # 6. 输入打招呼语
                input_loc = input_locator.first
                try:
                    input_loc.click(timeout=self.INPUT_CLICK_TIMEOUT_MS)
                except Exception as click_err:
                    log.warn(
                        "输入框常规点击失败，改用 force 点击 | 岗位：%s | 原因：%s",
                        job.jobName,
                        self.first_line(str(click_err)),
                    )
                    input_loc.click(timeout=self.INPUT_CLICK_TIMEOUT_MS, force=True)
                tag_obj = input_loc.evaluate("el => el.tagName.toLowerCase()")
                if isinstance(tag_obj, str) and tag_obj == "textarea":
                    input_loc.fill(message)
                else:
                    # 对 contenteditable 节点写入文本并派发 input 事件
                    input_loc.evaluate(
                        "(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }",
                        message,
                    )

                # 7. 点击发送按钮（div.send-message 或 button.btn-send）
                send_text = detail_page.locator("div.send-message, button[type='send'].btn-send, button.btn-send")
                if send_text.count() > 0:
                    try:
                        send_text.first.click(timeout=self.SEND_CLICK_TIMEOUT_MS)
                        sleep(1)
                        send_success = True
                    except Exception as send_err:
                        log.warn(
                            "发送按钮点击失败，跳过本岗位 | 岗位：%s | 原因：%s",
                            job.jobName,
                            self.first_line(str(send_err)),
                        )
                else:
                    log.warn("未找到发送按钮，自动跳过！岗位：%s", job.jobName)

            # 8. 简历发送功能已移除：这里只打招呼，不再发图片简历 / 附件简历
            if want_send:
                log.info(
                    "投递完成 | 公司：%s | 岗位：%s | 薪资：%s | 招呼语：%s",
                    job.companyName,
                    job.jobName,
                    job.salary,
                    message,
                )
            else:
                log.info(
                    "投递完成（未发消息） | 公司：%s | 岗位：%s | 薪资：%s",
                    job.companyName,
                    job.jobName,
                    job.salary,
                )

            # 9. 关闭新打开的详情页
            try:
                detail_page.close()
            except Exception:
                pass
            sleep(1)

            # 10. 更新数据库投递状态 & 成功投递加入结果
            if send_success:
                self._record_delivery(job, detail_url, repeat_chat, "已进入聊天页")
                self._result_list.append(job)
            else:
                # 若发生发送失败，也进行状态更新（不覆盖已投递/重复沟通）
                encrypt_id = self.extract_encrypt_id(detail_url)
                if encrypt_id is None or encrypt_id.strip() == "":
                    encrypt_id = job.encryptId
                encrypt_user_id = self._encrypt_id_to_user_id.get(encrypt_id) if encrypt_id is not None else None
                if encrypt_id is not None:
                    try:
                        affected = self.boss_service.update_delivery_status(encrypt_id, encrypt_user_id, "投递失败")
                        log.warn(
                            "投递失败 | 公司：%s | 岗位：%s | encryptId：%s | encryptUserId：%s | 影响行数：%s",
                            job.companyName,
                            job.jobName,
                            encrypt_id,
                            encrypt_user_id,
                            affected,
                        )
                    except Exception as e:
                        log.warn("更新投递状态为投递失败异常：%s", e)
            # 真的发送失败才计入"连续失败"
            if not send_success:
                self.risk_guard.on_failure(self._is_stopped)
            return send_success

    # ==================== 响应监听与原始 JSON ====================

    def attach_job_detail_response_listener(self) -> None:
        """注册页面响应监听：拦截 /wapi/zpgeek/job/detail.json 请求并解析写库。"""
        if self.page is None:
            return

        def _handler(resp: Response) -> None:
            try:
                url = resp.url
                if url is None:
                    return
                # 仅处理 Boss 岗位详情接口（GET）
                if "/wapi/zpgeek/job/detail.json" in url and resp.request.method.upper() == "GET":
                    self._handle_job_detail_response(resp)
            except Exception as e:
                log.debug("监听岗位详情响应处理异常：%s", e)

        self._detail_response_handler = _handler
        self.page.on("response", _handler)

    def _append_raw_json(self, body: str) -> None:
        """追加保存原始 JSON 到 target/job.txt。"""
        try:
            directory = Path("target")
            if not directory.exists():
                directory.mkdir(parents=True, exist_ok=True)
            file_path = directory / "job.txt"
            encrypt_id = self._extract_raw_json_encrypt_id(body)
            today = date.today().isoformat()
            if encrypt_id is not None and encrypt_id.strip() != "":
                key = today + "|" + encrypt_id
                with self._raw_json_lock:
                    if key in self._raw_json_written_keys:
                        return  # 今天已经写过这个岗位的详情，跳过
                    self._raw_json_written_keys.add(key)
            with open(file_path, "a", encoding="utf-8", newline="") as fw:
                fw.write(
                    "# "
                    + datetime.now().isoformat(sep=" ")
                    + " | encryptId="
                    + (encrypt_id if encrypt_id is not None else "?")
                )
                fw.write(os.linesep)
                fw.write(body)
                fw.write(os.linesep)
                fw.write("\n")
        except Exception as e:
            log.debug("写入 target/job.txt 失败：%s", e)

    def _extract_raw_json_encrypt_id(self, body: Optional[str]) -> Optional[str]:
        """从详情接口响应里取第一个 encryptId。"""
        if body is None or body == "":
            return None
        m = self.RAW_ENCRYPT_ID_PATTERN.search(body)
        return m.group(1) if m else None

    def _record_delivery(self, job: Job, detail_url: str, repeat_chat: bool, source: str) -> bool:
        """把"消息已发出"这一事实落库（正常进入聊天页与点击已生效两条路径共用）。"""
        encrypt_id = self.extract_encrypt_id(detail_url)
        # 详情页 URL 提取失败时退到列表阶段拿到的 encryptId
        if encrypt_id is None or encrypt_id.strip() == "":
            encrypt_id = job.encryptId
        if encrypt_id is None or encrypt_id.strip() == "":
            log.warn(
                "投递已发出但拿不到岗位 ID，无法落库 | 公司：%s | 岗位：%s | detailUrl：%s | 来源：%s",
                job.companyName,
                job.jobName,
                detail_url,
                source,
            )
            return False
        encrypt_user_id = self._encrypt_id_to_user_id.get(encrypt_id)
        # 重复沟通必须和首次沟通分成两种状态
        target_status = self.DELIVERY_STATUS_REPEAT if repeat_chat else self.DELIVERY_STATUS_DELIVERED
        try:
            affected = self.boss_service.update_delivery_status(encrypt_id, encrypt_user_id, target_status)
            log.info(
                "%s | 来源：%s | 公司：%s | 岗位：%s | encryptId：%s | encryptUserId：%s",
                "重复沟通成功（不占日额度）" if repeat_chat else "投递成功",
                source,
                job.companyName,
                job.jobName,
                encrypt_id,
                encrypt_user_id,
            )
            if affected == 0:
                log.warn(
                    "投递成功但库内无对应岗位记录（UPDATE 影响 0 行），改走兜底补录 | 公司：%s | 岗位：%s | encryptId：%s",
                    job.companyName,
                    job.jobName,
                    encrypt_id,
                )
                self.boss_service.insert_delivered_job_if_absent(
                    encrypt_id,
                    encrypt_user_id,
                    target_status,
                    job.companyName,
                    job.jobName,
                    job.salary,
                )
            return True
        except Exception as e:
            log.warn("更新投递状态为%s失败：%s", target_status, e)
            return False

    def _dwell_on_detail_page(self) -> None:
        """详情页停留：3-8 秒随机（debugger 模式 1 秒，方便调试）。"""
        debugger = bool(self.config.debugger) if self.config is not None else False
        seconds = 1 if debugger else random.randint(3, 8)
        sleep(seconds)

    @staticmethod
    def extract_encrypt_id(detail_url: Optional[str]) -> Optional[str]:
        """从详情页 URL 中提取 encrypt_id。"""
        try:
            if detail_url is None:
                return None
            key = "/job_detail/"
            idx = detail_url.find(key)
            if idx < 0:
                return None
            start = idx + len(key)
            end = detail_url.find(".html", start)
            if end < 0:
                end = len(detail_url)
            return detail_url[start:end]
        except Exception:
            return None

    def _sample_button_state(self, button: Locator) -> str:
        """只读一次按钮的文案 / class / href，不参与任何判定。"""
        try:
            state = button.evaluate(
                r"""
                (el) => {
                  const text = ((el.innerText || el.textContent || '').replace(/\s+/g, ' ')).trim();
                  const href = el.getAttribute('href') || '';
                  return '文案「' + text + '」 class=' + String(el.className || '')
                         + (href ? ' href=' + href : '');
                }
                """
            )
            return str(state)
        except Exception as e:
            return "读取按钮失败(" + str(e) + ")"

    @staticmethod
    def is_valid_string(str_: Optional[str]) -> bool:
        """是否是一个"真的有内容"的字符串（按 trim 后判空）。"""
        return str_ is not None and str_.strip() != ""

    def _handle_job_detail_response(self, resp: Response) -> None:
        """读取详情接口 body：保存原始 JSON + 记录 encryptId→encryptUserId 映射。"""
        try:
            try:
                body = resp.text()
            except Exception:
                return
            if body is None or body == "":
                return

            # 保存原始 JSON 到 target/job.txt
            self._append_raw_json(body)

            # 仅记录映射与原始 JSON；入库逻辑已移动到点击卡片时
            root = json.loads(body)
            zp_data = _opt_obj(root, "zpData")
            if zp_data is None:
                return
            job_info = _opt_obj(zp_data, "jobInfo")
            if job_info is None:
                return
            encrypt_id = _opt_str(job_info, "encryptId", None)
            encrypt_user_id = _opt_str(job_info, "encryptUserId", None)
            if encrypt_id is not None and encrypt_user_id is not None:
                self._encrypt_id_to_user_id[encrypt_id] = encrypt_user_id
        except Exception as e:
            log.debug("处理 Boss 岗位详情响应失败: %s", e)

    # ==================== 薪资判定（保留原逻辑） ====================

    def is_salary_not_expected(self, salary: Optional[str]) -> bool:
        """检查岗位薪资是否符合预期。返回 True 表示不符合预期。"""
        try:
            # 1. 如果没有期望薪资范围，直接返回 false
            expected_salary = self.config.expected_salary if self.config is not None else None
            if not self._has_expected_salary(expected_salary):
                return False

            # 2. 清理薪资文本（比如去掉 "·15薪"）
            salary = self._remove_year_bonus_text(salary)

            # 3. 如果薪资格式不符合预期（如缺少 "K" / "k"），直接返回 true
            if not self._is_salary_in_expected_format(salary):
                return True

            # 4. 进一步清理薪资文本，比如去除 "K"、"k"、"·" 等
            salary = self._clean_salary_text(salary)

            # 5. 判断是 "月薪" 还是 "日薪"
            job_type = self._detect_job_type(salary)
            salary = self._remove_day_unit_if_needed(salary)  # 如果是按天，则去除 "元/天"

            # 6. 解析薪资范围并检查是否超出预期
            job_salary_range = self._parse_salary_range(salary)
            return self._is_salary_out_of_range(
                job_salary_range,
                self._get_minimum_salary(expected_salary),
                self._get_maximum_salary(expected_salary),
                job_type,
            )
        except Exception as e:
            log.error("岗位薪资获取异常！薪资文本【%s】,异常信息【%s】", salary, e)
            return True

    @staticmethod
    def _has_expected_salary(expected_salary: Optional[List[int]]) -> bool:
        return expected_salary is not None and len(expected_salary) > 0

    @staticmethod
    def _remove_year_bonus_text(salary: str) -> str:
        """去掉年终奖信息，如 "·15薪"、"·13薪"。"""
        if "薪" in salary:
            return re.sub(r"·\d+薪", "", salary)
        return salary

    @staticmethod
    def _detect_job_type(salary: str) -> str:
        """判断是否是按天计薪，如发现 "元/天" 则认为是日薪。"""
        if "元/天" in salary:
            return "day"
        return "mouth"

    @staticmethod
    def _remove_day_unit_if_needed(salary: str) -> str:
        """如果是日薪，则去除 "元/天"。"""
        if "元/天" in salary:
            return re.sub(r"元/天", "", salary)
        return salary

    @staticmethod
    def _get_minimum_salary(expected_salary: Optional[List[int]]) -> Optional[int]:
        return expected_salary[0] if expected_salary is not None and len(expected_salary) > 0 else None

    @staticmethod
    def _get_maximum_salary(expected_salary: Optional[List[int]]) -> Optional[int]:
        return expected_salary[1] if expected_salary is not None and len(expected_salary) > 1 else None

    @staticmethod
    def _is_salary_in_expected_format(salary_text: str) -> bool:
        return "K" in salary_text or "k" in salary_text or "元/天" in salary_text

    @staticmethod
    def _clean_salary_text(salary_text: str) -> str:
        salary_text = salary_text.replace("K", "").replace("k", "")
        dot_index = salary_text.find("·")
        if dot_index != -1:
            salary_text = salary_text[:dot_index]
        return salary_text

    @staticmethod
    def _is_salary_out_of_range(
        job_salary: Optional[List[int]],
        mini_salary: Optional[int],
        max_salary: Optional[int],
        job_type: str,
    ) -> bool:
        if job_salary is None:
            return True
        if mini_salary is None:
            return False
        if job_type == "day":
            # 期望薪资转为平均每日的工资
            max_salary = int(
                (Decimal(str(max_salary)) * Decimal(1000) / Decimal("21.75")).quantize(
                    Decimal("1"), rounding=ROUND_HALF_UP
                )
            )
            mini_salary = int(
                (Decimal(str(mini_salary)) * Decimal(1000) / Decimal("21.75")).quantize(
                    Decimal("1"), rounding=ROUND_HALF_UP
                )
            )
        # 纯交集判定：只要岗位区间和期望区间有重叠就放行
        if mini_salary is None or max_salary is None:
            return False
        return job_salary[0] > max_salary or job_salary[1] < mini_salary

    # ==================== 地域 / 停顿 ====================

    def _location_whitelist_active(self) -> bool:
        """是否启用期望城市白名单。"""
        return bool(self.config is not None and self.config.city_names)

    def location_skip_reason(self, job_city: Optional[str], job_area: Optional[str]) -> Optional[str]:
        """岗位地域是否在配置的期望城市内；None 表示通过（或未配置城市）。"""
        names = self.config.city_names if self.config is not None else None
        return job_location.skip_reason(names, job_city, job_area)

    def _area_filter_active(self, city_code: Optional[str]) -> bool:
        """当前搜索城市是否要启用 areaFilter 地域白名单。"""
        if self.config is None or not self.config.area_filter:
            return False
        scope = self.config.area_filter_scope
        if not scope:
            return True
        return city_code is not None and city_code in scope

    @staticmethod
    def contains_any(text: Optional[str], words: Optional[List[str]]) -> bool:
        """文本是否命中列表中任意一个词（子串匹配）。"""
        if text is None or words is None:
            return False
        for w in words:
            if w is not None and w != "" and w in text:
                return True
        return False

    def _parse_salary_range(self, salary_text: str) -> Optional[List[int]]:
        try:
            return [int(re.sub(r"[^0-9]", "", s)) for s in salary_text.split("-")]
        except Exception as e:
            log.error("薪资解析异常！%s", e)
        return None

    def _resolve_wait_time_seconds(self) -> int:
        """取配置里的 wait_time（秒），非法值一律退回默认值。"""
        try:
            raw = self.config.wait_time if self.config is not None else None
            if raw is not None and raw.strip() != "":
                parsed = int(raw.strip())
                if parsed > 0:
                    return parsed
        except (ValueError, TypeError):
            pass
        return self.DEFAULT_WAIT_TIME_SECONDS

    def _pause_between_jobs(self) -> None:
        """每处理完一个岗位后的停顿。"""
        wait_time = self._resolve_wait_time_seconds()
        debugger = bool(self.config.debugger) if self.config is not None else False
        if debugger:
            seconds = wait_time
        else:
            min_sec = max(1, wait_time // 2)
            seconds = wait_time if min_sec >= wait_time else random.randint(min_sec, wait_time)
        log.debug(
            "岗位间停顿 %d 秒（wait_time=%d，debugger=%s）",
            seconds,
            wait_time,
            self.config.debugger if self.config is not None else None,
        )
        # 自适应降速：验证命中后间隔放大（封顶 2 倍）
        try:
            seconds = max(1, int(round(seconds * self.risk_guard.slowdown_factor)))
        except Exception:
            pass
        self.risk_guard.add_timing("等待", seconds)
        # 分段睡：wait_time 允许配得很大，一次性 sleep 几十秒会被卡死看门狗误判
        deadline = _now_ms() + seconds * 1000.0
        while _now_ms() < deadline:
            if self._is_stopped():
                return
            self._heartbeat()
            # 等待期间周期性做拟人动作（鼠标小幅移动）
            try:
                self.risk_guard.maybe_humanize()
            except Exception:
                pass
            remain_ms = deadline - _now_ms()
            sleep(max(1, min(5, int((remain_ms + 999) // 1000))))

    # ==================== 安全验证 / 403 分流 ====================

    @staticmethod
    def is_security_verify_url(url: Optional[str]) -> bool:
        """判断是不是 Boss 的安全验证页（含账号级封禁页，处理方式由调用方分流）。"""
        if url is None:
            return False
        return (
            "/web/user/safe/verify-slider" in url
            or "/web/passport/zp/verify" in url
            or "/web/passport/zp/security" in url
            or "security-check" in url
            or Boss.is_account_blocked_url(url)
        )

    @staticmethod
    def is_account_blocked_url(url: Optional[str]) -> bool:
        """是不是账号级封禁页（与滑块验证区分）。"""
        return account_block_guard.is_blocked_url("boss", url)

    def _try_auto_pass_slider(self, page: Optional[Page], url: str) -> bool:
        """在安全验证页上尝试自动过一次滑块（默认关闭，纯人工）。"""
        if not self.AUTO_SLIDER_PASS_ENABLED:
            log.info("【滑块验证】自动拖动已禁用（避免给风控补机器轨迹），等待人工完成")
            return False
        for attempt in range(1, self.AUTO_SLIDER_ATTEMPTS + 1):
            try:
                if page is None or page.is_closed():
                    return False
                if not self.is_security_verify_url(page.url):
                    return True
                log.info("【滑块验证】开始自动尝试（第%d次），当前页面：%s", attempt, url)

                # 1) 等滑块控件渲染出来
                handle = None
                handle_selectors = [
                    ".geetest_slider_button",
                    ".geetest_btn",
                    ".nc_iconfont.btn_slide",
                    "[class*='slider-btn']",
                    "[class*='slide-btn']",
                ]
                wait_deadline = _now_ms() + 8_000
                while _now_ms() < wait_deadline:
                    for sel in handle_selectors:
                        try:
                            cand = page.locator(sel).first
                            if cand.count() > 0 and cand.is_visible():
                                handle = cand
                                break
                        except Exception:
                            pass
                    if handle is not None:
                        break
                    # 有些版式要先点一下"点击按钮开始验证"才会出现滑块
                    try:
                        start_btn = page.locator(
                            ".geetest_wait, .geetest_radar_tip, [class*='verify-btn'], [class*='start-verify']"
                        ).first
                        if start_btn.count() > 0 and start_btn.is_visible():
                            start_btn.click(timeout=2_000)
                            sleep_ms(1_000)
                    except Exception:
                        pass
                    sleep_ms(500)

                if handle is None:
                    log.info("【滑块验证】未找到滑块控件（第%d次自动尝试），转为等待人工", attempt)
                    return False

                # 2) 量取滑块与轨道宽度
                box = handle.bounding_box()
                if box is None:
                    log.info("【滑块验证】滑块不可见（第%d次自动尝试），转为等待人工", attempt)
                    return False
                track_width = self._measure_slider_track(page, box["width"])

                log.info("【滑块验证】开始自动过滑块（第%d次）：轨道宽度约 %d px", attempt, int(track_width))

                # 3) 模拟人类拖拽
                start_x = box["x"] + box["width"] / 2
                start_y = box["y"] + box["height"] / 2
                page.mouse.move(start_x, start_y)
                sleep_ms(300)
                page.mouse.down()
                sleep_ms(250)

                move_deadline = _now_ms() + 4_000
                moved = 0.0
                pieces = 28
                while moved < track_width and _now_ms() < move_deadline:
                    remain = track_width - moved
                    # 变速：起步快、接近终点时明显放慢，末段只做 1~3px 微调
                    if remain > track_width * 0.6:
                        step = remain * 0.22 + random.uniform(0.0, 3.0)
                    elif remain > 6:
                        step = remain * 0.12 + random.uniform(0.0, 1.6)
                    else:
                        step = random.uniform(0.5, max(1.0, remain))
                    step = min(step, remain)
                    moved += step
                    # 纵向小幅抖动
                    y_jitter = random.uniform(-1.2, 1.2)
                    page.mouse.move(
                        start_x + moved,
                        start_y + y_jitter,
                        steps=max(1, int(math.ceil(pieces / 6.0))),
                    )
                    # 越接近终点停顿越长
                    if moved >= track_width:
                        pause_ms = 0
                    else:
                        pause_ms = int(40 + (moved / track_width) * 120) + random.randint(0, 39)
                    sleep_ms(pause_ms)
                # 4) 终点微调 + 松开前的小停顿
                page.mouse.move(start_x + track_width, start_y, steps=4)
                sleep_ms(600)
                page.mouse.up()

                # 5) 等结果：验证成功后 URL 会离开验证页
                result_deadline = _now_ms() + 10_000
                while _now_ms() < result_deadline:
                    self._heartbeat()
                    if not self.is_security_verify_url(page.url):
                        log.info("【滑块验证】自动尝试成功，已离开验证页：%s", page.url)
                        return True
                    sleep_ms(1_000)
                log.warn("【滑块验证】第%d次自动尝试未通过（当前仍在 %s），转为等待人工", attempt, page.url)
            except Exception as e:
                log.warn("【滑块验证】自动尝试异常（第%d次），转为等待人工：%s", attempt, self.first_line(str(e)))
        return False

    def _measure_slider_track(self, page: Page, handle_width: float) -> float:
        """估算滑块轨道总宽度（滑块需要拖动的距离）。"""
        track_selectors = [
            ".geetest_slider",
            ".geetest_slider_track",
            ".geetest_slider_bar",
            "[class*='slider-track']",
            "[class*='slide-track']",
            "[class*='slider-wrap']",
        ]
        for sel in track_selectors:
            try:
                track = page.locator(sel).first
                if track.count() > 0 and track.is_visible():
                    tb = track.bounding_box()
                    if tb is not None and tb["width"] > 100:
                        travel = tb["width"] - handle_width
                        if travel > 50:
                            return travel * random.uniform(0.82, 0.92)
            except Exception:
                pass
        # 回退：极验经典版轨道约 300px
        return 260 + random.uniform(0, 30)

    def _wait_for_slider_verify(self, page: Optional[Page]) -> None:
        """在安全验证页上等待人工通过（最多 15 分钟，超时硬停本轮）。"""
        entry_url = None
        try:
            entry_url = page.url if page is not None else None
        except Exception:
            pass
        if entry_url is not None and self.is_security_verify_url(entry_url):
            self._progress(
                "检测到Boss安全验证，先尝试自动通过"
                if self.AUTO_SLIDER_PASS_ENABLED
                else "检测到Boss安全验证，请在浏览器中手动完成（最多等 "
                + str(self.SLIDER_MANUAL_WAIT_MAX_MS // 60_000)
                + " 分钟）",
                0,
                0,
            )
            if self._try_auto_pass_slider(page, entry_url):
                self.risk_guard.note_verify_hit()
                self.risk_guard.cooldown_after_verify(self._is_stopped)
                return

        wait_start = _now_ms()
        last_notify = 0.0
        while True:
            if self._is_stopped():
                log.info("等待滑块验证期间收到停止指令，结束等待")
                return

            try:
                url = page.url if page is not None else None
            except Exception as e:
                log.warn("等待滑块验证时页面已不可用，结束等待：%s", self.first_line(str(e)))
                return
            if not self.is_security_verify_url(url):
                log.info("已离开安全验证页，继续投递：%s", url)
                self.risk_guard.note_verify_hit()
                self.risk_guard.cooldown_after_verify(self._is_stopped)
                return

            now = _now_ms()
            # 不再周期性自动重试；超过等待上限硬停本轮
            if now - wait_start >= self.SLIDER_MANUAL_WAIT_MAX_MS:
                self._risk_control_abort = True
                log.warn(
                    "【滑块验证】等待人工验证已超过 %d 分钟仍未通过，硬停本轮"
                    "（继续挂机只会让账号在验证页上停留更久，加深风控标记）",
                    self.SLIDER_MANUAL_WAIT_MAX_MS // 60_000,
                )
                self._progress("Boss滑块验证等待超时，本轮已停止", 0, 0)
                return

            if now - last_notify >= self.SLIDER_VERIFY_NOTIFY_INTERVAL_MS:
                last_notify = now
                waited = int((now - wait_start) // 1000)
                log.warn(
                    "【滑块验证】等待人工完成验证（已等待 %d 秒，最多等 %d 分钟）：%s",
                    waited,
                    self.SLIDER_MANUAL_WAIT_MAX_MS // 60_000,
                    url,
                )
                self._progress(
                    "等待Boss滑块验证（已等待"
                    + str(waited)
                    + "秒，请在浏览器中手动完成，最多等待 "
                    + str(self.SLIDER_MANUAL_WAIT_MAX_MS // 60_000)
                    + " 分钟）",
                    0,
                    0,
                )
            # 等待期间也要打心跳
            self._heartbeat()
            sleep(2)

    # ==================== 投递量刹车 / 配额 ====================

    def _run_quota_reached(self) -> bool:
        """单轮 + 单日 + 小时 + 静默时段 + 账实偏差 的统一刹车。"""
        if self._delivered_this_run >= self.RUN_DELIVERY_QUOTA:
            return True
        if self._hourly_quota_reached():
            return True
        if self._in_quiet_hours():
            return True
        if self._quota_drift_detected:
            return True
        return self._daily_quota_reached()

    def _probe_quota_baseline(self, scope: Optional[Page]) -> None:
        """用站点的权威数字给本地账本做一次体检（每 10 个岗位读一次）。"""
        tick = self._quota_probe_tick
        self._quota_probe_tick += 1
        if tick % 10 != 0 or scope is None or scope.is_closed():
            return
        try:
            text = scope.locator("body").inner_text(timeout=800)
            matcher = self.SITE_QUOTA_PATTERN.search(text)
            if not matcher:
                return
            site_used = int(matcher.group(1))
            site_left = int(matcher.group(2))
            db_count = self.boss_service.count_delivered_today()
            diff = abs(site_used - db_count)
            log.info(
                "额度校准：站点显示今日已沟通 %d 位、还剩 %d 次；库内记为 %s | 差额 %d",
                site_used,
                site_left,
                db_count,
                diff,
            )
            if site_left <= 0:
                log.warn("站点显示还剩 0 次沟通机会，按日上限收尾")
                self._daily_limit_reached = True
                self._local_quota_reached = True
                return
            tolerance = max(10, int(math.floor(site_used * 0.2 + 0.5)))
            if diff > tolerance:
                self._quota_drift_detected = True
                log.warn(
                    "账实不符：站点 %d / 库内 %s，差 %d 条（容差 %d）—— 说明仍有漏记路径，"
                    "继续投只会把日额度安全网彻底废掉，本轮收尾",
                    site_used,
                    db_count,
                    diff,
                    tolerance,
                )
        except Exception as e:
            log.debug("额度校准读取失败（忽略）：%s", e)

    def _hourly_quota_reached(self) -> bool:
        """滑动窗口小时配额：最近 60 分钟投递数达到上限（账号级，跨轮累计）。"""
        last_hour = self.risk_guard.recent_delivery_count()
        if last_hour >= self.HOURLY_DELIVERY_QUOTA:
            if not self._hourly_quota_hit:
                self._hourly_quota_hit = True
                log.warn(
                    "Boss最近 60 分钟已投递 %d 个，达到小时上限 %d，本轮收尾"
                    "（长时间高频活跃本身是风控特征，不是投得越多越好）",
                    last_hour,
                    self.HOURLY_DELIVERY_QUOTA,
                )
            return True
        return False

    def _in_quiet_hours(self) -> bool:
        """是否处于静默时段（凌晨不跑）。"""
        hour = datetime.now().hour
        if self.QUIET_START_HOUR <= hour < self.QUIET_END_HOUR:
            if not self._quiet_hours_hit:
                self._quiet_hours_hit = True
                log.info(
                    "当前处于静默时段（%d:00-%d:00），Boss 本轮不投递",
                    self.QUIET_START_HOUR,
                    self.QUIET_END_HOUR,
                )
            return True
        return False

    def _describe_quota_stop(self) -> str:
        """生成"为什么停"的人话原因。"""
        # 日上限优先
        if self.is_local_quota_reached():
            return "Boss 当前账号今日累计投递已达设定上限 " + str(self.DAILY_DELIVERY_QUOTA) + " 个"
        if self._daily_limit_reached:
            return "Boss今日沟通次数已被站点判定达上限"
        if self._hourly_quota_hit:
            return "Boss最近 60 分钟投递已达小时上限 " + str(self.HOURLY_DELIVERY_QUOTA) + " 个"
        if self._quiet_hours_hit:
            return (
                "当前处于静默时段（"
                + str(self.QUIET_START_HOUR)
                + ":00-"
                + str(self.QUIET_END_HOUR)
                + ":00），Boss 不投递"
            )
        if self._quota_drift_detected:
            return "站点沟通数与库内记账偏差过大（疑似漏记），本轮先停下等核对"
        return "本轮已投递 " + str(self._delivered_this_run) + " 个，达到单轮上限 " + str(self.RUN_DELIVERY_QUOTA)

    def _daily_quota_reached(self) -> bool:
        """只判"单日累计 150 个"这一道（查库，跨进程有效）。"""
        try:
            today_count = self.boss_service.count_delivered_today()
            if today_count >= self.DAILY_DELIVERY_QUOTA:
                log.warn(
                    "Boss当前账号今日累计已投递 %s 个，达到日上限 %d，主动收尾（不依赖站点弹窗）",
                    today_count,
                    self.DAILY_DELIVERY_QUOTA,
                )
                self._local_quota_reached = True
                self._daily_limit_reached = True
                return True
        except Exception as e:
            log.debug("统计当日投递量失败（忽略，仅按单轮阈值刹车）：%s", e)
        return False

    def is_account_blocked(self) -> bool:
        """外部可读的封禁状态。"""
        return self._account_blocked

    def is_local_quota_reached(self) -> bool:
        """结束原因是我们自己的日上限，而不是站点弹的"今日沟通已达上限"。"""
        return self._daily_limit_reached and self._local_quota_reached

    def get_account_blocked_url(self) -> str:
        """被 403 拦下来的页面 URL。"""
        return self._account_blocked_url

    def get_account_blocked_until(self) -> int:
        """站点给出的解封时刻（epoch 毫秒），0 表示没解析到。"""
        return self._account_blocked_until

    # ==================== 今日上限检测 ====================

    def _check_daily_limit(self, scope: Optional[Page]) -> bool:
        """检测 Boss 是否提示"今日沟通/投递已达上限"。"""
        # 先判单日量闸：不依赖页面，即使 scope 已关闭也要生效
        if self._daily_quota_reached():
            return True
        if scope is None or scope.is_closed():
            return self._daily_limit_reached
        try:
            text = scope.locator("body").inner_text(timeout=1500)
            if not self._match_daily_limit_text(text):
                return False
            log.warn("Boss提示今日沟通/投递已达上限，主动退出投递任务（配额当天不会恢复）")
            self._daily_limit_reached = True
            return True
        except Exception:
            return False

    def _has_daily_limit_signal(self, scope: Optional[Page]) -> bool:
        """页面正文是否出现配额提示（轻量版，用于高频轮询处）。"""
        try:
            if scope is None or scope.is_closed():
                return False
            text = scope.locator("body").inner_text(timeout=800)
            return self._match_daily_limit_text(text)
        except Exception:
            return False

    def _match_daily_limit_text(self, text: Optional[str]) -> bool:
        """判断一段正文里有没有"今日配额已满"的系统提示（行级判定）。"""
        if text is None or text == "":
            return False
        lines = text.split("\n")
        for i, line in enumerate(lines):
            if self._is_daily_limit_line(line):
                log.info("命中Boss配额提示行：%s", line.strip())
                return True
            # 提示可能被 UI 拆成两行（"今日沟通次数" / "已达上限"），合并后再判一次
            if i + 1 < len(lines):
                merged = (lines[i].strip() + " " + lines[i + 1].strip()).strip()
                if len(merged) <= 120 and self._is_daily_limit_line(merged):
                    log.info("命中Boss配额提示行（跨行）：%s", merged)
                    return True
        return False

    @staticmethod
    def _is_daily_limit_line(line: Optional[str]) -> bool:
        """单行文本是否等于"今日配额已满"提示（三个条件必须同时满足）。"""
        if line is None:
            return False
        s = line.strip()
        # 系统提示都是短句：超长基本是岗位描述 / 公司介绍正文
        if s == "" or len(s) > 100:
            return False
        day_word = "今日" in s or "今天" in s or "明天" in s or "次日" in s
        quota_word = "上限" in s or "用完" in s or "已满" in s or "用尽" in s
        deliver_word = "沟通" in s or "投递" in s or "打招呼" in s or "开聊" in s or "发起" in s
        return day_word and quota_word and deliver_word

    # ==================== 登录状态检测 ====================

    def _is_login_required(self) -> bool:
        try:
            button_locator = self.page.locator(LOGIN_BTNS)
            if button_locator.count() > 0 and "登录" in button_locator.text_content():
                return True
        except Exception:
            try:
                self.page.locator(PAGE_HEADER).wait_for()
                error_login_locator = self.page.locator(ERROR_PAGE_LOGIN)
                if error_login_locator.count() > 0:
                    error_login_locator.click()
                return True
            except Exception:
                log.info("没有出现403访问异常")
            log.info("cookie有效，已登录...")
            return False
        return False
