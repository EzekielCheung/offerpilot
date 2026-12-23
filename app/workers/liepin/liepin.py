"""猎聘平台自动化 Worker（对应原 worker/liepin/Liepin.java）。

OfferPilot 职航 - 求职自动化控制台。
"""

from __future__ import annotations

import json
import logging
import math
import re
import time
import urllib.parse
from datetime import datetime
from typing import Any, Callable, Dict, List, Optional

from patchright.sync_api import Error as PlaywrightError
from patchright.sync_api import (
    Locator,
    Page,
    Response,
)
from patchright.sync_api import TimeoutError as PlaywrightTimeoutError

from app.services.blacklist_service import (
    PLATFORM_LIEPIN,
    TYPE_COMPANY,
    TYPE_JOB,
    TYPE_RECRUITER,
)
from app.services.local_filter_service import LocalFilterService
from app.workers.liepin.liepin_config import LiepinConfig
from app.workers.liepin.locators import (
    CHAT_CLOSE,
    CHAT_HEADER,
    IM_CHAT_CLOSE,
    IM_CHAT_MODAL,
    IM_CONTACT_ENTRY,
    IM_CONTACT_ITEM,
    IM_CONTACT_LAST_MSG,
    IM_CONTACT_NAME,
    IM_CONTACT_TITLE_SUB,
    JOB_CARDS,
    NEXT_PAGE,
    PAGINATION_BOX,
    SUBSCRIBE_CLOSE_BTN,
)
from app.workers.service import reject_phrases
from app.workers.utils import account_block_guard, job_freshness, job_location, job_relevance, local_filter_matcher, search_combos
from app.workers.utils.account_blocked import AccountBlockedException
from app.workers.utils.playwright_util import human_mouse_move, sleep, sleep_ms
from app.workers.utils.risk_guard import RiskGuard

log = logging.getLogger(__name__)

# 实体字段 camelCase -> snake_case 映射（兼容 dict 与对象两种形态）
_ENTITY_SNAKE_MAP = {
    "jobId": "job_id",
    "jobTitle": "job_title",
    "jobLink": "job_link",
    "jobSalaryText": "job_salary_text",
    "jobArea": "job_area",
    "jobEduReq": "job_edu_req",
    "jobExpReq": "job_exp_req",
    "jobPublishTime": "job_publish_time",
    "compId": "comp_id",
    "compName": "comp_name",
    "compIndustry": "comp_industry",
    "compScale": "comp_scale",
    "hrId": "hr_id",
    "hrName": "hr_name",
    "hrTitle": "hr_title",
    "hrImId": "hr_im_id",
    "hrActive": "hr_active",
}


def _read_field(obj: Any, camel: str, snake: Optional[str] = None, default: Any = None) -> Any:
    """从 dict（camelCase 或 snake_case 键）或对象属性读取字段。"""
    if obj is None:
        return default
    if isinstance(obj, dict):
        if camel in obj:
            return obj[camel]
        if snake is not None and snake in obj:
            return obj[snake]
        return default
    if hasattr(obj, camel):
        return getattr(obj, camel)
    if snake is not None and hasattr(obj, snake):
        return getattr(obj, snake)
    return default


def _entity_field(entity: Any, camel: str, default: Any = None) -> Any:
    """按 camelCase 字段名读取猎聘岗位实体。"""
    return _read_field(entity, camel, _ENTITY_SNAKE_MAP.get(camel), default)


class Liepin:
    """猎聘自动化 Worker。"""

    # 每个"关键词 + 城市"组合最多翻到第几页。
    # 2026-12-22：从 1 提到 3——组合已压缩为「关键词 × 城市」，用多翻几页换取覆盖深度
    MAX_PAGES_PER_KEYWORD = 3

    # 连续多少页没有投递产出就提前结束该关键词
    MAX_IDLE_PAGES = 2

    # 薪资上限兜底倍数：岗位薪资上限超过"期望上限 × 这个倍数"就判为预算过高、跳过。
    # 2026-11-27 从 1.25 放宽到 2。
    SALARY_UPPER_RATIO = 2.0

    # 单轮最多跑多少个「关键词 × 城市」组合（2026-12-09 从 10 降到 8 加强防风控）。
    MAX_COMBOS_PER_ROUND = 8

    # 组合轮转游标：记录上一轮跑到全量组合列表的哪个位置（落盘持久化，重启不丢进度）。
    COMBO_CURSOR_KEY = "liepin.combo"

    # 每处理多少个岗位复核一次验证页
    VERIFY_PROBE_INTERVAL = 5

    # 站点没有"最新发布"排序：用列表接口的刷新时间在本地过滤陈旧岗位（解析失败放行）
    MAX_JOB_AGE_DAYS = 30

    # 用本地已见集合做增量：最近多少天内见过的岗位直接跳过
    SEEN_SKIP_DAYS = 3

    # 2026-12-22：单轮预算（投递量 / 时长），达到任意一个就收尾，不再固定只跑 N 个组合
    ROUND_DELIVERY_BUDGET = 30
    ROUND_TIME_BUDGET_MS = 60 * 60 * 1000

    # 猎聘改版后的右侧详情面板（卡片本身不再包含操作按钮）
    DETAIL_CARD = ".search-job-detail-card"

    # 详情面板里的「聊一聊」按钮。
    # 优先用埋点 id（最稳定），再退化到文本匹配，避免整类 class 名带随机串时失效。
    CHAT_BTN_IN_DETAIL = "[data-tlg-elem-id='c_pc_search_job_detail_card_chat_btn'], button:has-text('聊一聊')"

    # 站点提示/广告位文本的特征词（2026-12-09）。
    DIRTY_TITLE_HINTS = [
        "您已突破",
        "已突破每日",
        "每日投递已达上限",
        "请稍后重试",
        "请完成验证",
        "访问过于频繁",
        "安全验证",
    ]

    # 工作年限 -> 猎聘 workYearCode（实测：格式为"起始$结束"）
    WORK_YEAR_CODES = {
        "应届生": "1",
        "1年以内": "0$1",
        "1-3年": "1$3",
        "3-5年": "3$5",
        "5-10年": "5$10",
        "10年以上": "10$999",
    }

    # 招聘者活跃 -> 猎聘 pubTime（单位：天）。「今日活跃」是智联那边的说法，语义等同"一天以内"
    PUB_TIME_CODES = {
        "今日活跃": "1",
        "一天以内": "1",
        "三天以内": "3",
        "一周以内": "7",
        "一个月以内": "30",
    }

    # 学历 -> 猎聘 eduLevel（实测）
    EDU_LEVEL_CODES = {
        "博士": "020",
        "硕士": "030",
        "本科": "040",
        "大专": "050",
        "中专/中技": "060",
        "高中": "080",
        "初中及以下": "090",
    }

    def __init__(
        self,
        liepin_service=None,
        blacklist_service=None,
        cursor_service=None,
        local_filter_service=None,
        playwright_manager=None,
        risk_config=None,
        match_service=None,
    ):
        from app import deps

        self.liepin_service = liepin_service if liepin_service is not None else deps.get_liepin_service()
        self.blacklist_service = blacklist_service if blacklist_service is not None else deps.get_blacklist_service()
        self.cursor_service = cursor_service if cursor_service is not None else deps.get_task_cursor_service()
        self.local_filter_service = (
            local_filter_service if local_filter_service is not None else deps.get_local_filter_service()
        )
        self.playwright_manager = (
            playwright_manager if playwright_manager is not None else deps.get_playwright_manager()
        )
        self.risk_config = risk_config if risk_config is not None else deps.get_risk_config()
        self.match_service = match_service if match_service is not None else deps.get_job_match_service()
        self._ai_ready_cache: Optional[bool] = None

        # 可直接赋值属性（对齐原 @Setter）
        self.page: Optional[Page] = None
        self.config: Optional[LiepinConfig] = None
        # (message, current, total)
        self.progress_callback: Optional[Callable[[str, Optional[int], Optional[int]], None]] = None
        self.should_stop_callback: Optional[Callable[[], bool]] = None

        # 跨轮共享的"已判定"集合（由 JobService 注入；不注入时 prepare 加载已投递集合兜底）
        self.judged_job_ids: Optional[set] = None

        self.start_date: Optional[datetime] = None
        self.result_list: List[str] = []
        self.max_page: int = self.MAX_PAGES_PER_KEYWORD
        # 本轮判定过的岗位卡片总数（含被过滤的）
        self.scanned_count: int = 0
        # 当前这一页的接口岗位数据
        self.last_api_entities: List[Dict[str, Any]] = []
        self.verify_probe_counter: int = 0
        self.already_judged_skips: int = 0
        # 本轮中途是否因"用户在验证页过了验证、猎聘把正常页新开到另一个标签"而换了业务页
        self.page_switched_during_verify: bool = False

        # 统一风控：岗位间隔、单次上限、验证页识别、失败退避
        self.risk_guard = RiskGuard("liepin", "猎聘")

        # 账号级封禁（403 / 访问受限）状态，仅在本轮内有效
        self.account_blocked: bool = False
        self.account_blocked_url: str = ""
        self.account_blocked_until: int = 0

        # 本次运行是否撞上"今日投递/沟通已达上限"
        self.daily_limit_reached: bool = False
        # 本轮提前收尾原因（静默时段 / 小时上限 / 单轮超时），供 service 收尾文案使用
        self._stop_reason: Optional[str] = None
        # 本轮开始时刻（epoch 毫秒），用于单轮最长时长的保护性检查
        self._run_start_ms: int = 0

        # 按类型缓存的黑名单（company / job / recruiter）
        self.black_cache: Dict[str, List[str]] = {}
        # 本轮本地判定配置快照
        self.local_filter_snapshot: Optional[Dict[str, Any]] = None

    # ==================== 状态读取接口 ====================

    def get_scanned_count(self) -> int:
        """本轮判定过的岗位卡片总数（含被过滤的）；供 service 生成"0 投递"时的准确文案。"""
        return self.scanned_count

    def get_start_date(self) -> Optional[datetime]:
        return self.start_date

    def get_already_judged_skips(self) -> int:
        """本轮因"已判定过"跳过的岗位数（供服务层生成收尾文案）。"""
        return self.already_judged_skips

    def get_stop_reason(self) -> Optional[str]:
        """本轮因保护性节奏（静默时段 / 小时上限 / 单轮超时）提前收尾的原因；没有则返回 None。"""
        return self._stop_reason

    def is_daily_limit_reached(self) -> bool:
        return self.daily_limit_reached

    def is_account_blocked(self) -> bool:
        """本次运行是否命中账号级封禁（供 JobService 决定是否记账 + 停止续跑）。"""
        return self.account_blocked

    def get_account_blocked_url(self) -> str:
        """命中封禁的页面 URL（未命中返回空串）。"""
        return self.account_blocked_url

    def get_account_blocked_until(self) -> int:
        """站点给出的解封时刻（epoch 毫秒），0 表示没读到。"""
        return self.account_blocked_until

    def set_judged_job_ids(self, ids: Optional[set]) -> None:
        """注入跨轮共享的"已判定"集合（由 JobService 持有，一轮跑完不清空）。"""
        self.judged_job_ids = ids

    # ==================== 账号封禁 / 日上限检测 ====================

    def check_account_blocked(self, scene: str) -> None:
        """复核当前页面是不是账号级拦截页；命中就置位并抛 AccountBlockedException。"""
        if self.detect_account_blocked(scene):
            raise AccountBlockedException("liepin", self.account_blocked_url)

    def detect_account_blocked(self, scene: str) -> bool:
        """只判定并置位，不抛异常（给兜底 catch 用）。"""
        if self.account_blocked:
            return True
        if not account_block_guard.is_blocked_page("liepin", self.page):
            return False
        url = account_block_guard.safe_url(self.page)
        self.account_blocked = True
        self.account_blocked_url = url
        self.account_blocked_until = account_block_guard.parse_restore_time(self.page)
        log.error(
            "[猎聘] 在【%s】命中账号级封禁（403），立即停止整轮，不再换关键词重试：%s",
            scene,
            account_block_guard.short_url(url),
        )
        if self.account_blocked_until > 0:
            try:
                restore_time = datetime.fromtimestamp(self.account_blocked_until / 1000.0)
                log.warning(
                    "[猎聘] 站点页面给出的解封时间：%s（冷却将按此设置，而非固定 8 小时）",
                    restore_time,
                )
            except Exception:
                log.warning("[猎聘] 站点页面给出的解封时间：%s", self.account_blocked_until)
        self.info("猎聘账号被限制访问（403），本次任务立即停止，请勿重启重试")
        return True

    def detect_daily_limit(self) -> bool:
        """检测"今日投递/沟通已达上限"。"""
        if self.daily_limit_reached:
            return True
        try:
            body = self.page.locator("body").inner_text()
            if body is None:
                return False
            hit = (
                "您已突破" in body
                or "沟通次数已达上限" in body
                or "今日沟通已达上限" in body
                or "已达今日沟通上限" in body
            )
            if hit:
                self.daily_limit_reached = True
                log.info("[猎聘] 检测到今日投递上限提示，结束本轮剩余组合")
                self.info("猎聘提示今日投递已达上限，任务结束（等配额恢复后再启动）")
                return True
        except Exception as e:
            # 读不到正文时按「没到上限」继续投：会撞上限，但比误判成上限提前收工安全。
            log.debug("[猎聘] 检测今日投递上限时读取页面失败（按未命中处理）: %s", e)
        return False

    # ==================== 准备与执行 ====================

    def prepare(self) -> None:
        # 每轮用 config 表最新值重建风控参数，下一轮自动生效
        snapshot = {}
        if self.risk_config is not None:
            try:
                snapshot = self.risk_config.snapshot()
            except Exception as e:
                log.warning("[猎聘] 读取风控配置失败，沿用默认风控参数: %s", e)
        # 账号级风控状态（小时投递窗口 / 降速倍率）持久化，按当前账号作用域隔离
        self.risk_guard = RiskGuard("liepin", "猎聘", snapshot, state_store=self._state_store())
        self.start_date = datetime.now()
        self.result_list.clear()
        # 复位扫描计数（防止实例复用累加上一轮数字）
        self.scanned_count = 0
        # 复位风控计数（单次上限 / 连续失败）
        self.risk_guard.reset()
        # 风控等待（退避/过验证/批次休整）期间也要打心跳，否则会被卡死看门狗误判
        self.risk_guard.set_heartbeat(
            lambda: self.playwright_manager.heartbeat("liepin") if self.playwright_manager is not None else None
        )
        # 批次休整 / 等待验证期间响应停止指令
        self.risk_guard.set_stop_checker(self.should_stop)
        # 等待期间周期性做拟人动作（鼠标小幅移动），降低页面长时间静止带来的机器特征
        self.risk_guard.set_humanizer(lambda: human_mouse_move(self.page))
        self._stop_reason = None
        self.verify_probe_counter = 0
        self.page_switched_during_verify = False
        self.already_judged_skips = 0
        # 每轮清空黑名单与本地判定缓存（配置一轮内不变）
        self.black_cache = {}
        self.local_filter_snapshot = None
        self._ai_ready_cache = None
        # 2026-12-22：跨平台统一去重（其他平台已投递 + 最近已见，归一化「标题\u0001公司」）
        try:
            svc = self._seen_svc()
            self.cross_seen_keys = (
                set(svc.list_cross_platform_keys(self.SEEN_SKIP_DAYS) or set()) if svc else set()
            )
        except Exception as e:
            log.debug("[猎聘] 加载跨平台去重集合失败（忽略）：%s", e)
            self.cross_seen_keys = set()

        # 已判定集合：优先用 JobService 注入的跨轮共享实例（一轮跑完不清空），
        # 没有注入时退化为只加载"已投递"集合。
        if self.judged_job_ids is None:
            if self.liepin_service is None:
                self.judged_job_ids = set()
            else:
                self.judged_job_ids = set(self.liepin_service.list_delivered_job_ids())
            log.info(
                "已加载 %d 条「已投递」岗位用于去重（本轮不再重复判定）",
                len(self.judged_job_ids),
            )
        else:
            log.info(
                "沿用本次任务已判定的 %d 条岗位记录，本轮跳过这些岗位",
                len(self.judged_job_ids),
            )

    @staticmethod
    def is_search_api(url: Optional[str]) -> bool:
        """是否猎聘搜索结果接口（排除条件初始化那个接口）。"""
        return (
            url is not None
            and "com.liepin.searchfront4c.pc-search-job" in url
            and "com.liepin.searchfront4c.pc-search-job-cond-init" not in url
        )

    def parse_search_response(self, response: Optional[Response]) -> None:
        """同线程读响应体并解析；body 拿不到只记 debug，不影响投递。"""
        if response is None:
            return
        try:
            content_type = None
            try:
                headers = response.headers
                if headers:
                    content_type = headers.get("content-type")
            except Exception:
                pass
            if content_type is not None and "application/json" not in content_type:
                return
            text = response.text()
            if text:
                self.parse_and_persist_liepin_data(text)
        except Exception as e:
            log.debug("读取猎聘搜索结果响应体失败: %s", e)

    def navigate_and_capture(self, url: str) -> Optional[Response]:
        """导航到搜索页，并在同一线程等到这一次的搜索结果接口响应。

        导航偶发被其他 Playwright 操作干扰，失败时重试一次。
        """

        def action() -> None:
            try:
                self.page.goto(url, wait_until="domcontentloaded")
            except Exception as e:
                log.warning("猎聘搜索页导航失败（%s），1.5 秒后重试一次", e)
                sleep(1.5)
                self.page.goto(url, wait_until="domcontentloaded")

        try:
            with self.page.expect_response(
                lambda r: self.is_search_api(r.url) and r.status == 200,
                timeout=15000,
            ) as info:
                action()
            return info.value
        except Exception as e:
            log.warning("等待猎聘搜索结果接口失败（%s），本页按无数据处理", e)
            return None

    def click_and_capture(self, click_action: Callable[[], None]) -> Optional[Response]:
        """点翻页按钮，并在同一线程等到下一页的搜索结果响应。"""
        try:
            with self.page.expect_response(
                lambda r: self.is_search_api(r.url) and r.status == 200,
                timeout=15000,
            ) as info:
                click_action()
            return info.value
        except Exception as e:
            log.warning("翻页后未等到猎聘搜索接口响应（%s）", e)
            return None

    def execute(self) -> int:
        if self.page is None:
            raise RuntimeError("Liepin.page 未设置")
        if self.config is None:
            raise RuntimeError("Liepin.config 未设置")

        # 在开始执行前确保已注册接口监听 / 复位计数
        self.prepare()
        self._run_start_ms = int(time.time() * 1000)

        # 封禁状态是「一轮一个生命周期」：上一轮如果撞过 403，这里必须清掉
        self.account_blocked = False
        self.account_blocked_url = ""
        self.account_blocked_until = 0
        # 日上限标记也是"一轮一个生命周期"
        self.daily_limit_reached = False

        keywords = self.config.keywords
        if not keywords:
            log.warning("未配置关键词，执行结束")
            return 0

        # 地区多选：每个关键词 × 每个城市各跑一轮；没有配置城市时 cityCode 为空，按不限处理
        city_codes = self.config.city_code
        if not city_codes:
            city_codes = [""]

        # 2026-12-22：检索与判定解耦——组合只按「关键词 × 城市」展开；
        # 经验 / 学历 / 活跃度 / 薪资全部交给本地判定与 AI 过滤（URL 不再带这些筛选）。
        combos = search_combos.expand(keywords, city_codes, [], [], [], [])
        total_combos = len(combos)
        if total_combos == 0:
            log.warning("未配置关键词，执行结束")
            return 0
        log.info(
            "[猎聘] 搜索组合展开：关键词%d × 城市%d = %d 个组合（经验/学历/活跃/薪资交给本地判定与 AI）",
            len(keywords), len(city_codes), total_combos,
        )

        # 2026-12-22：按历史产出排序组合（高产出优先、长期零产出降权），取代固定游标轮转
        combos = self._order_combos(combos)
        run_count = min(self.MAX_COMBOS_PER_ROUND, total_combos)
        if run_count < total_combos:
            log.info(
                "本轮按产出排序取前 %d 个组合（全量 %d 个，其余下一轮继续）",
                run_count, total_combos,
            )
            self.info(f"本轮跑 {run_count} 个搜索组合（全量 {total_combos} 个，按历史产出排序取前 {run_count} 个）")

        # 每次"重新导航一次搜索页"之前都要随机停顿，第一轮除外（还没发生过请求）。
        navigation_count = 0
        round_start = time.time()
        start_delivered = len(self.result_list)

        for k in range(run_count):
            combo = combos[k]
            keyword = combo.keyword
            city_code = combo.city
            if self.should_stop():
                self.info("收到停止指令，提前结束关键词循环")
                break
            # 日上限命中后不要继续换组合：配额当天不会恢复，继续跑只是空转 + 加风控证据
            if self.daily_limit_reached:
                self.info("今日投递已达上限，结束本轮剩余组合")
                break
            if self._stop_reason:
                break
            # 单轮预算：投递量或时长达到上限就收尾（不再固定只跑 N 个组合）
            if len(self.result_list) - start_delivered >= self.ROUND_DELIVERY_BUDGET:
                self.info(f"本轮已达单轮投递预算（{self.ROUND_DELIVERY_BUDGET} 个），收尾")
                break
            if (time.time() - round_start) * 1000 >= self.ROUND_TIME_BUDGET_MS:
                self.info("本轮已达单轮时长预算，收尾")
                break
            # 保护性节奏：静默时段 / 滑动窗口小时上限 / 单轮最长时长
            stop_reason = self.risk_guard.check_protective_limits(self._run_start_ms)
            if stop_reason:
                self._stop_reason = stop_reason
                self.info(stop_reason)
                break
            delivered_before = len(self.result_list)
            try:
                if not self.ensure_page_alive():
                    self.info("浏览器多次重建失败，本次任务无法继续")
                    return len(self.result_list)
                if navigation_count > 0:
                    # 换关键词/换城市 = 重新导航一次搜索页（2026-12-09 间隔拉长到 40-70 秒）
                    self.risk_guard.pause_between_combos(self.should_stop)
                    if self.should_stop():
                        self.info("收到停止指令，结束关键词循环")
                        return len(self.result_list)
                navigation_count += 1
                self.submit(combo)
            except AccountBlockedException as blocked:
                # 账号级封禁不是「这个关键词失败」：换词重试只会继续给风控加证据。
                log.error("猎聘命中账号级封禁（403），结束本轮全部关键词：%s", blocked)
                return len(self.result_list)
            except Exception as e:
                # 页面可能是在这次操作「进行期间」才被换成拦截页的，兜底分支必须补一次静默判定
                if self.detect_account_blocked("关键词异常兜底"):
                    return len(self.result_list)
                log.error(
                    "猎聘关键词【%s】城市【%s】投递失败，跳过继续下一个：%s",
                    keyword,
                    city_code,
                    e,
                    exc_info=True,
                )
                self.info(f"【{keyword}】投递异常，跳过该城市: {e}")
                # 页面挂了就重建浏览器再继续，不再结束整轮任务
                if self.is_page_dead():
                    if not self.recover_page_if_dead():
                        self.info("浏览器多次重建失败，本次任务无法继续")
                        return len(self.result_list)
                    # 恢复成功：重投当前这个关键词（它刚才因为页面挂掉没跑成）
                    try:
                        self.submit(combo)
                    except AccountBlockedException as blocked:
                        log.error("猎聘浏览器恢复后重投时命中账号级封禁（403），结束本轮：%s", blocked)
                        return len(self.result_list)
                    except Exception as retry_err:
                        log.error("猎聘浏览器恢复后重投【%s】仍失败，跳过：%s", keyword, retry_err)
                        self.info(f"【{keyword}】页面恢复后重投失败，跳过该城市")
            # 记录本次组合产出（用于下一轮排序）
            if not self.should_stop() and not self.daily_limit_reached and not self._stop_reason:
                self._record_combo(combo, len(self.result_list) - delivered_before)
        timing = self.risk_guard.format_timings()
        if timing:
            log.info("[猎聘] 本轮耗时分布：%s", timing)
        return len(self.result_list)

    # ==================== 聊天记录自动拉黑 ====================

    def sync_blacklist_from_chats(self) -> int:
        """扫描「我的沟通」抽屉，把 HR 明确拒绝过的公司写进黑名单。

        整个方法吞掉所有异常：拉黑是投递之后的"锦上添花"，
        它失败绝不该让一次已经成功的投递变成失败。

        :return: 本次新增的黑名单公司数
        """
        if self.page is None or self.is_page_dead():
            log.warning("[猎聘] 页面不可用，跳过聊天记录扫描")
            return 0

        added = 0
        try:
            self.info("正在扫描猎聘聊天记录，自动整理黑名单…")

            # 入口只在首页/搜索结果页的固定浮层上，先去一个稳定页面
            self.page.goto("https://c.liepin.com/", timeout=30000, wait_until="domcontentloaded")
            sleep(4)

            entry = self.page.locator(IM_CONTACT_ENTRY)
            if entry.count() == 0:
                log.info("[猎聘] 未找到「我的沟通」入口，跳过扫描")
                return 0
            entry.first.click()
            sleep(5)

            items = self.page.locator(IM_CONTACT_ITEM)
            count = items.count()
            if count == 0:
                log.info("[猎聘] 聊天列表为空，跳过扫描")
                return 0
            log.info("[猎聘] 聊天列表共 %d 条会话，开始判定", count)

            # 已存在的黑名单先读出来，避免重复判定与重复写库
            if self.blacklist_service is not None:
                existing = self.blacklist_service.get_companies(PLATFORM_LIEPIN)
            else:
                existing = set()

            for i in range(count):
                try:
                    item = items.nth(i)

                    msg_el = item.locator(IM_CONTACT_LAST_MSG)
                    if msg_el.count() == 0:
                        continue
                    message = msg_el.first.text_content() or ""

                    # 只处理"对方在拒绝"的会话，其余一律不动
                    if not reject_phrases.is_rejection(message):
                        continue

                    sub_el = item.locator(IM_CONTACT_TITLE_SUB)
                    if sub_el.count() == 0:
                        continue
                    company = self.extract_company_from_sub(sub_el.first.text_content())
                    company = reject_phrases.clean_company_name(company)
                    if not reject_phrases.is_usable_company_name(company):
                        continue

                    # 本地已有则跳过，省一次数据库往返
                    if any(v is not None and (v in company or company in v) for v in existing):
                        continue

                    if self.blacklist_service is not None and self.blacklist_service.add(
                        PLATFORM_LIEPIN, TYPE_COMPANY, company
                    ):
                        added += 1
                        log.info("[猎聘] 自动加入黑名单：%s（回复：%s）", company, message)
                except Exception as e:
                    # 单条会话解析失败不影响其余会话
                    log.debug("[猎聘] 解析第 %s 条会话失败：%s", i, e)

            self.info(f"黑名单已更新：新增 {added} 家公司" if added > 0 else "聊天记录里没有新的拒绝信息，黑名单未变更")

        except Exception as e:
            log.warning("[猎聘] 聊天记录扫描失败（不影响投递结果）：%s", e)
        return added

    @staticmethod
    def extract_company_from_sub(sub: Optional[str]) -> Optional[str]:
        """从「招聘·广州星际悦动股份有限公司【usmile】」这样的文本里取出公司名。

        该字段格式是「职位·公司名」，也可能只有「职位」没有公司。
        以第一个「·」为界切分；没有分隔符时返回整串。
        """
        if sub is None:
            return None
        text = sub.strip()
        idx = text.find("·")
        if idx >= 0 and idx + 1 < len(text):
            return text[idx + 1 :].strip()
        return text

    # ==================== 黑名单 / 本地判定配置 ====================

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
            return self.match_service.evaluate("liepin", job_data)
        except Exception as exc:
            log.warning("[猎聘] AI匹配评估失败，降级本地规则：%s", exc)
            return {"decision": "fallback", "fallbackReason": str(exc)}
        finally:
            rg = getattr(self, "risk_guard", None)
            if rg is not None:
                rg.add_timing("AI匹配", time.time() - started)

    def local_filter(self) -> Dict[str, Any]:
        """本轮配置快照：一轮内配置不变，缓存到实例字段即可。"""
        if self.local_filter_service is None:
            return {
                "id": 1,
                "degree": None,
                "experience": None,
                "companySize": None,
                "salaryMin": None,
                "salaryMax": None,
                "activity": None,
                "relevance": 1,
                "relevanceInclude": None,
                "updatedAt": None,
            }
        if self.local_filter_snapshot is None:
            self.local_filter_snapshot = self.local_filter_service.get()
        return self.local_filter_snapshot

    @staticmethod
    def is_dirty_title(title: Optional[str]) -> bool:
        """是否是站点提示类脏数据（不是真实岗位）。

        判据：标题为空/单字，或命中站点提示文案。
        """
        if title is None:
            return True
        t = title.strip()
        if len(t) < 2:
            return True
        for kw in Liepin.DIRTY_TITLE_HINTS:
            if kw in t:
                return True
        return False

    def black_by_type(self, type_: str) -> List[str]:
        """按类型取黑名单（带本轮缓存）。

        公司类只用于匹配公司名，岗位类只用于匹配岗位名——混用会误杀。
        旧 config.blacklist 字段里的都是公司/泛词，归到公司类。
        """
        cached = self.black_cache.get(type_)
        if cached is not None:
            return cached
        merged: List[str] = []
        seen = set()
        try:
            if self.blacklist_service is not None:
                for value in self.blacklist_service.get_values(PLATFORM_LIEPIN, type_):
                    if value is not None and value not in seen:
                        seen.add(value)
                        merged.append(value)
        except Exception as e:
            log.warning("[猎聘] 读取黑名单(%s)失败：%s", type_, e)
        if type_ == TYPE_COMPANY and self.config is not None and self.config.blacklist:
            for kw in self.config.blacklist:
                if kw is not None and str(kw).strip():
                    v = str(kw).strip()
                    if v not in seen:
                        seen.add(v)
                        merged.append(v)
        self.black_cache[type_] = merged
        return merged

    def is_already_judged(self, entity: Any) -> bool:
        """这个岗位是否已经判定过（投过 / 判过不合适 / 命中过黑名单）。"""
        if not self.judged_job_ids or entity is None:
            return False
        job_id = _entity_field(entity, "jobId")
        return job_id is not None and job_id in self.judged_job_ids

    def is_stale_job(self, entity: Any) -> bool:
        """列表接口的刷新时间超过 MAX_JOB_AGE_DAYS 天视为陈旧岗位；解析失败放行。"""
        if entity is None:
            return False
        publish_time = _entity_field(entity, "jobPublishTime")
        return job_freshness.is_stale(publish_time, self.MAX_JOB_AGE_DAYS)

    def is_cross_seen(self, city: Any, job_title: Any, company_name: Any) -> bool:
        """跨平台去重：该岗位是否在其他平台已投递或最近已见（归一化的「城市\\u0001标题\\u0001公司」）。"""
        keys = getattr(self, "cross_seen_keys", None)
        if not keys:
            return False
        try:
            from app.services.seen_job_service import cross_key
            k = cross_key(city, job_title, company_name)
            return bool(k) and k in keys
        except Exception:
            return False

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
            return svc.order_combos("liepin", combos)
        except Exception:
            return list(combos)

    def _record_combo(self, combo, delivered: int) -> None:
        svc = self._combo_stats_svc()
        if svc is None or combo is None:
            return
        try:
            svc.record("liepin", combo.keyword, combo.city, delivered)
        except Exception:
            pass

    def _mark_seen(self, job_id: Any, job_title: str = "", company_name: str = "",
                   reason: str = "", city: str = "") -> None:
        """记录岗位最近见过（写库 + 加入本轮内存集合），用于后续轮次的增量跳过。"""
        if job_id is None:
            return
        key = str(job_id).strip()
        if not key:
            return
        svc = self._seen_svc()
        if svc is not None:
            try:
                svc.mark_seen("liepin", key, job_title or "", company_name or "", reason, city or "")
            except Exception:
                pass
        if getattr(self, "judged_job_ids", None) is not None:
            try:
                self.judged_job_ids.add(int(key))
            except (TypeError, ValueError):
                pass

    @staticmethod
    def _skip_should_pending(reason: Optional[str]) -> bool:
        """本地判定/AI 降级过滤时，方向相关的岗位其他条件未命中才放入待投递区。

        黑名单、地域、岗位方向未命中直接跳过。
        """
        text = str(reason or "")
        if "黑名单" in text or text.startswith("地域") or "投递方向" in text:
            return False
        return True

    def _read_jd_for_pending(self, card: Any, job_name: str) -> str:
        """本地判定过滤时点开详情面板读取 JD（仅用于写入待投递区，不投递）。"""
        try:
            if card is None or self.page is None or self.should_stop():
                return ""
            try:
                card.evaluate(
                    "(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})"
                )
            except Exception:
                pass
            name_el = card.locator(".search-job-card-name-text")
            click_target = name_el.first if name_el.count() > 0 else card
            click_target.click(timeout=6000)
            panel = self.page.locator(self.DETAIL_CARD).first
            panel.wait_for(state="visible", timeout=6000)
            if job_name and job_name.strip():
                panel_text = str(panel.inner_text())
                probe = job_name[:12] if len(job_name) > 12 else job_name
                if probe not in panel_text:
                    log.debug("[猎聘] 待投递读取JD：详情面板尚未切到当前岗位（面板不含【%s】）", probe)
                    return ""
            return self.read_detail_job_description(panel) or ""
        except Exception as exc:
            log.debug("[猎聘] 待投递读取JD失败（忽略）：%s", exc)
            return ""

    def _record_pending_skip(self, entity: Any, reason: str, jd_text: str = "") -> None:
        svc = getattr(self, "match_service", None)
        if svc is None or not hasattr(svc, "record_pending"):
            return
        try:
            job_link = self.safe_text(_entity_field(entity, "jobLink")) or ""
            if job_link.startswith("//"):
                job_link = "https:" + job_link
            elif job_link.startswith("/"):
                job_link = "https://www.liepin.com" + job_link
            svc.record_pending("liepin", {
                "jobKey": _entity_field(entity, "jobId"),
                "jobTitle": self.safe_text(_entity_field(entity, "jobTitle")),
                "companyName": self.safe_text(_entity_field(entity, "compName")),
                "salary": self.safe_text(_entity_field(entity, "jobSalaryText")),
                "location": self.safe_text(_entity_field(entity, "jobArea")),
                "experience": self.safe_text(_entity_field(entity, "jobExpReq")),
                "degree": self.safe_text(_entity_field(entity, "jobEduReq")),
                "jobUrl": job_link,
                "jdText": jd_text or "",
                "recruiter": self.safe_text(_entity_field(entity, "hrName")) or "",
                "recruiterTitle": self.safe_text(_entity_field(entity, "hrTitle")) or "",
            }, reason)
        except Exception as exc:
            log.debug("[猎聘] 记录待投递岗位失败（忽略）：%s", exc)

    def remember_judged(self, entity: Any) -> None:
        """记下这个岗位已经判定过（不区分结论）。"""
        if entity is not None:
            job_id = _entity_field(entity, "jobId")
            if job_id is not None and self.judged_job_ids is not None:
                self.judged_job_ids.add(job_id)
            if job_id is not None:
                self._mark_seen(
                    job_id,
                    self.safe_text(_entity_field(entity, "jobTitle")),
                    self.safe_text(_entity_field(entity, "compName")),
                    "已判定",
                    self.safe_text(_entity_field(entity, "jobArea")),
                )

    def mark_delivered_and_remember(
        self, job_id: Optional[int], job_title: str = "", company_name: str = "",
        city: str = "",
    ) -> None:
        """标记已投递 = 写库 + 记入已判定集合（带上城市/标题/公司供跨平台去重）。"""
        if job_id is None:
            return
        if self.liepin_service is not None:
            self.liepin_service.mark_delivered(job_id)
        if self.judged_job_ids is not None:
            self.judged_job_ids.add(job_id)
        self._mark_seen(job_id, job_title or "", company_name or "", "已投递", city or "")

    # ==================== 页面存活与恢复 ====================

    def is_page_dead(self) -> bool:
        """浏览器页面是否已经不可用（手动关窗口 / 崩溃）。"""
        try:
            return self.page is None or self.page.is_closed()
        except Exception:
            return True

    def ensure_page_alive(self) -> bool:
        """本轮开始/每个关键词前确认页面还活着；死了就重建。"""
        if not self.is_page_dead():
            return True
        return self.recover_page_if_dead()

    def recover_page_if_dead(self) -> bool:
        """页面失效时重建浏览器并刷新页面引用（最多 2 次）。"""
        if self.playwright_manager is None:
            return False
        for attempt in range(1, 3):
            if self.should_stop():
                return False
            try:
                self.info(f"猎聘浏览器已关闭，正在重建（第{attempt}/2次）")
                self.playwright_manager.ensure_ready("liepin")
                fresh = self.playwright_manager.get_liepin_page()
                if fresh is not None and not fresh.is_closed():
                    self.page = fresh
                    # 新页面没有旧页面的监听，重新准备一遍
                    self.prepare()
                    log.info("猎聘浏览器重建完成，继续投递")
                    self.info("猎聘浏览器已恢复，继续投递")
                    return True
            except Exception as e:
                log.warning("猎聘浏览器第 %d 次重建失败：%s", attempt, e)
            sleep(5 if attempt == 1 else 15)
        return False

    def adopt_verified_page(self, verified_page: Optional[Page]) -> bool:
        """验证结束后，把业务页切到"真正可用的那张"。

        旧页故意不关：那是猎聘的验证/安全中心页，关掉可能让站点重新判定为异常请求。

        :return: true 表示页面确实被换掉了
        """
        if verified_page is None:
            return False
        try:
            if verified_page.is_closed() or verified_page == self.page:
                return False
        except Exception:
            return False
        url = "?"
        try:
            u = verified_page.url
            if u is not None:
                url = u
        except Exception:
            pass
        self.page = verified_page
        # 标记换页：当前这页的卡片和 lastApiEntities 下标已经失配，不能再顺着往下投
        self.page_switched_during_verify = True
        if self.playwright_manager is not None:
            # 同步给 manager：否则后台登录监控还会去读那张残留的验证页
            self.playwright_manager.adopt_page("liepin", verified_page)
        log.info("验证已通过，业务页切换到新标签：%s", url)
        self.info("验证已通过，已切到新打开的猎聘页面继续投递")
        return True

    # ==================== 接口 JSON 解析与落库 ====================

    def parse_and_persist_liepin_data(self, json_text: str) -> None:
        try:
            root = json.loads(json_text)
            if not isinstance(root, dict):
                return
            # 兼容两种结构：data.data.jobCardList 或 data.jobCardList
            data_node = root.get("data")
            card_list = None
            if isinstance(data_node, dict):
                inner = data_node.get("data")
                if isinstance(inner, dict):
                    card_list = inner.get("jobCardList")
                if not isinstance(card_list, list):
                    card_list = data_node.get("jobCardList")
            if not isinstance(card_list, list):
                return
            parsed: List[Dict[str, Any]] = []
            for item in card_list:
                if not isinstance(item, dict):
                    continue
                job = item.get("job") if isinstance(item.get("job"), dict) else {}
                comp = item.get("comp") if isinstance(item.get("comp"), dict) else {}
                recruiter = item.get("recruiter") if isinstance(item.get("recruiter"), dict) else {}

                job_id = self.read_long(job.get("jobId"))
                if job_id is None:
                    continue

                entity: Dict[str, Any] = {
                    "jobId": job_id,
                    "jobTitle": self.read_text(job.get("title")),
                    "jobLink": self.read_text(job.get("link")),
                    "jobSalaryText": self.read_text(job.get("salary")),
                    "jobArea": self.read_text(job.get("dq")),
                    "jobEduReq": self.read_text(job.get("requireEduLevel")),
                    "jobExpReq": self.read_text(job.get("requireWorkYears")),
                    "jobPublishTime": self.read_text(job.get("refreshTime")),
                    "compId": self.read_long(comp.get("compId")),
                    "compName": self.read_text(comp.get("compName")),
                    "compIndustry": self.read_text(comp.get("compIndustry")),
                    "compScale": self.read_text(comp.get("compScale")),
                    "hrId": self.read_text(recruiter.get("recruiterId")),
                    "hrName": self.read_text(recruiter.get("recruiterName")),
                    "hrTitle": self.read_text(recruiter.get("recruiterTitle")),
                    "hrImId": self.read_text(recruiter.get("imId")),
                    # 活跃度：接口只有 inDay（今天是否活跃），用于本地"一天以内"判定
                    "hrActive": "今日活跃" if self._as_bool(recruiter.get("inDay"), False) else "",
                }

                # 站点提示文案会被接口当成岗位返回，入库只会污染数据表
                if self.is_dirty_title(entity.get("jobTitle")):
                    log.debug("跳过站点提示类脏数据：jobId=%s title=%s", job_id, entity.get("jobTitle"))
                    continue

                parsed.append(entity)
            # 空结果也要落库+推进版本号：这是"服务器明确返回 0 个岗位"
            try:
                if parsed and self.liepin_service is not None:
                    self.liepin_service.insert_snapshots_if_not_exists_batch(parsed)
            except Exception as e:
                log.warning("批量保存猎聘岗位数据失败: %s", e)
            self.last_api_entities = parsed
        except Exception as e:
            log.warning("解析猎聘JSON失败: %s", e)

    @staticmethod
    def read_text(node: Any) -> Optional[str]:
        if node is None:
            return None
        if isinstance(node, (dict, list)):
            return None
        if isinstance(node, bool):
            v = "true" if node else "false"
        else:
            v = str(node)
        return None if v == "" else v

    @staticmethod
    def read_long(node: Any) -> Optional[int]:
        if node is None or isinstance(node, (dict, list)):
            return None
        try:
            if isinstance(node, bool):
                return None
            if isinstance(node, (int, float)):
                v = int(node)
                return None if v == 0 else v
            if isinstance(node, str):
                if node == "":
                    return None
                v = int(node.strip())
                return None if v == 0 else v
        except Exception as e:
            log.debug("忽略异常（已降级）: %s", e)
        return None

    @staticmethod
    def _as_bool(node: Any, default: bool = False) -> bool:
        if isinstance(node, bool):
            return node
        if isinstance(node, (int, float)):
            return node != 0
        if isinstance(node, str):
            return node.strip().lower() == "true"
        return default

    @staticmethod
    def safe_text(s: Optional[str]) -> Optional[str]:
        if s is None:
            return None
        return s.replace("\n", " ").replace("【 ", "[").replace(" 】", "]")

    # ==================== 停止 / 进度 ====================

    def should_stop(self) -> bool:
        return self.should_stop_callback is not None and bool(self.should_stop_callback())

    def info(self, msg: str) -> None:
        if self.progress_callback is not None:
            self.progress_callback(msg, None, None)
        else:
            log.info("%s", msg)

    # ==================== 卡片操作 ====================

    def open_detail_and_find_chat_button(self, card: Locator, job_name: Optional[str]) -> Optional[Locator]:
        """点开卡片，在右侧详情面板里找「聊一聊」按钮。

        :param card: 岗位卡片
        :param job_name: 岗位标题，用于确认详情面板已切到这张卡片
        :return: 详情面板里的「聊一聊」按钮；找不到返回 None
        """
        try:
            name_el = card.locator(".search-job-card-name-text")
            click_target = name_el.first if name_el.count() > 0 else card
            click_target.click(timeout=8000)

            panel = self.page.locator(self.DETAIL_CARD).first
            panel.wait_for(state="visible", timeout=8000)

            # 详情面板是复用的：确认它已经切到当前这张卡片，避免点到上一个岗位的按钮
            if job_name is not None and job_name.strip():
                panel_text = str(panel.inner_text())
                probe = job_name[:12] if len(job_name) > 12 else job_name
                if probe not in panel_text:
                    log.debug("[猎聘] 详情面板尚未切到当前岗位（面板文本不含【%s】），跳过本卡片", probe)
                    return None

            btn = panel.locator(self.CHAT_BTN_IN_DETAIL)
            btn.first.wait_for(state="visible", timeout=8000)
            return btn.first
        except Exception as e:
            log.debug("[猎聘] 点开卡片后详情面板里未找到「聊一聊」按钮：%s", e)
            return None

    def read_detail_job_description(self, panel: Any = None) -> str:
        """读取猎聘右侧详情面板里的 JD 正文。"""
        try:
            target = panel if panel is not None else self.page.locator(self.DETAIL_CARD).first
            selectors = [
                ".job-detail-body",
                ".job-description",
                ".job-intro",
                ".job-detail-content",
                ".job-detail-box",
                ".job-description-content",
                "[class*='job-description']",
                "[class*='job-detail-body']",
                "[class*='job-detail']",
            ]
            for selector in selectors:
                try:
                    node = target.locator(selector)
                    if node.count() > 0:
                        text = str(node.first.inner_text() or "").strip()
                        if len(text) >= 30:
                            return text[:5000]
                except Exception:
                    continue
            text = str(target.inner_text() or "").strip()
            return text[:5000]
        except Exception as exc:
            log.debug("[猎聘] 读取详情面板 JD 失败：%s", exc)
            return ""

    def submit(self, combo: Optional[search_combos.Combo]) -> None:
        keyword = combo.keyword if combo is not None else ""
        city_code = combo.city if combo is not None else ""
        # 清洗关键词：去掉前后引号与多余空白
        clean_keyword = "" if keyword is None else keyword.replace('"', "").strip()
        # 导航 + 同线程抓取本次搜索结果（避免回调线程死锁，也避免异步读 body 的竞态）
        # 2026-12-14：组合里的年限/学历/活跃度/薪资单值一并带到站点，让站点侧也按这一档检索
        target_url = (
            self.get_search_url(
                city_code,
                combo.experience if combo is not None else None,
                combo.degree if combo is not None else None,
                combo.activity if combo is not None else None,
                combo.salary if combo is not None else None,
            )
            + "&key="
            + clean_keyword
        )
        self.last_api_entities = []
        nav_start = time.time()
        self.parse_search_response(self.navigate_and_capture(target_url))
        self.risk_guard.add_timing("导航", time.time() - nav_start)

        # 账号级封禁必须先于验证页判断：403 没有「完成验证」这条路
        self.check_account_blocked("搜索结果页")

        # 日上限检测（2026-12-09）：撞上限时站点弹「您已突破每日…」提示框，必须提前收手
        if self.detect_daily_limit():
            return

        # 已经重新导航到本关键词的搜索页并重抓了接口数据 -> 卡片和 lastApiEntities 又对上了
        self.page_switched_during_verify = False

        # 打开搜索页后先看一眼是不是被弹到验证页：命中就等人工过验证
        if self.risk_guard.is_verify_page(self.page):
            verified_page = self.risk_guard.wait_for_verify_and_resolve(self.page, self.should_stop, self.info, None)
            if verified_page is None:
                return
            self.adopt_verified_page(verified_page)
            # 验证通过后重新加载搜索页再抓一次数据
            self.last_api_entities = []
            self.parse_search_response(self.navigate_and_capture(target_url))
            # 过完验证的这次重载也可能直接落到拦截页，必须复核
            self.check_account_blocked("验证后重载")
            self.page_switched_during_verify = False

        # 等待结果列表就绪：有分页按分页翻，只有一页也照投，确实没结果就跳过本关键词
        pagination_box = self.wait_for_result_list(clean_keyword)
        if pagination_box is None:
            self.info(f"【{clean_keyword}】搜索结果为空，跳过该关键词")
            return
        # 默认按单页处理：结果不足一页时 Ant Design 不渲染分页容器
        self.max_page = 1
        if pagination_box.count() > 0:
            self.set_max_page(pagination_box.locator("li"))
        self._idle_pages = 0

        for i in range(self.max_page):
            if self.should_stop():
                self.info("收到停止指令，结束分页循环")
                return
            # 投满一批会自动休整后继续，不再结束关键词分页
            self.risk_guard.can_deliver()
            try:
                # 尝试关闭订阅弹窗
                close_btn = self.page.locator(SUBSCRIBE_CLOSE_BTN)
                if close_btn.count() > 0:
                    close_btn.click()
            except Exception:
                pass

            # 等待岗位卡片挂载（不要求可见，避免因遮挡造成超时）
            self.page.wait_for_selector(JOB_CARDS, state="attached", timeout=15000)
            delivered_before_page = len(self.result_list)
            if not self.last_api_entities:
                # 没有接口数据就无法判断岗位是否对口，直接跳过本页
                log.warning("第【%s】页没有可用的岗位数据，跳过本页以免误投（%s）", i + 1, clean_keyword)
            else:
                self.info(f"正在投递【{clean_keyword}】第【{i + 1}】页...")
                self.submit_job(city_code)
                self.info(f"已投递第【{i + 1}】页所有的岗位...")

            # 连续 N 页没有投递产出就提前结束该关键词（不再固定翻满页数）
            if len(self.result_list) - delivered_before_page <= 0:
                self._idle_pages += 1
                if self._idle_pages >= self.MAX_IDLE_PAGES:
                    self.info(f"【{clean_keyword}】连续 {self._idle_pages} 页没有投递产出，提前结束该关键词")
                    break
            else:
                self._idle_pages = 0

            # 已到本关键词的页数上限：直接收尾，不要再点"下一页"
            if i + 1 >= self.max_page:
                break

            # 查找下一页按钮（AntD v5 结构）
            pagination_box = self.page.locator(PAGINATION_BOX)
            next_li = pagination_box.locator(NEXT_PAGE)
            if next_li.count() > 0:
                cls = next_li.first.get_attribute("class")
                disabled = cls is not None and "ant-pagination-disabled" in cls
                if not disabled:
                    # 翻页是最容易被判定为机器人的动作之一：先随机停一下再点
                    self.risk_guard.pause_between_pages(self.should_stop)
                    # 翻页并同线程抓取下一页的搜索结果
                    self.last_api_entities = []
                    btn = next_li.first.locator("button.ant-pagination-item-link")
                    if btn.count() > 0:
                        page_response = self.click_and_capture(lambda: btn.first.click())
                    else:
                        page_response = self.click_and_capture(lambda: next_li.first.click())
                    self.parse_search_response(page_response)
                    # 翻页同样可能翻到拦截页：先分封禁（硬停），再分验证页（等人工）
                    self.check_account_blocked("翻页")
                    # 翻完页复核验证页：命中就等人工，过了继续翻
                    if self.risk_guard.is_verify_page(self.page):
                        verified_page = self.risk_guard.wait_for_verify_and_resolve(
                            self.page, self.should_stop, self.info, None
                        )
                        if verified_page is None:
                            return
                        if self.adopt_verified_page(verified_page):
                            # 页面被整体换掉了：收尾本关键词
                            self.info(f"【{clean_keyword}】验证后页面已切换，本关键词提前收尾")
                            return
                else:
                    break
            else:
                break
        self.info(f"【{clean_keyword}】关键词投递完成！")

    # ==================== 搜索 URL 构造 ====================

    def get_search_url(
        self,
        city_code: Optional[str],
        experience: Optional[str],
        degree: Optional[str],
        activity: Optional[str],
        salary: Optional[str],
    ) -> str:
        """构造搜索 URL：城市 + 关键词 + 单值筛选条件（2026-12-14）。"""
        parts: List[str] = ["https://www.liepin.com/zhaopin/?"]
        if city_code is not None and city_code != "":
            parts.append("city=" + city_code + "&")
            parts.append("dq=" + city_code + "&")
        # 薪资前置检索（2026-12-14）：当前组合的单个薪资档位，只负责收窄站点结果集
        self.append_salary(parts, salary)
        # 组合里的单值条件带到站点：站点只认单值，多值会被整段丢弃（2026-12-09 实测）
        self.append_single_code(parts, "workYearCode", self.WORK_YEAR_CODES, experience, "工作年限")
        self.append_single_code(parts, "eduLevel", self.EDU_LEVEL_CODES, degree, "学历")
        self.append_pub_time(parts, activity)
        # scene=condition 必须带：没有它站点会把上述参数当成"初始态"清空
        parts.append("scene=condition&")
        parts.append("currentPage=0")
        return "".join(parts)

    def append_salary(self, sb: List[str], raw: Optional[str]) -> None:
        """薪资前置检索（2026-12-14）。

        猎聘搜索页薪资参数是 salaryCode：固定档位 1..7，或自定义 下限$上限（单位万/年）。
        只负责搜索收窄，不决定投递。
        """
        if raw is None:
            return
        v = raw.strip().replace("，", ",")
        if v == "" or v == "不限":
            return
        # 平台固定档位：1..7 直接作为 salaryCode
        if re.fullmatch(r"[1-7]", v):
            sb.append("salaryCode=" + v + "&")
            return
        # 平台自定义档位：下限$上限（万/年）
        if "$" in v:
            pair = v.split("$")
            if len(pair) == 2 and re.fullmatch(r"\d+(?:\.\d+)?", pair[0]) and re.fullmatch(r"\d+(?:\.\d+)?", pair[1]):
                sb.append("salaryCode=" + pair[0] + "$" + pair[1] + "&")
            return
        # 兼容 10-25 / 10,25 这类写法，统一成平台的自定义格式 10$25
        parts = re.split(r"[,~\-]", v)
        if len(parts) >= 2:
            lo = re.sub(r"[^0-9.]", "", parts[0])
            hi = re.sub(r"[^0-9.]", "", parts[1])
            if lo != "" and hi != "":
                sb.append("salaryCode=" + lo + "$" + hi + "&")

    def append_single_code(
        self, sb: List[str], param: str, codes: Dict[str, str], value: Optional[str], label: str
    ) -> None:
        """单值编码下发（组合展开后每个维度只有一个值，不会再出现逗号多值）。"""
        if value is None or value.strip() == "" or value.strip() == "不限":
            return
        code = codes.get(value.strip())
        if code is None:
            log.warning("猎聘筛选项【%s】的取值【%s】不在已知编码里，本次不带该条件（本地仍会判）", label, value)
            return
        sb.append(param + "=" + code.replace("$", "%24") + "&")

    def warn_invalid_filter(self, label: str, invalid: List[str], all_invalid: bool) -> None:
        """配置里的取值可能来自别的平台，猎聘不支持时明确告知用户。"""
        if not invalid:
            return
        log.warning("猎聘筛选项【%s】中这些取值猎聘不支持，已忽略: %s", label, invalid)
        self.info("猎聘筛选项【" + "、".join(invalid) + "】不是猎聘支持的取值，已忽略")
        if all_invalid:
            log.warning("猎聘筛选项【%s】全部取值无效，本次该条件不生效（等于不限）", label)
            self.info("猎聘筛选项【" + label + "】全部取值无效，本次该条件不生效（等于不限）")

    def append_pub_time(self, sb: List[str], value: Optional[str]) -> None:
        """招聘者活跃度（pubTime，单位天）多选 -> 只下发一个值。

        "≤1天"与"≤7天"取并集就等于"≤7天"，所以多选时取最大天数。
        """
        if value is None or value.strip() == "":
            return
        # 「不限」优先：勾选后等于不按活跃度筛，URL 不带 pubTime，也不对共存的具体档位告警
        for part in value.split(","):
            if part.strip() == "不限":
                return
        max_days = -1
        invalid: List[str] = []
        for part in value.split(","):
            v = part.strip()
            if v == "":
                continue
            code = self.PUB_TIME_CODES.get(v)
            if code is None:
                invalid.append(v)
                continue
            try:
                max_days = max(max_days, int(code))
            except ValueError:
                pass
        self.warn_invalid_filter("招聘者活跃度", invalid, max_days <= 0)
        if max_days > 0:
            sb.append("pubTime=" + str(max_days) + "&")

    def split_cfg(self, v: Optional[str]) -> List[str]:
        """配置里的多选串（逗号分隔）-> 列表（统一委托给 LocalFilterService）。"""
        return LocalFilterService.split(v)

    # ==================== 本地过滤判定 ====================

    def multi_filter_skip_reason(
        self, entity: Any, city_code: Optional[str], force_rules: bool = False
    ) -> Optional[str]:
        """多选筛选的本地校验。

        :param force_rules: AI 不可用时强制使用原本地规则兜底
        :return: None 表示通过；否则返回不通过原因
        """
        if entity is None:
            return None

        job_area = _entity_field(entity, "jobArea")
        job_title = _entity_field(entity, "jobTitle")
        comp_name = _entity_field(entity, "compName")
        hr_name = _entity_field(entity, "hrName")
        hr_title = _entity_field(entity, "hrTitle")
        job_edu_req = _entity_field(entity, "jobEduReq")
        job_exp_req = _entity_field(entity, "jobExpReq")
        comp_scale = _entity_field(entity, "compScale")
        job_salary_text = _entity_field(entity, "jobSalaryText")
        hr_active = _entity_field(entity, "hrActive")

        # 地域过滤（"只投容城县"这类区县级约束）
        if self.area_filter_active(city_code) and not self.match_area(
            job_area, self.config.area_filter if self.config is not None else None
        ):
            area_text = "[" + ", ".join(str(x) for x in (self.config.area_filter or [])) + "]"
            return "地域【" + ("" if job_area is None else job_area) + "】不在指定范围" + area_text

        # 期望城市白名单（2026-12-23）：拦截搜索结果混入的异地岗位；原因以「地域」开头，不进待投递区
        if self.config is not None and self.config.city_names:
            location_skip = job_location.skip_reason(self.config.city_names, None, job_area)
            if location_skip is not None:
                return location_skip

        # 黑名单（2026-12-09 修）：按类型分开匹配 —— 公司类只比公司名，岗位类只比岗位名
        job_title_for_black = "" if job_title is None else job_title
        comp_for_black = "" if comp_name is None else comp_name
        for kw in self.black_by_type(TYPE_COMPANY):
            if comp_for_black != "" and kw in comp_for_black:
                return "公司黑名单命中【" + kw + "】"
        for kw in self.black_by_type(TYPE_JOB):
            if job_title_for_black != "" and kw in job_title_for_black:
                return "岗位黑名单命中【" + kw + "】"
        # HR 黑名单：猎聘接口有 recruiterName / recruiterTitle，两个都比
        for kw in self.black_by_type(TYPE_RECRUITER):
            hr_name_s = "" if hr_name is None else hr_name
            hr_title_s = "" if hr_title is None else hr_title
            if (hr_name_s != "" and kw in hr_name_s) or (hr_title_s != "" and kw in hr_title_s):
                return "HR黑名单命中【" + kw + "】"

        # AI 匹配就绪时：只保留黑名单/地域等安全硬约束，学历/年限/薪资/活跃度/方向改由 AI 判定
        if self._ai_match_ready() and not force_rules:
            return None

        # 2026-12-09：筛选条件统一从「本地判定」配置读（三平台共用一套）
        lf = self.local_filter()
        # 方向闸门先判：方向不相关直接跳过（不进待投递）；方向相关再看其他条件
        relevance = lf.get("relevance")
        if relevance is None or relevance == 1:
            relevance_skip = job_relevance.direction_skip_reason(
                job_title,
                LocalFilterService.split(lf.get("relevanceInclude")),
            )
            if relevance_skip is not None:
                return relevance_skip
        # 2026-12-09：统一走 LocalFilterMatcher —— 学历按等级、年限/规模/薪资按区间交集
        if not local_filter_matcher.match_degree(self.split_cfg(lf.get("degree")), job_edu_req):
            return "学历要求【" + str(job_edu_req) + "】不在所选范围"
        if not local_filter_matcher.match_experience(self.split_cfg(lf.get("experience")), job_exp_req):
            return "工作年限【" + str(job_exp_req) + "】不在所选范围"
        if not local_filter_matcher.match_company_size(self.split_cfg(lf.get("companySize")), comp_scale):
            return "公司人数【" + str(comp_scale) + "】不在所选范围"
        salary_skip = local_filter_matcher.salary_skip_reason(lf.get("salaryMin"), lf.get("salaryMax"), job_salary_text)
        if salary_skip is not None:
            return salary_skip
        # 活跃度：猎聘接口只给 recruiter.inDay（今天是否活跃）
        activity_skip = self.check_hr_activity(lf.get("activity"), hr_active)
        if activity_skip is not None:
            return activity_skip
        return None

    def area_filter_active(self, city_code: Optional[str]) -> bool:
        """当前搜索城市是否要启用 areaFilter 地域白名单。"""
        if self.config is None or not self.config.area_filter:
            return False
        scope = self.config.area_filter_scope
        if not scope:
            return True
        return city_code is not None and city_code in scope

    @staticmethod
    def match_area(actual: Optional[str], selected: Optional[List[str]]) -> bool:
        """地域匹配：用包含匹配（猎聘地域文案是 省-市-区 的短横线结构）。"""
        if not selected:
            return True
        if actual is None or actual.strip() == "":
            return False
        for s in selected:
            if s is not None and s != "" and s in actual:
                return True
        return False

    def check_hr_activity(self, activity: Optional[str], hr_active: Optional[str]) -> Optional[str]:
        """招聘者活跃度本地判定（2026-12-09）。

        猎聘接口只提供 recruiter.inDay（布尔：今天是否活跃）：
        - 配置只要「一天以内」-> 严格按 inDay 判，非今日活跃直接跳过；
        - 配置含更宽的档位（三天/一周/一月）或「不限」-> 接口无法区分，放行。
        """
        selected = self.split_cfg(activity)
        if not selected:
            return None  # 整项留空 = 不筛
        # 活跃度是"人选属性"，不存在"岗位标注活跃不限"这种文案，勾「不限」等价于不限制
        if "不限" in selected:
            return None
        today_like = ("一天以内", "今日活跃", "一日内活跃", "在线", "今日")
        only_today = len(selected) == 1 and any(w in selected[0] for w in today_like)
        if not only_today:
            return None  # 含更宽档位，接口判不了，放行
        if hr_active is None or hr_active == "":
            return None  # 读不到活跃信息，放行
        if "今日" in hr_active or "一天" in hr_active:
            return None
        return "招聘者活跃度【" + hr_active + "】不满足一天以内"

    def parse_salary_range(self, cfg: Optional[str]) -> Optional[List[int]]:
        """解析配置里的期望薪资：支持 "13$20" / "13-20" / "13,20"，返回 k/月。无法识别返回 None。"""
        if cfg is None:
            return None
        t = cfg.strip()
        if t == "" or t == "不限":
            return None
        parts = re.split(r"[$,，]", t)
        if len(parts) < 2:
            parts = t.split("-")
        if len(parts) < 2:
            return None
        try:
            lo = int(math.floor(float(re.sub(r"[^0-9.]", "", parts[0])) + 0.5))
            hi = int(math.floor(float(re.sub(r"[^0-9.]", "", parts[1])) + 0.5))
            if lo <= 0 and hi <= 0:
                return None
            return [min(lo, hi), max(lo, hi)]
        except Exception:
            return None

    # ==================== 搜索结果等待与分页 ====================

    def wait_for_result_list(self, keyword: str) -> Optional[Locator]:
        """等搜索结果就绪，返回分页容器 Locator；页面确实没有职位列表时返回 None。"""
        pagination_box = self.page.locator(PAGINATION_BOX)
        if self.try_wait_for(PAGINATION_BOX, 10000):
            return pagination_box

        # 分页没渲染出来，但列表已经有卡片：只有一页，继续投
        if self.try_wait_for(JOB_CARDS, 2000):
            log.info("猎聘关键词【%s】未出现分页容器，按单页处理", keyword)
            return pagination_box

        # 首屏可能还在加载（服务刚启动后第一次搜索尤其慢），重新加载再给一次机会
        log.warning("等待猎聘搜索结果超时，重新加载搜索页后重试一次: %s", keyword)
        try:
            self.page.reload(timeout=20000)
        except Exception as e:
            log.warning("重新加载猎聘搜索页失败: %s", e)
        if self.try_wait_for(PAGINATION_BOX, 10000) or self.try_wait_for(JOB_CARDS, 3000):
            return pagination_box
        return None

    def try_wait_for(self, selector: str, timeout_ms: int) -> bool:
        """等待某个选择器出现，超时返回 False 而不是抛异常。"""
        try:
            self.page.wait_for_selector(selector, timeout=timeout_ms)
            return True
        except Exception:
            return False

    # ==================== 聊天窗口 ====================

    def wait_for_chat_window(self, page: Page) -> None:
        """等待点「聊一聊」后弹出的聊天窗口（新版聊天弹窗优先，兼容旧版头部长条）。"""
        try:
            page.wait_for_selector(IM_CHAT_MODAL, timeout=5000)
        except Exception as e:
            log.warning("等待聊天窗口超时，继续尝试后续步骤：%s", e)

    def close_chat_window(self, page: Page) -> None:
        """关闭聊天窗口（新版抽屉 / 旧版标题栏，都找不到就留着，不影响后续点击）。"""
        try:
            close = page.locator(IM_CHAT_CLOSE)
            if close.count() > 0:
                sleep(1)
                close.first.click()
        except Exception as e:
            log.debug("关闭聊天窗口失败：%s", e)

    def set_max_page(self, lis: Locator) -> None:
        try:
            count = lis.count()
            if count >= 2:
                page_text = lis.nth(count - 2).text_content()
                page_num = int(str(page_text).strip())
                # 页数封顶在 MAX_PAGES_PER_KEYWORD：分页条报 20 页也只取第 1 页
                if page_num > 1:
                    self.max_page = min(page_num, self.MAX_PAGES_PER_KEYWORD)
        except Exception as e:
            # 页数解析失败沿用默认值（1 页）
            log.debug("[猎聘] 解析翻页页数失败，沿用默认值: %s", e)

    # ==================== 岗位卡片投递 ====================

    def submit_job(self, city_code: Optional[str]) -> None:
        job_cards = self.page.locator(JOB_CARDS)
        count = job_cards.count()
        for i in range(count):
            # 每张卡片打一次进度心跳：卡死看门狗靠它区分"页面慢"和"线程卡死"
            if self.playwright_manager is not None:
                self.playwright_manager.heartbeat("liepin")
            if self.should_stop():
                self.info("收到停止指令，结束卡片遍历")
                return
            # 保护性节奏：静默时段 / 滑动窗口小时上限 / 单轮最长时长
            stop_reason = self.risk_guard.check_protective_limits(self._run_start_ms)
            if stop_reason:
                self._stop_reason = stop_reason
                self.info(stop_reason)
                return
            # 前面已经判定封禁 -> 剩下的卡片一张都不点，直接抛给 execute 收尾
            if self.account_blocked:
                raise AccountBlockedException("liepin", self.account_blocked_url)
            # 本轮中途被弹去验证页、用户在新标签里过了验证 -> 页面已经换成另一张了
            if self.page_switched_during_verify:
                return

            # 获取当前岗位卡片（用于后续操作与缺省展示）
            current_job_card = self.page.locator(JOB_CARDS).nth(i)
            # 从接口数据获取展示所需字段，若接口数据缺失则使用缺省占位，仍尝试打招呼
            job_name = None
            company_name = None
            salary = None
            recruiter_name = None
            api_entity = None
            if i < len(self.last_api_entities):
                api_entity = self.last_api_entities[i]

                # 已判定去重（2026-12-01）：整条链上最快的出口，放在所有判定之前
                if self.is_already_judged(api_entity):
                    self.already_judged_skips += 1
                    log.debug(
                        "岗位【%s·%s】已判定过，跳过",
                        self.safe_text(_entity_field(api_entity, "compName")),
                        self.safe_text(_entity_field(api_entity, "jobTitle")),
                    )
                    continue

                # 每张进到这里的就是"扫到并做了判定"的岗位，先计数再判过滤
                self.scanned_count += 1

                # 跨平台去重（2026-12-22）：其他平台已投递或最近已见的岗位不再重复判定/投递
                if self.is_cross_seen(
                    _entity_field(api_entity, "jobArea"),
                    _entity_field(api_entity, "jobTitle"),
                    _entity_field(api_entity, "compName"),
                ):
                    self.remember_judged(api_entity)
                    log.info(
                        "岗位【%s·%s】在其他平台已投递或最近已见，跳过",
                        self.safe_text(_entity_field(api_entity, "compName")),
                        self.safe_text(_entity_field(api_entity, "jobTitle")),
                    )
                    continue

                # 新鲜度：站点没有"最新发布"排序，用列表接口的刷新时间本地过滤长期未刷新的岗位
                if self.is_stale_job(api_entity):
                    self.remember_judged(api_entity)
                    log.info(
                        "岗位【%s·%s】刷新时间【%s】已超过 %s 天未更新，跳过",
                        self.safe_text(_entity_field(api_entity, "compName")),
                        self.safe_text(_entity_field(api_entity, "jobTitle")),
                        _entity_field(api_entity, "jobPublishTime"),
                        self.MAX_JOB_AGE_DAYS,
                    )
                    continue

                # 多选筛选本地兜底：站点 URL 参数不保证支持多值，按接口数据再筛一遍
                skip_reason = self.multi_filter_skip_reason(api_entity, city_code)
                if skip_reason is not None:
                    # 判过就记下：下一轮/下个关键词再遇到它，直接走上面的快速出口
                    self.remember_judged(api_entity)
                    if self._skip_should_pending(skip_reason):
                        log.info(
                            "岗位【%s·%s】%s，已放入待投递区",
                            self.safe_text(_entity_field(api_entity, "compName")),
                            self.safe_text(_entity_field(api_entity, "jobTitle")),
                            skip_reason,
                        )
                        # 点开详情面板读取 JD，让本地判定过滤的待投递岗位也带 JD 信息
                        jd_text = self._read_jd_for_pending(
                            current_job_card,
                            self.safe_text(_entity_field(api_entity, "jobTitle")) or "",
                        )
                        self._record_pending_skip(api_entity, skip_reason, jd_text=jd_text)
                    else:
                        log.info(
                            "岗位【%s·%s】%s，跳过",
                            self.safe_text(_entity_field(api_entity, "compName")),
                            self.safe_text(_entity_field(api_entity, "jobTitle")),
                            skip_reason,
                        )
                    continue
                job_name = self.safe_text(_entity_field(api_entity, "jobTitle"))
                company_name = self.safe_text(_entity_field(api_entity, "compName"))
                salary = self.safe_text(_entity_field(api_entity, "jobSalaryText"))
                recruiter_name = self.safe_text(_entity_field(api_entity, "hrName"))
            if recruiter_name is None:
                recruiter_name = "HR"
            if job_name is None:
                job_name = "岗位"
            if company_name is None:
                company_name = "公司"
            if salary is None:
                salary = ""

            try:
                # 使用 JavaScript 滚动到卡片位置，更稳定
                try:
                    # 先滚动到卡片位置
                    current_job_card.evaluate(
                        "(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})"
                    )
                    # 再次确保元素在视窗中
                    current_job_card.evaluate(
                        "(element) => { const rect = element.getBoundingClientRect(); "
                        "if (rect.top < 0 || rect.bottom > window.innerHeight) "
                        "{ element.scrollIntoView({behavior: 'instant', block: 'center'}); } }"
                    )
                except Exception as scroll_error:
                    log.warning("JavaScript滚动失败，尝试页面滚动: %s", scroll_error)
                    # 备用方案：滚动页面到大概位置
                    self.page.evaluate(f"window.scrollBy(0, {i * 200})")

                # 查找 HR 区域 - 尝试多种可能的 HR 标签选择器
                hr_area = None
                hr_selectors = [
                    ".recruiter-info-box",  # 根据页面源码，这是主要的 HR 区域类名
                    ".recruiter-info, .hr-info, .contact-info",
                    "[class*='recruiter'], [class*='hr-'], [class*='contact']",
                    ".job-card-footer, .card-footer",
                    ".job-bottom, .bottom-info",
                ]
                for selector in hr_selectors:
                    temp_hr_area = current_job_card.locator(selector)
                    if temp_hr_area.count() > 0:
                        hr_area = temp_hr_area.first
                        log.debug("找到HR区域，使用选择器: %s", selector)
                        break

                # 如果找不到特定的 HR 区域，使用整个卡片
                if hr_area is None:
                    log.debug("未找到特定HR区域，使用整个岗位卡片")
                    hr_area = current_job_card

                # 鼠标悬停到 HR 区域，触发按钮显示
                hover_success = False
                hover_retries = 3
                for retry in range(hover_retries):
                    try:
                        # 检查 HR 区域是否可见，如果不可见则跳过悬停
                        if not hr_area.is_visible():
                            log.debug("HR区域不可见，跳过悬停操作")
                            hover_success = True  # 设为成功，继续后续流程
                            break
                        hr_area.hover(timeout=5000)
                        hover_success = True
                        break
                    except Exception as hover_error:
                        log.warning("第%d次悬停失败: %s", retry + 1, hover_error)
                        if retry < hover_retries - 1:
                            # 重试前重新滚动确保元素可见
                            try:
                                current_job_card.evaluate(
                                    "(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})"
                                )
                                sleep_ms(500)  # 等待滚动完成
                            except Exception as e:
                                log.warning("重试前滚动失败: %s", e)
                if not hover_success:
                    log.warning("悬停操作失败，但继续查找按钮")

            except Exception as e:
                log.error("处理岗位卡片失败: %s", e)
                continue

            # 查找聊一聊按钮
            button: Optional[Locator] = None
            button_text = ""
            try:
                # 2026-12-10 实测：猎聘改成「左卡片 + 右详情面板」，按钮不在卡片里
                detail_button = self.open_detail_and_find_chat_button(current_job_card, job_name)
                if detail_button is not None:
                    button = detail_button
                    txt = detail_button.text_content()
                    button_text = ("" if txt is None else str(txt)).strip()
            except Exception as e:
                log.error("详情面板查找按钮失败: %s", e)

            # 详情面板没找到时，再退回卡片内查找（兼容页面回落到旧版布局的情况）
            try:
                if button is None:
                    button_selectors = [
                        "button.ant-btn.ant-btn-primary.ant-btn-round",
                        "button.ant-btn.ant-btn-round.ant-btn-primary",
                        "button[class*='ant-btn'][class*='primary']",
                        "button[class*='ant-btn'][class*='round']",
                        "button[class*='chat'], button[class*='talk']",
                        ".chat-btn, .talk-btn, .contact-btn",
                        "button:has-text('聊一聊')",
                        "button",  # 最后尝试所有按钮
                    ]
                    for selector in button_selectors:
                        try:
                            temp_buttons = current_job_card.locator(selector)
                            button_count = temp_buttons.count()
                            log.debug("选择器 '%s' 找到 %d 个按钮", selector, button_count)

                            for j in range(button_count):
                                temp_button = temp_buttons.nth(j)
                                try:
                                    if temp_button.is_visible():
                                        text = temp_button.text_content()
                                        log.debug("按钮文本: '%s'", text)
                                        if text is not None and text.strip() != "":
                                            button = temp_button
                                            button_text = text.strip()
                                            # 只关注"聊一聊"按钮
                                            if "聊一聊" in text:
                                                log.debug("找到目标按钮: '%s'", text)
                                                break
                                except Exception as ignore:
                                    log.debug("获取按钮文本失败: %s", ignore)

                            if button is not None and "聊一聊" in button_text:
                                break
                        except Exception as e:
                            log.debug("选择器 '%s' 查找失败: %s", selector, e)
            except Exception as e:
                log.error("查找按钮失败: %s", e)
                continue

            # 提取 jobId（用于更新投递状态）
            job_id_for_update = None
            if i < len(self.last_api_entities):
                job_id_for_update = _entity_field(self.last_api_entities[i], "jobId")
            if job_id_for_update is None:
                job_id_for_update = self.extract_job_id_from_card(current_job_card)

            # 检查按钮文本并点击
            if button is not None and "聊一聊" in button_text:
                # AI 匹配：读取详情面板 JD 与简历语义匹配，未达自动阈值则跳过/进入待投递区
                if self._ai_match_ready() and api_entity is not None:
                    jd_text = self.read_detail_job_description()
                    job_link = self.safe_text(_entity_field(api_entity, "jobLink")) or ""
                    if job_link.startswith("//"):
                        job_link = "https:" + job_link
                    elif job_link.startswith("/"):
                        job_link = "https://www.liepin.com" + job_link
                    match_job = {
                        "jobKey": _entity_field(api_entity, "jobId"),
                        "jobTitle": job_name,
                        "companyName": company_name,
                        "salary": salary,
                        "location": self.safe_text(_entity_field(api_entity, "jobArea")),
                        "experience": self.safe_text(_entity_field(api_entity, "jobExpReq")),
                        "degree": self.safe_text(_entity_field(api_entity, "jobEduReq")),
                        "jobUrl": job_link,
                        "jdText": jd_text,
                        "recruiter": self.safe_text(_entity_field(api_entity, "hrName")) or "",
                        "recruiterTitle": self.safe_text(_entity_field(api_entity, "hrTitle")) or "",
                    }
                    match_result = self._evaluate_ai_match(match_job)
                    decision = match_result.get("decision")
                    if decision in ("pending", "skip"):
                        if api_entity is not None:
                            self.remember_judged(api_entity)
                        log.info(
                            "[猎聘] AI匹配%s（综合 %.1f 分）| 公司：%s | 岗位：%s",
                            "进入待投递区" if decision == "pending" else "跳过",
                            float(match_result.get("finalScore") or 0.0),
                            company_name or "",
                            job_name or "",
                        )
                        continue
                    if decision == "fallback":
                        fallback_skip = self.multi_filter_skip_reason(api_entity, city_code, force_rules=True)
                        if fallback_skip is not None:
                            self.remember_judged(api_entity)
                            if self._skip_should_pending(fallback_skip):
                                self._record_pending_skip(api_entity, fallback_skip, jd_text=jd_text)
                                log.info(
                                    "岗位【%s·%s】%s，已放入待投递区",
                                    company_name or "",
                                    job_name or "",
                                    fallback_skip,
                                )
                            else:
                                log.info(
                                    "岗位【%s·%s】%s，跳过",
                                    company_name or "",
                                    job_name or "",
                                    fallback_skip,
                                )
                            continue
                    elif decision == "auto_apply":
                        log.info(
                            "[猎聘] AI匹配通过，自动投递（综合 %.1f 分）| 公司：%s | 岗位：%s",
                            float(match_result.get("finalScore") or 0.0),
                            company_name or "",
                            job_name or "",
                        )

                # 投满一批会自动休整后继续，任务不结束
                self.risk_guard.can_deliver()
                self.risk_guard.pause_between_jobs(self.should_stop)
                try:
                    # 在点击按钮前进行鼠标微调，先向右移动2像素，再向左移动2像素
                    try:
                        bounding_box = button.bounding_box()
                        if bounding_box is not None:
                            center_x = bounding_box["x"] + bounding_box["width"] / 2
                            center_y = bounding_box["y"] + bounding_box["height"] / 2

                            # 先移动到按钮中心
                            self.page.mouse.move(center_x, center_y)
                            sleep_ms(50)

                            # 向右移动2像素
                            self.page.mouse.move(center_x + 2, center_y)
                            sleep_ms(50)

                            # 向左移动2像素（回到中心再向左2像素）
                            self.page.mouse.move(center_x - 2, center_y)
                            sleep_ms(50)

                            # 回到中心位置
                            self.page.mouse.move(center_x, center_y)
                            sleep_ms(50)

                            log.debug("完成鼠标微调，准备点击按钮")
                    except Exception as move_error:
                        log.warning("鼠标微调失败，直接点击按钮: %s", move_error)

                    # 点击上限 6 秒
                    job_label = ((company_name or "") + " " + (job_name or "")).strip()
                    log.info("点击聊一聊：%s", job_label)
                    deliver_start = time.time()
                    try:
                        button.click(timeout=6000)
                    except Exception as click_error:
                        log.warning("点击聊一聊失败（%s），跳过该岗位：%s", click_error, job_label)
                        # 连续失败达到阈值会退避：连着点不动通常说明已经被限流
                        self.risk_guard.on_failure(self.should_stop)
                        continue
                    self.risk_guard.on_delivered()

                    # 猎聘点「聊一聊」会自动发送打招呼语；简历发送功能已移除，只打招呼
                    try:
                        # 等待聊天界面加载
                        self.wait_for_chat_window(self.page)
                        self.close_chat_window(self.page)
                    except Exception as e:
                        log.warning("关闭聊天窗口失败，但投递可能已成功: %s", e)
                    self.risk_guard.add_timing("投递", time.time() - deliver_start)

                    self.result_list.append(
                        "【" + company_name + " " + job_name + " " + salary + " " + recruiter_name + " " + "】"
                    )
                    # 点击成功后标记为已投递
                    if job_id_for_update is not None:
                        self.mark_delivered_and_remember(
                        job_id_for_update, job_name, company_name,
                        self.safe_text(_entity_field(api_entity, "jobArea")),
                    )

                except Exception as e:
                    log.error("点击按钮失败: %s", e)
            else:
                # 如果按钮是"继续聊"，视为已投递
                if button is not None and "继续聊" in button_text and job_id_for_update is not None:
                    self.mark_delivered_and_remember(
                        job_id_for_update, job_name, company_name,
                        self.safe_text(_entity_field(api_entity, "jobArea")),
                    )
                if button is not None:
                    log.debug(
                        "跳过岗位（按钮文本不匹配）: 【%s】的【%s·%s】岗位，按钮文本: '%s'",
                        company_name,
                        job_name,
                        salary,
                        button_text,
                    )

            # 每处理几个岗位复核一次验证页（读正文有 1.5 秒开销，不逐岗做）
            self.verify_probe_counter += 1
            if self.verify_probe_counter >= self.VERIFY_PROBE_INTERVAL:
                self.verify_probe_counter = 0
                # 顺序不能反：403 是「账号被拒」，没有可完成的动作
                self.check_account_blocked("岗位列表")
                if self.risk_guard.is_verify_page(self.page):
                    verified_page = self.risk_guard.wait_for_verify_and_resolve(
                        self.page, self.should_stop, self.info, None
                    )
                    if verified_page is None:
                        return
                    # 换了页就直接结束本页：下标和卡片已经错位
                    if self.adopt_verified_page(verified_page):
                        return

    def extract_job_id_from_card(self, card: Locator) -> Optional[int]:
        """从岗位卡片的 data 属性中提取 jobId（兼容 lastApiEntities 缺失场景）。"""
        try:
            # 新版页面：jobId 在"聊一聊"容器的 data-tlg-ext 里（%7B%22jobId%22%3A%22...）
            chat_box = card.locator("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']")
            if chat_box.count() > 0:
                chat_ext = chat_box.first.get_attribute("data-tlg-ext")
                if chat_ext is not None and chat_ext != "":
                    decoded = urllib.parse.unquote(chat_ext)
                    node = json.loads(decoded)
                    if isinstance(node, dict):
                        job_id = node.get("jobId")
                        if job_id is not None and str(job_id) != "":
                            return int(job_id)
        except Exception:
            pass
        try:
            ext = card.get_attribute("data-tlg-ext")
            if ext is not None and ext != "":
                try:
                    decoded = urllib.parse.unquote(ext)
                    node = json.loads(decoded)
                    job_id_str = node.get("jobId") if isinstance(node, dict) else None
                    if job_id_str is not None and str(job_id_str) != "":
                        return int(job_id_str)
                except Exception:
                    m = re.search(r'\\"jobId\\":\\"(\d+)\\"', ext)
                    if m:
                        return int(m.group(1))
            scm = card.get_attribute("data-tlg-scm")
            if scm is not None:
                m = re.search(r"jobId=(\d+)", scm)
                if m:
                    return int(m.group(1))
        except Exception:
            pass
        return None
