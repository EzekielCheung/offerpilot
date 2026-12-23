"""智联招聘平台自动化 Worker（对应原 worker/zhilian/ZhiLian.java）。

OfferPilot 职航 - 求职自动化控制台。
"""
from __future__ import annotations

import logging
import random
import re
import time
import urllib.parse
from datetime import datetime
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional

from patchright.sync_api import (
    Page,
    Locator,
    Error as PlaywrightError,
    TimeoutError as PlaywrightTimeoutError,
)

from app.workers.service import reject_phrases
from app.workers.utils import account_block_guard
from app.workers.utils import activity_freshness
from app.workers.utils import job_location
from app.workers.utils import job_relevance
from app.workers.utils import local_filter_matcher
from app.workers.utils import search_combos
from app.workers.utils.account_blocked import AccountBlockedException
from app.workers.utils.constant import UNLIMITED_CODE
from app.workers.utils.job import Job
from app.workers.utils.playwright_util import human_mouse_move, sleep, sleep_ms
from app.workers.utils.risk_guard import RiskGuard
from app.workers.zhilian.zhilian_config import ZhilianConfig
from app.services.blacklist_service import (
    PLATFORM_ZHILIAN,
    TYPE_COMPANY,
    TYPE_JOB,
)
from app.services.local_filter_service import LocalFilterService

log = logging.getLogger(__name__)


class ZhiLian:
    """智联招聘自动投递 Worker（Playwright 版本）。"""

    # 单轮最多跑多少个搜索组合（2026-12-09，与猎聘口径一致）。
    # 组合展开后总量可能上千，一轮跑完不现实，必须分批 + 轮转。
    MAX_COMBOS_PER_ROUND = 8

    # 组合轮转游标 key（2026-12-09 落盘，重启不丢进度）
    COMBO_CURSOR_KEY = "zhilian.combo"

    # 新版站点的岗位卡片选择器（旧版是 div.joblist-box__item，改版后已不存在）
    CARD_SELECTOR = "div.job-card"

    # 单个关键词最多处理多少屏（一屏约 20 条，滚一次加载一屏）。
    # 2026-12-22：从 1 提到 3——组合已压缩为「关键词 × 城市」，用多翻几屏换取覆盖深度
    MAX_PAGES_PER_KEYWORD = 3

    # 连续多少屏没有任何投递产出，就判定该关键词已挖完、提前结束。
    # 2026-12-22：从 4 降到 2，配合 3 屏上限让"连续无产出提前结束"真正生效
    MAX_IDLE_SCREENS = 2

    # 连续多少个岗位被过滤，就提前放弃当前这一屏、滚动加载下一批。
    # 2026-12-01 从 15 提到 80（基本等于停用），避免高过滤率下漏掉对口岗位。
    MISS_STREAK_TO_SKIP_SLIDE = 80

    # 单日投递量上限：100 个（2026-11-29 新增；2026-12-08 修正为单账号额度）
    DAILY_DELIVERY_QUOTA = 100

    # 每投出几个才查一次库校准日上限（口径偏差不超过 5 个）
    DAILY_QUOTA_CHECK_INTERVAL = 5

    # 每处理多少个岗位复核一次验证页
    VERIFY_PROBE_INTERVAL = 5

    # 每扫描多少个岗位汇报一次进度
    SCAN_REPORT_INTERVAL = 10

    # 站点没有"最新发布"排序：用本地已见集合做增量，最近多少天内见过的岗位直接跳过
    SEEN_SKIP_DAYS = 3

    # 2026-12-22：单轮预算（投递量 / 时长），达到任意一个就收尾，不再固定只跑 N 个组合
    ROUND_DELIVERY_BUDGET = 30
    ROUND_TIME_BUDGET_MS = 60 * 60 * 1000

    # 学历 -> 智联 URL 参数 el 的取值（2026-11 实测，非猜测）
    DEGREE_CODES: Dict[str, str] = {
        "初中及以下": "9",
        "高中": "7",
        "中专/中技": "12",
        "大专": "5",
        "本科": "4",
        "硕士": "3",
    }

    # 工作年限 -> 智联 URL 参数 we 的取值（实测：经验不限 = -1，可与具体年限逗号叠加）。
    # 「1年以内」是本地判定（filter 页）的文案，与智联站点的「1年以下」同指 0-1 年；
    # 两个文案都映射到 0001，否则用户在本地判定里勾「1年以内」时智联会静默丢掉这一档。
    EXPERIENCE_CODES: Dict[str, str] = {
        "经验不限": "-1",
        "1年以下": "0001",
        "1年以内": "0001",
        "1-3年": "0103",
        "3-5年": "0305",
        "5-10年": "0510",
        "10年以上": "1099",
    }

    # JD 正文候选选择器（2026-12-17 按智联当前页面 DOM 实测校准，按优先级排列）。
    # 旧选择器在当前页面已全部不存在，且彻底移除了宽容器兜底。
    JD_CONTENT_SELECTORS: List[str] = [
        ".job-description__content",
        ".job-description",
        ".job-detail-card__body",
        ".job-detail-modules__body",
    ]

    def __init__(self, zhilian_service=None, blacklist_service=None, cursor_service=None,
                 local_filter_service=None, playwright_manager=None, risk_config=None,
                 match_service=None):
        from app import deps

        self.zhilian_service = zhilian_service if zhilian_service is not None else deps.get_zhilian_service()
        self.blacklist_service = (
            blacklist_service if blacklist_service is not None else deps.get_blacklist_service()
        )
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
        self.config: Optional[ZhilianConfig] = None
        # (message, current, total)
        self.progress_callback: Optional[Callable[[str, Optional[int], Optional[int]], None]] = None
        self.should_stop_callback: Optional[Callable[[], bool]] = None

        # 本次运行结果（投递成功的岗位）
        self.result_list: List[Job] = []
        self.is_limit: bool = False
        # 触发 is_limit 的是我们自己的日上限（不是站点弹窗），决定收尾文案
        self.local_quota_hit: bool = False

        # 「已投递」岗位的标题+公司集合（清洗过空白，键为 标题\u0001公司）；None = 还没加载
        self.delivered_keys: Optional[set] = None
        # 「已判定跳过」岗位的标题+公司集合（清洗过空白，键同 delivered_keys）；None = 还没加载
        self.judged_skip_keys: Optional[set] = None
        # 跨平台统一去重键（归一化的「标题\u0001公司」）：其他平台已投递/最近已见的岗位
        self.cross_seen_keys: Optional[set] = None
        # 本次运行因为「库里已投递」而跳过的卡片数
        self.already_delivered_skips: int = 0
        # 本轮提前收尾原因（静默时段 / 小时上限 / 单轮超时），供 service 收尾文案使用
        self._stop_reason: Optional[str] = None
        # 本轮开始时刻（epoch 毫秒），用于单轮最长时长的保护性检查
        self._run_start_ms: int = 0

        # 今日已投递数的本地缓存（-1 表示还没从库里读过）
        self.cached_today_count: int = -1
        # 日上限检查计数（跨关键词累加，prepare 时复位）
        self.quota_check_counter: int = 0

        # 统一风控：岗位间隔、单次上限、验证页识别、失败退避
        self.risk_guard = RiskGuard("zhilian", "智联招聘")

        # 账号级封禁（403 / 访问受限）状态，仅在本轮内有效
        self.account_blocked: bool = False
        self.account_blocked_url: str = ""
        self.account_blocked_until: int = 0

        # 每处理多少个岗位复核一次验证页
        self.verify_probe_counter: int = 0

        # 按类型缓存的黑名单（company / job），每轮 execute 开头清空
        self.black_type_cache: Dict[str, List[str]] = {}
        # 本轮本地判定配置快照（配置一轮内不变）
        self.local_filter_snapshot: Optional[Dict[str, Any]] = None

    # ==================== 状态读取接口 ====================

    def is_account_blocked(self) -> bool:
        """本次运行是否命中账号级封禁（供 JobService 决定是否记账 + 停止续跑）。"""
        return self.account_blocked

    def get_account_blocked_url(self) -> str:
        """命中封禁的页面 URL（未命中返回空串）。"""
        return self.account_blocked_url

    def get_account_blocked_until(self) -> int:
        """站点给出的解封时刻（epoch 毫秒），0 表示没读到。"""
        return self.account_blocked_until

    def is_limit_reached(self) -> bool:
        """本次任务是否因「今日投递已达上限」而结束（供 service 生成准确的结果文案）。"""
        return self.is_limit

    def is_local_quota_reached(self) -> bool:
        """结束原因是否是我们自己的日上限（而非站点弹的「今日已达上限」）。"""
        return self.is_limit and self.local_quota_hit

    def get_already_delivered_skips(self) -> int:
        """本次运行因为「库里已投递」而跳过的卡片数（收尾报告用）。"""
        return self.already_delivered_skips

    def get_stop_reason(self) -> Optional[str]:
        """本轮因保护性节奏（静默时段 / 小时上限 / 单轮超时）提前收尾的原因；没有则返回 None。"""
        return self._stop_reason

    # ==================== 账号封禁检测 ====================

    def check_account_blocked(self, scene: str) -> None:
        """复核当前页面是不是账号级拦截页；命中就置位并抛 AccountBlockedException。"""
        if self.detect_account_blocked(scene):
            raise AccountBlockedException("zhilian", self.account_blocked_url)

    def detect_account_blocked(self, scene: str) -> bool:
        """只判定并置位，不抛异常（给兜底 catch 用）。"""
        if self.account_blocked:
            return True
        if not account_block_guard.is_blocked_page("zhilian", self.page):
            return False
        url = account_block_guard.safe_url(self.page)
        self.account_blocked = True
        self.account_blocked_url = url
        self.account_blocked_until = account_block_guard.parse_restore_time(self.page)
        log.error(
            "[智联] 在【%s】命中账号级封禁（403），立即停止整轮，不再换关键词重试：%s",
            scene, account_block_guard.short_url(url),
        )
        if self.account_blocked_until > 0:
            try:
                restore_time = datetime.fromtimestamp(self.account_blocked_until / 1000.0)
                log.warning(
                    "[智联] 站点页面给出的解封时间：%s（冷却将按此设置，而非固定 8 小时）",
                    restore_time,
                )
            except Exception:
                log.warning("[智联] 站点页面给出的解封时间：%s", self.account_blocked_until)
        self.send_progress("智联账号被限制访问（403），本次任务立即停止，请勿重启重试", None, None)
        return True

    # ==================== 准备与执行 ====================

    def prepare(self) -> None:
        """准备工作：加载配置、初始化数据。"""
        # 每轮用 config 表最新值重建风控参数，下一轮自动生效
        snapshot = {}
        if self.risk_config is not None:
            try:
                snapshot = self.risk_config.snapshot()
            except Exception as e:
                log.warning("[智联] 读取风控配置失败，沿用默认风控参数: %s", e)
        # 账号级风控状态（小时投递窗口 / 降速倍率）持久化，按当前账号作用域隔离
        self.risk_guard = RiskGuard("zhilian", "智联招聘", snapshot, state_store=self._state_store())
        log.info("智联招聘准备工作开始...")
        self.result_list.clear()
        self.is_limit = False
        self.local_quota_hit = False
        self.quota_check_counter = 0
        # 复位本轮跳过计数与本地判定快照（防止同一实例跨轮复用残留旧值）
        self.already_delivered_skips = 0
        self.local_filter_snapshot = None
        self._ai_ready_cache = None
        # 封禁状态按轮复位：上一轮撞过 403，这里不清掉的话本轮第一个检查点就会直接抛
        self.account_blocked = False
        self.account_blocked_url = ""
        self.account_blocked_until = 0
        # -1 = 下一轮第一次投递时重新从库里读基数（不要沿用上一轮的值）
        self.cached_today_count = -1
        # 保护性节奏标记复位
        self._stop_reason = None
        # 已判定跳过集合：和已投递集合一样跨轮保留（本轮新判定的会补进集合）
        if self.judged_skip_keys is None:
            keys = set()
            try:
                if self.match_service is not None and hasattr(
                    self.match_service, "list_skipped_title_company_keys"
                ):
                    keys = set(self.match_service.list_skipped_title_company_keys("zhilian") or set())
            except Exception as e:
                log.debug("[智联] 加载已判定跳过岗位失败（忽略）：%s", e)
            # 2026-12-22：合并最近几天已见过的岗位（站点无"最新发布"排序，用本地已见集合做增量）
            try:
                svc = self._seen_svc()
                if svc is not None:
                    keys |= set(svc.list_recent_keys("zhilian", self.SEEN_SKIP_DAYS) or set())
            except Exception as e:
                log.debug("[智联] 加载最近已见岗位失败（忽略）：%s", e)
            self.judged_skip_keys = keys
            log.info("[智联] 已加载 %d 条已判定跳过/最近已见岗位用于去重", len(keys))
        # 2026-12-22：跨平台统一去重（其他平台已投递 + 最近已见，归一化「标题\u0001公司」）
        try:
            svc = self._seen_svc()
            self.cross_seen_keys = set(svc.list_cross_platform_keys(self.SEEN_SKIP_DAYS) or set()) if svc else set()
            log.info("[智联] 已加载 %d 条跨平台已投递/最近已见岗位用于去重", len(self.cross_seen_keys))
        except Exception as e:
            log.debug("[智联] 加载跨平台去重集合失败（忽略）：%s", e)
            self.cross_seen_keys = set()
        # 去重集合的加载：每轮一次全表查询（库里 ~1000 行，毫秒级），
        # 相对一轮几分钟的投递完全可忽略，因此不额外做跨轮缓存。
        # 注意：本轮新投出去的岗位会在 mark_delivered 里补进集合，
        # 所以「同一轮内投完又被别的关键词刷出来」也能被拦住。
        if self.delivered_keys is None:
            if self.zhilian_service is not None:
                self.delivered_keys = set(self.zhilian_service.list_delivered_title_company_keys())
            else:
                self.delivered_keys = set()
            log.info(
                "已加载 %d 条「已投递」记录用于去重（本次不再重复扫描这些岗位）",
                len(self.delivered_keys),
            )
        log.info("智联招聘准备工作完成")

    def execute(self) -> int:
        """执行投递任务。

        :return: 投递数量
        """
        log.info("智联招聘投递任务开始...")
        start_ms = int(time.time() * 1000)
        self._run_start_ms = start_ms
        self._stop_reason = None
        # 复位风控计数（单次上限 / 连续失败）
        self.risk_guard.reset()
        # 等待期间周期性做拟人动作（鼠标小幅移动），降低页面长时间静止带来的机器特征
        self.risk_guard.set_humanizer(lambda: human_mouse_move(self.page))
        # 每轮重新加载黑名单缓存（统一黑名单在「本地判定」维护，含平台历史数据）
        self.black_type_cache.clear()
        # 风控等待（退避/过验证/批次休整）期间也要打心跳，否则会被卡死看门狗误判
        self.risk_guard.set_heartbeat(
            lambda: self.playwright_manager.heartbeat("zhilian")
            if self.playwright_manager is not None else None
        )
        # 批次休整 / 等待验证期间响应停止指令
        self.risk_guard.set_stop_checker(self.should_stop)
        self.verify_probe_counter = 0

        try:
            # 遍历所有关键词进行投递；地区支持多选时，每个城市各跑一轮。
            # 每次"重新导航一次搜索页"之前都要随机停顿，第一轮除外。
            navigation_count = 0
            # 2026-12-14：搜索维度 = 关键词 × 城市 × 工作年限 × 学历 × 活跃度 × 薪资。
            # 站点筛选只认单值，把配置的每一档都当成独立维度展开，保证每一档都被真正检索到。
            # 职责拆分：
            #   * 平台配置（zhilian_config）→ 只管【搜索】，决定站点 URL 带哪些筛选参数；
            #   * 本地判定配置（local_filter_config）→ 只管【投不投】，在 matchesXxx 里判。
            # 所以展开维度取自 config。
            # 活跃度仍然不参与展开：智联搜索 URL 只有 el/we/sl，没有活跃度参数。
            city_codes = self.resolve_city_codes()
            experience_values = LocalFilterService.split(self.config.experience) if self.config else []
            degree_values = LocalFilterService.split(self.config.degree) if self.config else []
            # 2026-12-22：智联 URL 支持多选（学历 el=4,3 实测生效；经验 we 用逗号叠加），
            # 经验/学历不再拆成笛卡尔积，合并成一个多选值下发，减少搜索页导航次数（每次导航都是一次风控暴露）。
            # 2026-12-22：检索与判定解耦——组合只按「关键词 × 城市」展开；
            # 经验/学历作为多选参数一次性带上（不展开），薪资交给本地判定 / AI 过滤。
            merged_experience = [",".join(experience_values)] if experience_values else []
            merged_degree = [",".join(degree_values)] if degree_values else []
            combos = search_combos.expand(
                self.config.keywords if self.config else [],
                city_codes,
                merged_experience,
                merged_degree,
                [],
                [],
            )
            keywords = self.config.keywords if self.config is not None else None
            log.info(
                "[智联] 搜索组合展开：%d 个组合（关键词%d × 城市%d；经验%d档/学历%d档随 URL 多选下发，薪资交给本地判定）",
                len(combos),
                0 if keywords is None else len(keywords),
                len(city_codes),
                len(experience_values),
                len(degree_values),
            )
            total_combos = len(combos)
            if total_combos == 0:
                self.send_progress("未配置关键词，执行结束", None, None)
                return len(self.result_list)

            # 2026-12-22：按历史产出排序组合（高产出优先、长期零产出降权），取代固定游标轮转
            combos = self._order_combos(combos)
            run_count = min(self.MAX_COMBOS_PER_ROUND, total_combos)
            if run_count < total_combos:
                log.info(
                    "[智联] 本轮按产出排序取前 %d 个组合（全量 %d 个，其余下一轮继续）",
                    run_count, total_combos,
                )
            round_start = time.time()
            start_delivered = len(self.result_list)
            for ci in range(run_count):
                if self.should_stop() or self.is_limit:
                    self.send_progress("用户取消投递", None, None)
                    break
                if self._stop_reason:
                    break
                # 单轮预算：投递量或时长达到上限就收尾（不再固定只跑 N 个组合）
                if len(self.result_list) - start_delivered >= self.ROUND_DELIVERY_BUDGET:
                    self.send_progress(
                        "本轮已达单轮投递预算（%d 个），收尾" % self.ROUND_DELIVERY_BUDGET, None, None
                    )
                    break
                if (time.time() - round_start) * 1000 >= self.ROUND_TIME_BUDGET_MS:
                    self.send_progress("本轮已达单轮时长预算，收尾", None, None)
                    break
                # 保护性节奏：静默时段 / 滑动窗口小时上限 / 单轮最长时长
                stop_reason = self.risk_guard.check_protective_limits(self._run_start_ms)
                if stop_reason:
                    self._stop_reason = stop_reason
                    self.send_progress(stop_reason, None, None)
                    break
                combo = combos[ci]
                # 投满一批会自动休整后继续，任务不结束
                self.risk_guard.can_deliver()
                if navigation_count > 0:
                    self.risk_guard.pause_between_keywords(self.should_stop)
                    if self.should_stop() or self.is_limit:
                        break
                navigation_count += 1
                delivered_before = len(self.result_list)
                self.deliver_by_keyword(combo)
                if not self.should_stop() and not self.is_limit and not self._stop_reason:
                    self._record_combo(combo, len(self.result_list) - delivered_before)

            duration = int(time.time() * 1000) - start_ms
            timing = self.risk_guard.format_timings()
            if timing:
                log.info("[智联] 本轮耗时分布：%s", timing)
            message = "智联招聘投递完成，共投递%d个岗位，用时%s" % (
                len(self.result_list), self.format_duration(duration),
            )
            log.info(message)
            self.send_progress(message, None, None)

            if self.result_list:
                log.info("新投递公司如下:")
                for job in self.result_list:
                    log.info("%s", job)
            else:
                log.info("未投递新的岗位...")

        except AccountBlockedException as blocked:
            # 账号级封禁不是「投递出现异常」：不重试、不续跑，直接结束整轮
            log.error("智联命中账号级封禁（403），本次任务立即停止: %s", blocked)
            self.send_progress("智联账号被限制访问（403），本次任务立即停止，请勿重启重试", None, None)
        except Exception as e:
            log.error("智联招聘投递过程出现异常", exc_info=True)
            self.send_progress("投递出现异常: " + (str(e) if e is not None else ""), None, None)
        finally:
            # 收尾清理：任务结束时页面上最后一个"已向对方发送简历和打招呼语"浮层
            # 会一直挂在那里（站点不会自动关），这里在所有出口都清一次。
            self.dismiss_delivery_modal(0)

        return len(self.result_list)

    # ==================== 消息中心自动整理黑名单 ====================

    @staticmethod
    def _read_chat_session_message(item, company: str = "", job: str = "") -> str:
        """读取智联会话列表项里的最后一条消息文本，供拒绝话术判定使用。"""
        selectors = (
            ".im-session-item__last-msg",
            ".im-session-item__last-message",
            ".im-session-item__message",
            ".im-session-item__desc",
            ".im-session-item__preview",
            "[class*='last-msg']",
            "[class*='last-message']",
        )
        for sel in selectors:
            try:
                el = item.locator(sel)
                if el.count() > 0:
                    text = (el.first.text_content() or "").strip()
                    if text:
                        return text
            except Exception:
                continue
        # 页面结构变化导致找不到专用选择器时，退化为读取整条会话文本并去掉公司/岗位名
        try:
            raw = item.inner_text() or ""
            if company:
                raw = raw.replace(company, " ")
            if job:
                raw = raw.replace(job, " ")
            return re.sub(r"\s+", " ", raw).strip()
        except Exception:
            return ""

    def sync_blacklist_from_chats(self) -> int:
        """扫描智联消息中心，把 HR 明确拒绝过的公司写进黑名单。

        消息页（i.zhaopin.com/im）有平台自带的「不合适」分类标签，但平台分类
        不一定等于 HR 明确拒绝（例如岗位不匹配、长时间未回复都可能被归进去），
        因此这里和猎聘保持一致：只有会话最后一条消息命中拒绝话术才写入黑名单。

        所有异常都吞掉：拉黑失败不该让一次成功的投递变成失败。

        :return: 本次新增的黑名单公司数
        """
        if self.page is None:
            log.warning("[智联] 页面不可用，跳过消息中心扫描")
            return 0

        added = 0
        try:
            self.send_progress("正在扫描智联消息中心，自动整理黑名单…", None, None)

            self.page.goto("https://i.zhaopin.com/im", timeout=30000, wait_until="domcontentloaded")
            sleep(8)

            # 切到「不合适」分类：这是平台侧已经判定过的结论，优先使用
            switched = False
            try:
                tabs = self.page.locator(".im-side-panel-tabs__tab")
                tab_count = tabs.count()
                for i in range(tab_count):
                    text = tabs.nth(i).text_content()
                    if text is not None and text.strip() == "不合适":
                        tabs.nth(i).click()
                        sleep(4)
                        switched = True
                        break
            except Exception as e:
                log.debug("[智联] 切换「不合适」分类失败：%s", e)
            if not switched:
                log.info("[智联] 未找到「不合适」分类，跳过扫描")
                return 0

            items = self.page.locator(".im-session-item")
            count = items.count()
            if count == 0:
                log.info("[智联]「不合适」分类下没有会话")
                self.send_progress("消息中心里没有被标记为不合适的公司", None, None)
                return 0
            log.info("[智联]「不合适」分类共 %d 条会话，逐条检查是否有明确拒绝话术", count)

            existing = (
                self.blacklist_service.get_companies(PLATFORM_ZHILIAN)
                if self.blacklist_service is not None
                else set()
            )

            for i in range(count):
                try:
                    item = items.nth(i)

                    company_el = item.locator(".im-session-item__company-name")
                    if company_el.count() == 0:
                        continue
                    company = reject_phrases.clean_company_name(company_el.first.text_content())
                    if not reject_phrases.is_usable_company_name(company):
                        continue

                    job = ""
                    try:
                        job_el = item.locator(".im-session-item__job")
                        if job_el.count() > 0:
                            job = (job_el.first.text_content() or "").strip()
                    except Exception as e:
                        log.debug("[智联] 读取会话岗位名失败（不影响判定）: %s", e)

                    message = self._read_chat_session_message(item, company, job)
                    # 与猎聘对齐：只有聊天记录里出现明确拒绝话术才拉黑
                    if not reject_phrases.is_rejection(message):
                        log.debug(
                            "[智联] 会话未出现明确拒绝话术，跳过：%s（%s）最后消息：%s",
                            company, job, message,
                        )
                        continue

                    if any(
                        v is not None and (v in company or company in v)
                        for v in existing
                    ):
                        continue

                    if (
                        self.blacklist_service is not None
                        and self.blacklist_service.add(PLATFORM_ZHILIAN, TYPE_COMPANY, company)
                    ):
                        added += 1
                        log.info("[智联] 自动加入黑名单：%s（回复：%s）", company, message)
                except Exception as e:
                    log.debug("[智联] 解析第 %s 条会话失败：%s", i, e)

            msg = (
                "黑名单已更新：新增 %d 家聊天记录明确拒绝的公司" % added
                if added > 0
                else "聊天记录里没有新的明确拒绝信息，黑名单未变更"
            )
            self.send_progress(msg, None, None)

        except Exception as e:
            log.warning("[智联] 消息中心扫描失败（不影响投递结果）：%s", e)
        return added

    # ==================== 按关键词投递 ====================

    def deliver_by_keyword(self, combo: Optional[search_combos.Combo]) -> None:
        """按关键词投递（含滚动翻页）。"""
        if self.is_limit:
            return
        keyword = "" if combo is None else (combo.keyword or "")
        city_code = "" if combo is None else (combo.city or "")

        try:
            log.info("开始投递关键词: %s", keyword)
            self.send_progress("正在搜索关键词: " + keyword, None, None)

            # 页面要是被关掉了，先重建再导航：否则后面每一步都只会抛 TargetClosedError
            if not self.ensure_page_alive():
                raise RuntimeError("智联浏览器页面不可用且重建失败")

            # 直接带着关键词打开搜索结果页（新版站点是 /jobs/?jl=城市&pageMode=search&kw=关键词），
            # 比"在搜索框里打字 + 回车"稳定：站点改版后回车经常不触发跳转，页面会停在热门职位页。
            search_url = self.build_search_url(
                keyword,
                city_code,
                None if combo is None else combo.experience,
                None if combo is None else combo.degree,
                None if combo is None else combo.salary,
            )
            log.info("搜索地址: %s", search_url)
            # 换关键词/换城市会 navigate 到新页面，旧页面的弹窗会被浏览器丢弃，
            # 但同一页面内投下一个时遮罩会残留，所以切页前也清一次（防御性）。
            self.dismiss_delivery_modal(0)
            nav_start = time.time()
            self.page.goto(search_url, timeout=30000, wait_until="domcontentloaded")
            sleep(3)
            self.risk_guard.add_timing("导航", time.time() - nav_start)

            # 账号级封禁必须先于「列表没出来」的兜底逻辑判断：
            # 403 页面上当然没有岗位卡片，按旧逻辑会被当成「搜索无结果」跳过。
            self.check_account_blocked("搜索结果页")

            try:
                self.page.wait_for_selector(self.CARD_SELECTOR, state="visible", timeout=15000)
            except Exception:
                # 列表没出来有两种可能：真的没结果，或者被弹到了人机验证页。
                # 封禁是第三种：它既不是「没结果」也不是「过验证」，必须硬停。
                self.check_account_blocked("搜索结果页（列表未渲染）")
                if self.risk_guard.is_verify_page(self.page):
                    passed = self.risk_guard.wait_for_verify(
                        self.page, self.should_stop,
                        lambda msg: self.send_progress(msg, None, None),
                    )
                    if passed:
                        # 验证过了，重新加载搜索页再试一次
                        self.page.goto(search_url, timeout=30000, wait_until="domcontentloaded")
                        sleep(3)
                        # 过完验证的这次重载也可能直接落到拦截页（验证通过≠账号恢复）
                        self.check_account_blocked("验证后重载")
                        try:
                            self.page.wait_for_selector(self.CARD_SELECTOR, state="visible", timeout=15000)
                        except Exception:
                            log.warning("验证通过后仍等不到岗位列表，跳过关键词【%s】", keyword)
                            return
                    else:
                        # waitForVerify 只在用户点停止时返回 false，此时结束本次任务
                        self.send_progress("已停止等待智联安全验证，任务结束", None, None)
                        return
                else:
                    log.warning("等待岗位列表超时，跳过当前关键词（搜索无结果）")
                    return

            # 逐屏投递：新版智联是"滚动加载更多"（SSR 数据里是 pageIndex / pageSize=20 / hasMore / loadingMore），
            # 页面上并没有"下一页"按钮，所以这里滚到底触发加载，直到没有更多数据 / 达到上限 / 用户停止。
            round_no = 1
            cursor = 0  # 已处理到的卡片下标，保证每次只投新增的那一批
            # 连续多少屏颗粒无收（0 投递）。达到 MAX_IDLE_SCREENS 就提前结束该关键词。
            idle_screens = 0
            while round_no <= self.MAX_PAGES_PER_KEYWORD:
                if self.should_stop() or self.is_limit:
                    self.send_progress("用户取消投递", None, None)
                    return
                # 投满一批会自动休整后继续，任务不结束
                self.risk_guard.can_deliver()

                card_count_before = self.count_cards()
                if card_count_before <= cursor:
                    # 列表里没有待处理的新卡片，先滚一次看看能不能加载出来
                    if not self.load_more_by_scroll(card_count_before):
                        log.info("关键词【%s】已无更多岗位，共投递%d个", keyword, len(self.result_list))
                        break
                    card_count_before = self.count_cards()
                    if card_count_before <= cursor:
                        log.info("关键词【%s】滚动后仍无新岗位，结束该关键词", keyword)
                        break

                log.info(
                    "关键词【%s】第 %d 屏：处理第 [%d , %d) 条",
                    keyword, round_no, cursor, card_count_before,
                )
                self.send_progress(
                    "关键词【%s】第%d屏" % (keyword, round_no),
                    round_no, self.MAX_PAGES_PER_KEYWORD,
                )

                # 记录本屏开始前的投递数，用差值判断这一屏到底有没有产出
                delivered_before_screen = len(self.result_list)
                handled_to = self.deliver_range(keyword, cursor, card_count_before, city_code)
                if handled_to < 0:
                    # 用户停止 / 达上限 / 页面异常，直接结束该关键词
                    return

                # 连续 N 屏颗粒无收就提前收尾（见 MAX_IDLE_SCREENS）。
                delivered_this_screen = len(self.result_list) - delivered_before_screen
                if delivered_this_screen <= 0:
                    idle_screens += 1
                    if idle_screens >= self.MAX_IDLE_SCREENS:
                        log.info(
                            "关键词【%s】连续 %d 屏无投递产出，判定已挖到底，提前结束（第%d屏）",
                            keyword, idle_screens, round_no,
                        )
                        break
                else:
                    idle_screens = 0
                # 按"实际处理到哪"推进游标：卡片被列表回收时 deliverRange 会提前返回，
                # 用 cardCountBefore 会把没处理过的岗位直接跳过。
                cursor = max(cursor, handled_to)
                if handled_to < card_count_before:
                    log.info(
                        "关键词【%s】本屏只处理到第 %d 条（DOM 卡片数 %d），剩余部分靠后续滚动重新抓取",
                        keyword, handled_to, card_count_before,
                    )

                # 已到本关键词的屏数上限：直接收尾，不再滚一次。
                if round_no >= self.MAX_PAGES_PER_KEYWORD:
                    log.info("关键词【%s】已达屏数上限（%d屏），结束该关键词", keyword, self.MAX_PAGES_PER_KEYWORD)
                    break

                # 滚到底加载下一批；没加载出新卡片就说明到底了
                if not self.load_more_by_scroll(card_count_before):
                    log.info(
                        "关键词【%s】已无更多岗位（第%d屏），共投递%d个",
                        keyword, round_no, len(self.result_list),
                    )
                    break
                round_no += 1

            log.info("关键词【%s】投递完成", keyword)
        except AccountBlockedException as blocked:
            # 封禁不能被「这个关键词失败就跳过」的逻辑吞掉：换词只会继续给风控加证据
            raise blocked
        except Exception as e:
            # 页面上可能在这段时间才变成拦截页（等列表超时后才发现），
            # 异常本身只是超时 —— 兜底补一次静默判定，避免被当成「搜索无结果」跳过
            if self.detect_account_blocked("关键词异常兜底"):
                raise AccountBlockedException("zhilian", self.account_blocked_url)
            msg = "" if e is None else str(e)
            if "重建失败" in msg:
                # 进来时已经试过重建且失败，不再重复尝试
                log.error("关键词【%s】浏览器不可用，本次任务无法继续", keyword)
                raise RuntimeError(msg) from e
            if self.is_page_dead():
                # 浏览器被关掉/崩溃：重建后继续下一个关键词，否则整轮会在一张死页面上空转到结束
                log.warning("关键词【%s】投递时浏览器页面已关闭，尝试重建：%s", keyword, e)
                self.send_progress("浏览器已关闭，正在重建...", None, None)
                if not self.recover_page_if_dead():
                    log.error("关键词【%s】浏览器多次重建失败，本次任务无法继续", keyword)
                    self.send_progress("浏览器多次重建失败，本次任务结束", None, None)
                    raise RuntimeError("智联浏览器页面不可用且重建失败") from e
                log.info("关键词【%s】浏览器已重建，继续下一个关键词", keyword)
            else:
                log.error("投递关键词【%s】时出现异常", keyword, exc_info=True)

    # ==================== 卡片数量与滚动加载 ====================

    def count_cards(self) -> int:
        """统计当前列表已渲染的岗位卡片数量。"""
        try:
            return self.page.locator(self.CARD_SELECTOR).count()
        except Exception:
            return 0

    def load_more_by_scroll(self, prev_count: int) -> bool:
        """滚动到底触发"加载更多"，返回是否加载出了新卡片。

        新版智联搜索结果页是无限滚动：
        - 页面上没有任何分页器，也没有任何内部可滚动元素，滚动容器就是 window/body；
        - 真正的触发方式是 window 滚到底 + 发 wheel 事件，站点会追加一屏；
        - 因此必须用 mouse.wheel 产生真实滚动事件，只靠 evaluate 改 scrollTop 不会触发懒加载。

        :param prev_count: 滚动前的卡片数量
        :return: true 表示加载出了新卡片，可以继续投递下一屏
        """
        # 滚动加载等价于翻页，是最容易被判定为爬虫的动作之一，先随机停一下
        self.risk_guard.pause_between_pages(self.should_stop)
        for attempt in range(3):
            if self.should_stop() or self.is_limit:
                return False

            try:
                # 1) 先把 window 滚到底（容器就是 body/window，实测无内部滚动元素）
                self.page.evaluate("() => window.scrollTo(0, document.documentElement.scrollHeight)")
                sleep(1)

                # 2) 鼠标移到列表区域再发 wheel：站点靠真实滚动事件触发懒加载
                try:
                    self.page.mouse.move(600, 500)
                except Exception:
                    pass
                for _ in range(6):
                    if self.should_stop() or self.is_limit:
                        return False
                    self.page.mouse.wheel(0, 1200)
                    sleep(1)
            except Exception as e:
                log.debug("滚动加载失败: %s", e)
                return False

            # 3) 等新卡片渲染（一次加载一屏约 20 条，给足 10 秒）
            for _ in range(10):
                sleep(1)
                now = self.count_cards()
                if now != prev_count:
                    # 变少也算"列表动了"：智联会把已经滚过去的卡片节点从 DOM 回收，
                    # 只认"数量增加"会把这种重渲染误判成"没加载出新岗位"。
                    log.info("滚动后卡片数变化：%s → %s", prev_count, now)
                    # 等卡片数量稳定，避免刚渲染一半就开始点击
                    sleep(2)
                    return True
                if self.should_stop() or self.is_limit:
                    return False
            log.info("第 %d 次滚动卡片数无变化（当前 %d 条），重试", attempt + 1, self.count_cards())
        return False

    # ==================== 连续未命中放弃本屏 ====================

    def abandon_slide(self, miss_streak: List[int], to: int, keyword: str,
                      index: int, reason: str) -> bool:
        """记一次"没命中"，并判断是否该放弃当前整屏、滚动加载新的一批岗位。

        返回 to 是给 deliver_range 调用方的约定：游标直接推到本屏末尾，
        由调用方滚动加载下一批新岗位。这里返回 to 而不是 -1 是关键：
        用 -1 会被上层当成"用户停止 / 达上限 / 页面异常"，直接结束整个关键词。

        :param miss_streak: 连续未命中计数（用单元素列表当可变 int）
        :param to: 本屏结束下标（不含）
        :param keyword: 当前关键词（日志用）
        :param index: 当前卡片下标（日志用）
        :param reason: 本次未命中的原因（日志用）
        :return: true 表示已达到阈值，调用方应立即 return to
        """
        miss_streak[0] += 1
        if miss_streak[0] < self.MISS_STREAK_TO_SKIP_SLIDE:
            return False
        log.info(
            "关键词【%s】连续 %d 个岗位全部被过滤（最后一个第 %d 个，原因：%s），"
            "提前放弃本屏剩余 %d 个，滚动加载新一批",
            keyword, miss_streak[0], index, reason, max(0, to - index - 1),
        )
        self.send_progress(
            "【%s】连续 %d 个岗位未命中，跳到下一批岗位" % (keyword, miss_streak[0]),
            None, None,
        )
        return True

    # ==================== 区间投递 ====================

    def deliver_range(self, keyword: str, start: int, end: int,
                      city_code: Optional[str]) -> int:
        """投递 [start, end) 区间内的岗位卡片。

        新版站点布局：左侧是岗位卡片列表(div.job-card)，点击卡片后右侧才出现详情面板，
        面板里的"立即投递"(button.job-detail-summary__apply) 才是真正的投递入口。

        :param keyword: 当前关键词（日志用）
        :param start: 起始下标（含）
        :param end: 结束下标（不含）
        :param city_code: 本次搜索用的城市码（地域过滤只在对应城市生效）
        :return: 已处理到的下一个下标（>=0）；-1 表示用户停止 / 已达上限 / 页面级异常。
                 返回 end 表示本屏被"连续未命中"提前放弃。
        """
        try:
            if self.check_is_limit():
                # check_is_limit 内部已发了"已达上限，任务结束"的进度，这里不再重复一条
                return -1

            if start >= end:
                return start
            log.info("本轮处理岗位区间: [%d , %d)", start, end)
            # 进度打点：智联绝大多数岗位都会被黑名单/方向/学历/薪资过滤掉，
            # 每扫 SCAN_REPORT_INTERVAL 个岗位汇报一次"已扫描 x/y，投递 z"。
            scanned = 0
            delivered_this_range = 0
            # 连续"没命中"计数：被任意过滤闸跳过就 +1，投递成功就清零。
            miss_streak = [0]

            nxt = start
            for i in range(start, end):
                # 默认按"已处理"推进：continue 的分支也要算，否则游标不前进会重复处理同一批
                nxt = i + 1
                # 每张卡片打一次进度心跳：卡死看门狗靠它区分"页面慢"和"线程卡死"
                if self.playwright_manager is not None:
                    self.playwright_manager.heartbeat("zhilian")
                if self.should_stop():
                    self.send_progress("用户取消投递或已达上限", None, None)
                    return -1
                # 保护性节奏：静默时段 / 滑动窗口小时上限 / 单轮最长时长
                stop_reason = self.risk_guard.check_protective_limits(self._run_start_ms)
                if stop_reason:
                    self._stop_reason = stop_reason
                    self.send_progress(stop_reason, None, None)
                    return -1

                # 智联的列表会回收已经滚过去的卡片节点，按绝对下标取 nth(i) 时若元素不存在，
                # Playwright 会一直等到 5 秒超时才报错。先看一眼当前真实卡片数，越界直接结束本屏。
                live_cards = self.count_cards()
                if i >= live_cards:
                    log.info(
                        "卡片已不足：目标第 %d 个，当前 DOM 只有 %d 张（列表回收），结束本屏，稍后滚动再取",
                        i, live_cards,
                    )
                    return i

                job_title = ""
                company_name = ""
                try:
                    card = self.page.locator(self.CARD_SELECTOR).nth(i)

                    job_title = self.safe_get_text(card, ".job-card__title-main")
                    salary = self.safe_get_text(card, ".job-card__salary")
                    company_name = self.safe_get_text(card, ".job-card__company-name")
                    location = self.safe_get_text(card, ".job-card__location span")
                    degree = self.safe_get_text(card, "span.job-card__skill-tag >> nth=0")
                    experience = self.safe_get_text(card, "span.job-card__skill-tag >> nth=1")

                    # 黑名单：公司名或岗位名命中就跳过（不用打开详情面板，省时间）
                    if self.hit_blacklist(job_title, company_name):
                        log.info("岗位【%s】/公司【%s】命中黑名单，跳过", job_title, company_name)
                        if self.abandon_slide(miss_streak, end, keyword, i, "命中黑名单"):
                            return end
                        continue

                    # 库里已投递的去重（2026-11-29）：卡片层直接跳过，不做任何后续判定。
                    if self.is_already_delivered(job_title, company_name):
                        self.already_delivered_skips += 1
                        log.debug("岗位【%s】/公司【%s】库里已投递过，跳过", job_title, company_name)
                        if self.abandon_slide(miss_streak, end, keyword, i, "库里已投递过"):
                            return end
                        continue

                    # 已判定跳过去重（2026-12-22）：AI 判过 skip/pending 的岗位不再重复点开 + 重复调 LLM
                    if self.is_judged_skip(job_title, company_name):
                        log.debug("岗位【%s】/公司【%s】此前已判定跳过，跳过", job_title, company_name)
                        if self.abandon_slide(miss_streak, end, keyword, i, "此前已判定跳过"):
                            return end
                        continue

                    # 跨平台去重（2026-12-22）：其他平台已投递或最近已见的岗位不再重复投递
                    if self.is_cross_seen(location, job_title, company_name):
                        log.info(
                            "岗位【%s】/公司【%s】在其他平台已投递或最近已见，跳过",
                            job_title, company_name,
                        )
                        self._mark_seen(job_title, company_name, "跨平台去重", location)
                        if self.abandon_slide(miss_streak, end, keyword, i, "跨平台已投递/已见"):
                            return end
                        continue

                    # 期望城市白名单（2026-12-23）：拦截搜索结果混入的异地岗位
                    if self.config is not None and self.config.city_names:
                        location_skip = job_location.skip_reason(self.config.city_names, None, location)
                        if location_skip is not None:
                            log.info(
                                "岗位【%s】/公司【%s】%s，跳过",
                                job_title, company_name, location_skip,
                            )
                            self._mark_seen(job_title, company_name, "地域不在期望城市", location)
                            if self.abandon_slide(miss_streak, end, keyword, i, "地域不在期望城市"):
                                return end
                            continue

                    # 地域过滤（可选）：智联城市筛选只到地级市，选保定会连带雄安全部区县。
                    # areaFilterScope 限定"搜的是哪个城市才启用"。
                    if self.area_filter_active(city_code):
                        area_filter = (self.config.area_filter if self.config is not None else None) or []
                        hit = location is not None and any(
                            k is not None and k != "" and k in location for k in area_filter
                        )
                        if not hit:
                            log.info(
                                "岗位【%s】/公司【%s】地域【%s】不在指定范围%s，跳过",
                                job_title, company_name, location, area_filter,
                            )
                            self._mark_seen(job_title, company_name, "地域不在范围", location)
                            if self.abandon_slide(miss_streak, end, keyword, i, "地域不在范围"):
                                return end
                            continue

                    ai_ready = self._ai_match_ready()
                    relevance_skip = None
                    if not ai_ready:
                        # 方向闸门（2026-12-09 语义调整）：从"排除"改为"投递方向白名单"。
                        # 标题必须命中配置的方向词之一；不投的（外包/销售/某公司）交给黑名单。
                        zlf = self.lf()
                        if zlf.get("relevance") is None or zlf.get("relevance") == 1:
                            relevance_skip = job_relevance.direction_skip_reason(
                                job_title,
                                LocalFilterService.split(zlf.get("relevanceInclude")),
                            )
                        if relevance_skip is not None:
                            log.info("岗位【%s】/公司【%s】%s，跳过", job_title, company_name, relevance_skip)
                            self._mark_seen(job_title, company_name, relevance_skip, location)
                            if self.abandon_slide(miss_streak, end, keyword, i, relevance_skip):
                                return end
                            continue

                        # 学历兜底：URL 上的 el 参数站点经常不认，所以按卡片上的学历文案再筛一遍
                        if not self.matches_degree_filter(degree):
                            log.info(
                                "岗位【%s】学历【%s】不在配置范围(%s)内，已放入待投递区",
                                job_title, degree, self.config.degree if self.config is not None else None,
                            )
                            self._record_pending_with_jd(
                                card, job_title, company_name, salary, location, degree, experience,
                                "学历不符",
                            )
                            self._mark_seen(job_title, company_name, "学历不符", location)
                            if self.abandon_slide(miss_streak, end, keyword, i, "学历不符"):
                                return end
                            continue

                        # 工作年限：按卡片上的年限文案本地判断
                        if not self.matches_experience_filter(experience):
                            log.info(
                                "岗位【%s】工作年限【%s】不在配置范围(%s)内，已放入待投递区",
                                job_title, experience, self.config.experience if self.config is not None else None,
                            )
                            self._record_pending_with_jd(
                                card, job_title, company_name, salary, location, degree, experience,
                                "工作年限不符",
                            )
                            self._mark_seen(job_title, company_name, "工作年限不符", location)
                            if self.abandon_slide(miss_streak, end, keyword, i, "工作年限不符"):
                                return end
                            continue

                        # 薪资范围：平台页的薪资只负责搜索；这里按「本地判定」的投递薪资做最终判定
                        if not self.matches_salary_filter(salary):
                            log.info(
                                "岗位【%s】薪资【%s】不在投递期望 %s - %sk 内，已放入待投递区",
                                job_title, salary, self.lf().get("salaryMin"), self.lf().get("salaryMax"),
                            )
                            self._record_pending_with_jd(
                                card, job_title, company_name, salary, location, degree, experience,
                                "薪资不符",
                            )
                            self._mark_seen(job_title, company_name, "薪资不符", location)
                            if self.abandon_slide(miss_streak, end, keyword, i, "薪资不符"):
                                return end
                            continue

                    # 上一轮可能还有残留遮罩，先清掉再点，否则 click 会被拦截。
                    # 传 0：这里只是清残留，不等它新弹出来
                    self.dismiss_delivery_modal(0)

                    # 风控闸门：批次休整仍在扫描卡片前触发；但"岗位间隔等待"挪到确认投递前，
                    # 被 AI / 本地规则跳过的岗位不再白等 8~16 秒（2026-12-22）。
                    self.risk_guard.can_deliver()
                    # 保留一个短随机停顿，避免连续快速点开详情触发操作频率检测
                    sleep(random.uniform(1.0, 2.0))

                    # 点开卡片，右侧异步加载详情面板。
                    # 超时收窄到 5 秒，失败时先清一次遮罩再重试一次，只有两次都失败才跳过这个岗位。
                    card_clicked = False
                    for attempt in range(2):
                        if card_clicked:
                            break
                        try:
                            card.click(timeout=5000)
                            card_clicked = True
                        except Exception as click_err:
                            if attempt == 0:
                                log.debug("卡片点击被拦截，清理浮层后重试：%s", self.first_line(str(click_err)))
                                self.dismiss_delivery_modal(0)
                                sleep(1)
                            else:
                                raise
                    sleep(2)

                    apply_btn = self.page.locator("button.job-detail-summary__apply").first
                    if apply_btn.count() == 0:
                        log.info("岗位【%s】未找到立即投递按钮，跳过", job_title)
                        self._mark_seen(job_title, company_name, "无投递按钮", location)
                        if self.abandon_slide(miss_streak, end, keyword, i, "无投递按钮"):
                            return end
                        continue

                    btn_text = ""
                    try:
                        btn_text = apply_btn.inner_text()
                    except Exception:
                        pass
                    if btn_text is not None and ("已投递" in btn_text or "继续沟通" in btn_text):
                        log.info("岗位【%s】已投递过，跳过", job_title)
                        self._mark_seen(job_title, company_name, "已投递过", location)
                        if self.abandon_slide(miss_streak, end, keyword, i, "已投递过"):
                            return end
                        continue

                    # 提取详情链接与 jobId（AI 匹配与后续入库共用）
                    job_link = None
                    try:
                        job_link = self.page.locator("a[href*='jobdetail/']").first.get_attribute("href")
                    except Exception:
                        pass
                    job_id = self.extract_job_id_from_link(job_link)

                    # AI 匹配：读取 JD 正文与简历做语义匹配
                    if ai_ready:
                        jd_text = self.read_job_description()
                        match_url = job_link or ""
                        if match_url.startswith("//"):
                            match_url = "https:" + match_url
                        elif match_url.startswith("/"):
                            match_url = "https://www.zhaopin.com" + match_url
                        match_job = {
                            "jobKey": job_id or f"{company_name}|{job_title}",
                            "jobTitle": job_title,
                            "companyName": company_name,
                            "salary": salary,
                            "location": location,
                            "experience": experience,
                            "degree": degree,
                            "jobUrl": match_url,
                            "jdText": jd_text,
                            # 发布者块（姓名/职位/活跃文案）用于 AI 判定时命中统一黑名单里的 HR 黑名单
                            "recruiter": self.read_publisher_activity(),
                        }
                        match_result = self._evaluate_ai_match(match_job)
                        decision = match_result.get("decision")
                        if decision in ("pending", "skip"):
                            # 记入本轮已判定集合：同一岗位在后续关键词/城市结果里不再重复评估
                            self.remember_judged(job_title, company_name, location)
                            log.info(
                                "[智联] AI匹配%s（综合 %.1f 分）| 岗位【%s】/公司【%s】",
                                "进入待投递区" if decision == "pending" else "跳过",
                                float(match_result.get("finalScore") or 0.0),
                                job_title, company_name,
                            )
                            if self.abandon_slide(miss_streak, end, keyword, i,
                                                  "AI待投递" if decision == "pending" else "AI匹配不足"):
                                return end
                            continue
                        if decision == "fallback":
                            # AI 降级：使用原本地规则兜底
                            legacy_skip = None
                            zlf = self.lf()
                            if zlf.get("relevance") is None or zlf.get("relevance") == 1:
                                legacy_skip = job_relevance.direction_skip_reason(
                                    job_title, LocalFilterService.split(zlf.get("relevanceInclude")))
                            if legacy_skip is None and not self.matches_degree_filter(degree):
                                legacy_skip = "学历不符"
                            if legacy_skip is None and not self.matches_experience_filter(experience):
                                legacy_skip = "工作年限不符"
                            if legacy_skip is None and not self.matches_salary_filter(salary):
                                legacy_skip = "薪资不符"
                            if legacy_skip is None:
                                cfg_activity = self.lf().get("activity")
                                if cfg_activity is not None and str(cfg_activity).strip() != "":
                                    if not self.matches_activity_filter(self.read_publisher_activity()):
                                        legacy_skip = "活跃度不达标"
                            if legacy_skip is not None:
                                if "投递方向" in legacy_skip:
                                    log.info("岗位【%s】/公司【%s】%s，跳过", job_title, company_name, legacy_skip)
                                else:
                                    log.info("岗位【%s】/公司【%s】%s，已放入待投递区", job_title, company_name, legacy_skip)
                                    self._record_pending_skip(
                                        job_title, company_name, salary, location, degree, experience,
                                        legacy_skip, job_link=job_link, job_id=job_id,
                                        jd_text=jd_text if "jd_text" in locals() else "",
                                    )
                                self._mark_seen(job_title, company_name, legacy_skip, location)
                                if self.abandon_slide(miss_streak, end, keyword, i, legacy_skip):
                                    return end
                                continue
                        elif decision == "auto_apply":
                            log.info(
                                "[智联] AI匹配通过，自动投递（综合 %.1f 分）| 岗位【%s】/公司【%s】",
                                float(match_result.get("finalScore") or 0.0), job_title, company_name,
                            )

                    # 活跃度筛选（仅 AI 未就绪时走本地规则）：只有打开详情面板才能看到发布者的活跃状态
                    cfg_activity = self.lf().get("activity")
                    if not ai_ready and cfg_activity is not None and str(cfg_activity).strip() != "":
                        activity_text = self.read_publisher_activity()
                        if not self.matches_activity_filter(activity_text):
                            log.info(
                                "岗位【%s】发布者不满足活跃度要求(%s)，活跃信号【%s】，已放入待投递区",
                                job_title, cfg_activity, activity_text,
                            )
                            try:
                                activity_jd = self.read_job_description() or ""
                            except Exception:
                                activity_jd = ""
                            self._record_pending_skip(
                                job_title, company_name, salary, location, degree, experience,
                                "活跃度不达标", job_link=job_link, job_id=job_id,
                                jd_text=activity_jd,
                            )
                            self._mark_seen(job_title, company_name, "活跃度不达标", location)
                            if self.abandon_slide(miss_streak, end, keyword, i, "活跃度不达标"):
                                return end
                            continue

                    self.collect_job(
                        job_id, job_title, job_link, salary, location,
                        experience, degree, company_name,
                    )

                    # 确认要投递：在点击"立即投递"前按风控节奏等待（投递动作之间保持随机间隔）
                    self.risk_guard.pause_between_jobs(self.should_stop)
                    if self.should_stop():
                        self.send_progress("用户取消投递", None, None)
                        return -1

                    deliver_start = time.time()
                    apply_btn.click(timeout=15000)
                    sleep(2)

                    # 投递后智联会弹"打招呼/投递成功"浮层，遮罩会拦截后续点击，必须关掉。
                    # 传 3：站点弹层有 1~3 秒延迟，给足等待时间再判。
                    self.dismiss_delivery_modal(3)

                    if self.check_is_limit():
                        self.risk_guard.add_timing("投递", time.time() - deliver_start)
                        self.send_progress("用户取消投递或已达上限", None, None)
                        return -1

                    self.mark_delivered(job_id, job_title, company_name, salary, experience, degree, location)
                    self.risk_guard.add_timing("投递", time.time() - deliver_start)
                    self.risk_guard.on_delivered()
                    delivered_this_range += 1
                    # 投递成功 = 这一屏是有产出的，连续未命中归零，继续老老实实扫剩下的卡片
                    miss_streak[0] = 0
                except AccountBlockedException:
                    # 封禁不是「这个岗位没投成」：继续下一个岗位就是在给风控加证据
                    raise
                except Exception as click_ex:
                    # 注意：这里不计入 missStreak。抛异常代表"命中了对口岗位但投递过程失败"，
                    # 不该因为投递失败就判定"这屏没货"而放弃。
                    log.warning("岗位【%s】投递失败，继续下一个: %s", job_title, click_ex)
                    # 连续失败达到阈值会退避一段时间：连着失败通常说明已经被限流
                    self.risk_guard.on_failure(self.should_stop)

                # 扫描进度汇报：保证"看着像在动"，避免用户以为卡住而手动点停止。
                scanned += 1
                if scanned >= self.SCAN_REPORT_INTERVAL:
                    scanned = 0
                    self.send_progress(
                        "已扫描 %d/%d 个岗位，本轮投递 %d 个"
                        % (i + 1 - start, end - start, delivered_this_range),
                        None, None,
                    )

                # 每隔几个岗位复核一次是否被弹到验证页（读正文有 1.5 秒开销，不逐岗做）
                self.verify_probe_counter += 1
                if self.verify_probe_counter >= self.VERIFY_PROBE_INTERVAL:
                    self.verify_probe_counter = 0
                    # 先分封禁（硬停）再分验证页（等人工）：403 用「等验证」去处理会一直空转
                    self.check_account_blocked("岗位列表")
                    if self.risk_guard.is_verify_page(self.page):
                        passed = self.risk_guard.wait_for_verify(
                            self.page, self.should_stop,
                            lambda msg: self.send_progress(msg, None, None),
                        )
                        if not passed:
                            self.send_progress("智联触发安全验证，任务已停止", None, None)
                            return -1
            # 本屏收尾也报一次，让"整屏扫完投了几个"有明确结论
            if end > start:
                self.send_progress(
                    "本屏扫描完成：%d 个岗位，投递 %d 个" % (end - start, delivered_this_range),
                    None, None,
                )

            return nxt
        except AccountBlockedException:
            # 透传给 execute()：这条不能被下面的「保存页面并返回 -1」吞掉
            raise
        except Exception as e:
            # 同上的兜底：投递过程中页面被换成拦截页时，异常只是一次点击超时，
            # 不补判定就会被记成「本屏失败，滚下一屏」继续发请求
            if self.detect_account_blocked("投递异常兜底"):
                raise AccountBlockedException("zhilian", self.account_blocked_url)
            log.error("投递当前页面失败", exc_info=True)
            try:
                self.save_current_page_html()
                log.info("已保存当前页面到 page.html 以便排查")
            except Exception as save_ex:
                log.warning("保存当前页面HTML失败: %s", save_ex)
            return -1

    # ==================== 今日上限检测 ====================

    def check_is_limit(self) -> bool:
        """检测"今日投递已达上限"提示；命中即主动退出投递任务。"""
        try:
            sleep(1)
            boxes = self.page.locator("[class*='a-job-apply-workflow']")
            n = boxes.count()
            for i in range(n):
                if self.should_stop():
                    return False
                text = ""
                try:
                    text = boxes.nth(i).text_content()
                except Exception:
                    pass
                if text is not None and self.is_daily_limit_hint(text):
                    log.info("今日投递已达上限，主动退出投递任务")
                    self.send_progress("智联提示今日投递已达上限，任务结束（等配额恢复后再启动）", None, None)
                    self.is_limit = True
                    return True
            return False
        except Exception:
            return False

    def is_daily_limit_hint(self, text: Optional[str]) -> bool:
        """判断某段文案是不是"今日投递已达上限"提示。"""
        if text is None:
            return False
        s = text.strip()
        if s == "" or len(s) > 100:
            return False
        quota_word = "上限" in s or "已满" in s or "用完" in s
        if not quota_word:
            return False
        return (
            "今日" in s or "今天" in s or "明天" in s
            or "投递" in s or "沟通" in s or "打招呼" in s
        )

    # ==================== 城市与搜索 URL ====================

    def resolve_city_codes(self) -> List[str]:
        """解析配置里的城市码，支持多选（逗号分隔）。

        "0" / 空 = 不限：只跑一轮全国，不做城市循环——否则会拿 "0" 和真实城市各跑一遍。
        """
        codes: List[str] = []
        raw = self.config.city_code if self.config is not None else None
        if raw is not None:
            for part in str(raw).split(","):
                v = part.strip()
                if v != "" and v not in codes:
                    codes.append(v)
        if not codes or UNLIMITED_CODE in codes:
            return [UNLIMITED_CODE]
        return codes

    def build_search_url(self, keyword: Optional[str], city_code: Optional[str],
                         experience: Optional[str], degree: Optional[str],
                         salary: Optional[str]) -> str:
        """构建新版搜索页地址：https://www.zhaopin.com/jobs/?jl=城市码&pageMode=search&kw=关键词。

        薪资前置检索（2026-12-14）：智联新版搜索页不认 salary=12000,20000，
        真正的参数是 sl=min,max（单位元/月），见 append_salary_filter。
        站点筛选只负责收窄结果集，是否投递仍由本地判定的期望薪资最终判定。
        """
        parts: List[str] = ["https://www.zhaopin.com/jobs/?jl="]
        parts.append("" if city_code is None else str(city_code))
        parts.append("&pageMode=search&kw=")
        kw = "" if keyword is None else str(keyword)
        try:
            parts.append(urllib.parse.quote_plus(kw, encoding="utf-8"))
        except Exception:
            parts.append(kw)
        # 薪资前置检索：当前组合的单个薪资档位，只负责收窄站点结果集
        self.append_salary_filter(parts, salary)
        # 2026-12-09：组合展开后每个维度只有一个值，把这一档一并下发给站点。
        self.append_filter(parts, "el", self.DEGREE_CODES, degree)
        self.append_filter(parts, "we", self.EXPERIENCE_CODES, experience)
        return "".join(parts)

    def append_salary_filter(self, url: List[str], raw: Optional[str]) -> None:
        """薪资前置检索（2026-12-14）。

        智联新版搜索页的薪资参数是 sl=min,max，取值与页面「薪资」下拉的档位代码一致，
        单位元/月；传 salary=12000,20000 会被站点忽略。
        配置里也兼容 12000,20000 这类自定义区间；空、「不限」、「0」或无法解析时不带该参数。
        只负责搜索收窄，不决定投递。
        """
        if raw is None:
            return
        v = raw.strip().replace("，", ",").replace(" ", "")
        if v == "" or v == "不限" or v == "0":
            return
        parts = re.split(r"[,~\-]", v)
        if len(parts) < 2:
            return
        lo_str = re.sub(r"[^0-9]", "", parts[0])
        hi_str = re.sub(r"[^0-9]", "", parts[1])
        if lo_str == "" or hi_str == "":
            return
        try:
            lo = int(lo_str)
            hi = int(hi_str)
            # 「不限」档位代码（0000,9999999）等价于不筛，不必多带一个参数
            if hi <= 0 or (lo == 0 and hi >= 9_999_999):
                return
            if lo > hi:
                lo, hi = hi, lo
                lo_str = str(lo)
                hi_str = str(hi)
            # 保留平台档位的原始写法（如 0000,4000），站点会自行归一化
            url.append("&sl=" + lo_str + "," + hi_str)
        except ValueError:
            log.warning("智联薪资范围【%s】无法解析，本次不带薪资筛选（本地仍会判）", raw)

    def append_filter(self, url: List[str], param: str, codes: Dict[str, str],
                      value: Optional[str]) -> None:
        """把某个筛选项拼到 URL 上。"不限"/空/未识别的值一律忽略。"""
        if value is None or value.strip() == "":
            return
        # 支持多选：配置里存 "本科,硕士"，智联的 URL 也是逗号分隔（实测 el=4,3 生效）
        picked: List[str] = []
        for part in value.split(","):
            v = part.strip()
            # 「不限」是前端显式选项，表示不加这个筛选条件，静默忽略（不当成未知值告警）
            if v == "" or v == "不限":
                continue
            code = codes.get(v)
            if code is None:
                log.warning("智联筛选项【%s】不在已知取值里，忽略该条件", v)
                continue
            picked.append(code)
        if not picked:
            return
        url.append("&" + param + "=" + ",".join(picked))

    # ==================== 详情面板读取 ====================

    def read_publisher_activity(self) -> str:
        """读取当前详情面板里"职位发布者"的活跃信号。

        实测样本（2026-11，多个岗位）：
          职位发布者 李红艳 在线 今日回复50+次 HR · xxx
          职位发布者 唐奕竹 在线 今日活跃 人事经理 · xxx
        对应 DOM：
          .job-detail-publisher__online        → "在线"
          .job-detail-publisher__activity-tag  → "今日活跃" / "今日回复50+次"
        注意不要读整个面板，否则会混入"今日发布"（发布时间，不是活跃度）。

        2026-12-04 重写：改为读整个发布者块，拿到一块文本后交给 matches_activity_filter
        按"在线/活跃"关键词判断；只有在发布者块读不到时才退回原来的精确节点。

        :return: 拼接后的活跃信号文本；读不到返回空串（调用方会放行，避免误杀）
        """
        sb: List[str] = []
        # 首选：整个发布者块，一次拿到所有在线/活跃文案，站点怎么改文案都不漏
        try:
            block = self.page.locator(".job-detail-publisher").first
            if block.count() > 0:
                t = self.safe_text(block)
                if t != "":
                    sb.append(t)
        except Exception:
            pass
        # 兜底：发布者块没读到时，退回原来的精确节点逐个读
        if len(sb) == 0:
            fallback_selectors = [
                ".job-detail-publisher__online",
                ".job-detail-publisher__activity-tag",
            ]
            for selector in fallback_selectors:
                try:
                    nodes = self.page.locator(selector)
                    n = nodes.count()
                    for i in range(n):
                        t = self.safe_text(nodes.nth(i))
                        if t != "" and t not in "".join(sb):
                            if len(sb) > 0:
                                sb.append(" ")
                            sb.append(t)
                except Exception:
                    pass
        return "".join(sb)

    def read_job_description(self) -> str:
        """读取详情面板里的职位描述正文（AI 匹配用）。"""
        return self.read_job_description_from(self.page)

    @staticmethod
    def read_job_description_from(page: Optional[Page]) -> str:
        """按 JD_CONTENT_SELECTORS 顺序取第一个非空文本；首选节点最多等 3 秒。"""
        if page is None:
            return ""
        try:
            page.wait_for_selector(
                ZhiLian.JD_CONTENT_SELECTORS[0], state="visible", timeout=3000,
            )
        except Exception:
            # 3 秒内没等到首选节点，仍按候选顺序各试一次（可能命中兼容布局）
            pass
        for selector in ZhiLian.JD_CONTENT_SELECTORS:
            try:
                text = ZhiLian.safe_text(page.locator(selector).first)
                if text != "":
                    return text
            except Exception:
                pass
        return ""

    @staticmethod
    def safe_text(locator: Optional[Locator]) -> str:
        """元素文本，失败返回空串（空白压缩成单空格）。"""
        try:
            if locator is None or locator.count() == 0:
                return ""
            t = locator.inner_text()
            if t is None:
                return ""
            return re.sub(r"\s+", " ", t).strip()
        except Exception:
            return ""

    # ==================== 活跃度筛选 ====================

    def matches_activity_filter(self, activity_text: Optional[str]) -> bool:
        """发布者活跃度筛选：新版页面没有 URL 参数，只能在打开详情面板后读文案判断。

        读不到文案时一律放行，避免误杀。
        """
        want = self.lf().get("activity")
        if want is None or str(want).strip() == "" or activity_text is None or activity_text == "":
            return True
        # 活跃度没有"岗位标注不限"这种文案，勾「不限」等价于不限制（与经验/学历语义不同）
        if "不限" in str(want):
            return True
        # 多选：命中任意一个即可
        for part in str(want).split(","):
            t = part.strip()
            if t != "" and self.match_one_activity(t, activity_text):
                return True
        return False

    def match_one_activity(self, want: str, activity_text: str) -> bool:
        """单个活跃度条件是否命中。

        activityText 来自 read_publisher_activity()，只包含发布者的真实活跃信号，
        例如："在线 今日活跃"、"在线 今日回复50+次"、"在线 6分钟前回复 今日回复50+次"。

        2026-12-04 重写：把文案解析成新鲜度等级，按档位比较；兼容三平台并集选项文案。
        """
        w = str(want or "")
        if "不限" in w:
            return True
        if "在线" in w or "刚刚" in w:
            return activity_freshness.within(activity_text, activity_freshness.ONLINE)
        if "一天" in w or "一日" in w or "今日" in w or "今天" in w:
            return activity_freshness.within(activity_text, activity_freshness.TODAY)
        if "三天" in w or "三日" in w or "3日" in w:
            return activity_freshness.within(activity_text, activity_freshness.THREE_DAYS)
        if "一周" in w or "本周" in w or "周" in w or "7日" in w:
            return activity_freshness.within(activity_text, activity_freshness.WEEK)
        if "一个月" in w or "本月" in w or "30日" in w or "月" in w:
            return activity_freshness.within(activity_text, activity_freshness.STALE)
        # 未识别的档位：放行，避免误杀
        return True

    # ==================== 投递浮层处理 ====================

    def dismiss_delivery_modal(self, wait_seconds_for_appear: int) -> None:
        """关闭投递后弹出的浮层（"已向对方发送简历和打招呼语"）。

        不关掉的话，遮罩 .deliver-greeting-modal__mask 会拦截后续所有点击。

        两个关键点：
        1. DOM 里弹窗常驻，只靠 style="display:none" 隐藏，必须判可见性；
        2. 站点每次投递都新建一个 Vue 弹窗实例，页面上会累积多个实例，
           必须遍历所有实例判断，最后用 JS 强制隐藏所有实例（硬兜底）。

        :param wait_seconds_for_appear: 最多等几秒让浮层出现（投递刚结束时传 >0，
                                       投递前清残留时传 0）
        """
        # 页面已关闭时不要往下走：evaluate / click 都会抛 TargetClosedError
        if self.page is None or self.page.is_closed():
            return
        try:
            # 先给站点一点时间把浮层弹出来（投递刚完成时它常晚 1~3 秒才渲染）
            if wait_seconds_for_appear > 0:
                for _ in range(wait_seconds_for_appear):
                    if self.is_delivery_modal_visible():
                        break
                    sleep(1)

            if not self.is_delivery_modal_visible():
                # 确实没有可见浮层：仍然做一次压制（清掉可能存在的透明残留），然后返回
                self.suppress_delivery_modal()
                return

            modal_text = ""
            try:
                modal_text = re.sub(
                    r"\s+", " ", self.page.locator("div.deliver-greeting-modal").last.inner_text() or "",
                )
            except Exception:
                pass
            log.info("检测到投递浮层：%s", modal_text[:80] if len(modal_text) > 80 else modal_text)

            # 正常关闭：「留在此页」= 留在搜索结果页继续投下一个，正是我们要的行为。
            # 用 :visible 限定 + 遍历所有实例，避免点到已隐藏的旧实例。
            close_selectors = [
                "button.deliver-greeting-modal__close:visible",
                ".deliver-greeting-modal__close:visible",
                ".deliver-greeting-modal__btn--secondary:visible",  # "留在此页"
                "button:has-text('留在此页'):visible",
            ]
            for sel in close_selectors:
                if not self.is_delivery_modal_visible():
                    break
                try:
                    b = self.page.locator(sel).last
                    if b.count() > 0 and b.is_visible():
                        b.click(timeout=3000)
                        sleep(1)
                except Exception:
                    pass

            # ESC 兜底（有些实例的关闭按钮被遮挡时，ESC 仍能触发组件自身的 close）
            if self.is_delivery_modal_visible():
                try:
                    self.page.keyboard.press("Escape")
                    sleep(1)
                except Exception:
                    pass

            # 硬兜底：JS 强制隐藏所有实例。到这一步无论前两步行不行，遮罩都不会再拦点击。
            self.suppress_delivery_modal()

            if self.is_delivery_modal_visible():
                log.warning("投递浮层视图仍未消失，已强制屏蔽其指针事件（不会影响后续投递）")
        except Exception as e:
            log.debug("关闭投递浮层失败: %s", e)
            # 兜底也不能漏：即使上面抛异常，也要保证遮罩不拦点击
            self.suppress_delivery_modal()

    def is_delivery_modal_visible(self) -> bool:
        """投递浮层是否真的显示着（遍历所有实例，不只看第一个）。"""
        if self.page is None or self.page.is_closed():
            return False
        try:
            r = self.page.evaluate(
                "() => {\n"
                "  const nodes = document.querySelectorAll('.deliver-greeting-modal, .deliver-greeting-modal__mask');\n"
                "  for (const el of nodes) {\n"
                "    const s = window.getComputedStyle(el);\n"
                "    if (s.display === 'none' || s.visibility === 'hidden' || s.opacity === '0') continue;\n"
                "    const rect = el.getBoundingClientRect();\n"
                "    if (rect.width > 0 && rect.height > 0) return true;\n"
                "  }\n"
                "  return false;\n"
                "}"
            )
            return bool(r)
        except Exception:
            return False

    def suppress_delivery_modal(self) -> None:
        """强制屏蔽所有投递浮层实例（硬兜底）。

        把所有实例（含遮罩）的 display 与 pointer-events 压成 none，
        用 important 覆盖站点自己的内联样式优先级。
        """
        if self.page is None or self.page.is_closed():
            return
        try:
            self.page.evaluate(
                "() => {\n"
                "  const nodes = document.querySelectorAll('.deliver-greeting-modal, .deliver-greeting-modal__mask');\n"
                "  for (const el of nodes) {\n"
                "    el.style.setProperty('display', 'none', 'important');\n"
                "    el.style.setProperty('pointer-events', 'none', 'important');\n"
                "  }\n"
                "}"
            )
        except Exception as e:
            log.debug("压制投递浮层失败: %s", e)

    # ==================== 黑名单与本地判定配置 ====================

    def hit_blacklist(self, job_title: Optional[str], company_name: Optional[str]) -> bool:
        """黑名单命中判断：岗位名或公司名包含任一关键词即命中（忽略大小写）。"""
        # 2026-12-09 修：按类型分开匹配 —— 公司类只比公司名，岗位类只比岗位名。
        t = (job_title or "").lower()
        c = (company_name or "").lower()
        for kw in self.black_by_type(TYPE_COMPANY):
            if kw != "" and c != "" and kw.lower() in c:
                return True
        for kw in self.black_by_type(TYPE_JOB):
            if kw != "" and t != "" and kw.lower() in t:
                return True
        return False

    def black_by_type(self, type_: str) -> List[str]:
        """按类型取黑名单（带缓存，每轮 execute 开头清空）。"""
        cached = self.black_type_cache.get(type_)
        if cached is not None:
            return cached
        merged: List[str] = []
        seen = set()
        try:
            if self.blacklist_service is not None:
                for value in self.blacklist_service.get_values(PLATFORM_ZHILIAN, type_):
                    if value is not None and value not in seen:
                        seen.add(value)
                        merged.append(value)
        except Exception as e:
            log.warning("[智联] 读取黑名单(%s)失败：%s", type_, e)
        # 旧 config.blacklist 当公司类处理
        if type_ == TYPE_COMPANY and self.config is not None and self.config.blacklist:
            for kw in self.config.blacklist:
                if kw is not None and str(kw).strip() != "":
                    v = str(kw).strip()
                    if v not in seen:
                        seen.add(v)
                        merged.append(v)
        self.black_type_cache[type_] = merged
        return merged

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
            return self.match_service.evaluate("zhilian", job_data)
        except Exception as exc:
            log.warning("[智联] AI匹配评估失败，降级本地规则：%s", exc)
            return {"decision": "fallback", "fallbackReason": str(exc)}
        finally:
            rg = getattr(self, "risk_guard", None)
            if rg is not None:
                rg.add_timing("AI匹配", time.time() - started)

    def lf(self) -> Dict[str, Any]:
        """本轮配置快照（2026-12-09）。

        配置一轮内不变，缓存到实例字段即可；未注入时返回空配置，等价"全部不限"。
        """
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

    def matches_degree_filter(self, job_degree: Optional[str]) -> bool:
        """学历匹配：配置为空/不限 → 全放行；岗位未写学历或写"不限" → 放行。

        2026-12-09：统一走 LocalFilterMatcher —— 学历按"等级相等"判定。
        """
        return local_filter_matcher.match_degree(
            LocalFilterService.split(self.lf().get("degree")), job_degree,
        )

    def matches_experience_filter(self, job_experience: Optional[str]) -> bool:
        """工作年限匹配（2026-12-04）：按区间交集判断，与猎聘 matchYears 口径一致。"""
        return local_filter_matcher.match_experience(
            LocalFilterService.split(self.lf().get("experience")), job_experience,
        )

    def matches_salary_filter(self, salary_text: Optional[str]) -> bool:
        """薪资是否在可接受范围内（统一在 k/月 口径下做区间交集，与猎聘、Boss 统一）。"""
        return local_filter_matcher.match_salary(
            self.lf().get("salaryMin"), self.lf().get("salaryMax"), salary_text,
        )

    # ==================== 采集与投递落库 ====================

    def collect_job(self, job_id: Optional[str], job_title: Optional[str],
                    job_link: Optional[str], salary: Optional[str],
                    location: Optional[str], experience: Optional[str],
                    degree: Optional[str], company_name: Optional[str]) -> None:
        """采集岗位入库（同一 jobId 只入库一次）。"""
        try:
            jid = (job_id or "").strip()
            jtitle = (job_title or "").strip()
            if jid == "" or jtitle == "":
                log.debug("岗位缺少jobId或标题，跳过采集：title=%s，company=%s", jtitle, company_name)
                return
            if self.zhilian_service.exists_by_job_id(jid):
                log.info("jobId已存在，跳过采集：jobId=%s，title=%s", jid, jtitle)
                return
            entity: Dict[str, Any] = {
                "jobId": jid,
                "jobTitle": jtitle,
                "jobLink": job_link,
                "salary": salary,
                "location": location,
                "experience": experience,
                "degree": degree,
                "companyName": company_name,
                "deliveryStatus": "未投递",
            }
            self.zhilian_service.insert_job(entity)
            log.info("已保存岗位数据：jobId=%s，title=%s，company=%s", jid, jtitle, company_name)
        except Exception as ex:
            log.warning("保存岗位数据失败: %s", ex)

    def is_already_delivered(self, job_title: Optional[str],
                             company_name: Optional[str]) -> bool:
        """卡片层判断「这个岗位库里已投递过」。

        键必须与 ZhilianService.list_delivered_title_company_keys() 生成的完全一致：
        标题 + \\u0001 + 公司，且两边都去掉所有空白字符。
        拿不到标题或公司时返回 false（宁可多扫一遍，也不要把没投过的岗位误判成已投）。
        """
        if not self.delivered_keys:
            return False
        t = re.sub(r"\s+", "", job_title or "")
        c = re.sub(r"\s+", "", company_name or "")
        if t == "" or c == "":
            return False
        return (t + "\u0001" + c) in self.delivered_keys

    def is_judged_skip(self, job_title: Optional[str], company_name: Optional[str]) -> bool:
        """卡片层判断「这个岗位此前已被 AI 判定跳过/待定」。

        与 delivered_keys 使用相同的 标题\\u0001公司 键（去空白后）。
        """
        keys = getattr(self, "judged_skip_keys", None)
        if not keys:
            return False
        t = re.sub(r"\s+", "", job_title or "")
        c = re.sub(r"\s+", "", company_name or "")
        if t == "" or c == "":
            return False
        return (t + "\u0001" + c) in keys

    def is_cross_seen(
        self, city: Optional[str], job_title: Optional[str], company_name: Optional[str]
    ) -> bool:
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

    def _card_job_link(self, card: Any) -> str:
        """尽量从卡片 DOM 取岗位详情链接（本地判定过滤时还没点开详情面板）。"""
        for sel in ("a[href*='jobdetail/']", "a[href*='job_detail']", "a"):
            try:
                href = card.locator(sel).first.get_attribute("href")
                if href:
                    return str(href)
            except Exception:
                continue
        return ""

    def _open_card_for_pending(self, card: Any, job_title: str):
        """本地判定过滤时点开卡片加载详情面板，返回 (jd_text, job_link, job_id)。"""
        if card is None or self.page is None or self.page.is_closed():
            return "", "", None
        try:
            if self.should_stop():
                return "", "", None
            self.dismiss_delivery_modal(0)
            clicked = False
            for attempt in range(2):
                try:
                    card.click(timeout=5000)
                    clicked = True
                    break
                except Exception:
                    if attempt == 0:
                        self.dismiss_delivery_modal(0)
                        sleep(1)
            if not clicked:
                return "", "", None
            sleep(2)
            link = ""
            try:
                link = self.page.locator("a[href*='jobdetail/']").first.get_attribute("href") or ""
            except Exception:
                link = ""
            if link.startswith("//"):
                link = "https:" + link
            elif link.startswith("/"):
                link = "https://www.zhaopin.com" + link
            jid = None
            if link:
                try:
                    jid = self.extract_job_id_from_link(link)
                except Exception:
                    jid = None
            jd_text = ""
            try:
                jd_text = self.read_job_description() or ""
            except Exception:
                jd_text = ""
            return jd_text, link, jid
        except Exception as exc:
            log.debug("[智联] 待投递读取JD失败（忽略）：%s", exc)
            return "", "", None

    def _record_pending_with_jd(
        self, card: Any, job_title: Optional[str], company_name: Optional[str], salary: Optional[str],
        location: Optional[str], degree: Optional[str], experience: Optional[str], reason: str,
    ) -> None:
        """本地判定过滤时先点开详情读 JD，再写入待投递区。"""
        jd_text, link, jid = self._open_card_for_pending(card, job_title or "")
        if not link:
            link = self._card_job_link(card)
        self._record_pending_skip(
            job_title, company_name, salary, location, degree, experience,
            reason, job_link=link, job_id=jid, jd_text=jd_text,
        )

    def _record_pending_skip(
        self, job_title: Optional[str], company_name: Optional[str], salary: Optional[str],
        location: Optional[str], degree: Optional[str], experience: Optional[str],
        reason: str, job_link: str = "", job_id: Optional[str] = None, jd_text: str = "",
    ) -> None:
        """本地判定/AI 降级过滤掉的岗位写入待投递区，供人工确认。"""
        svc = getattr(self, "match_service", None)
        if svc is None or not hasattr(svc, "record_pending"):
            return
        try:
            link = str(job_link or "")
            if link.startswith("//"):
                link = "https:" + link
            elif link.startswith("/"):
                link = "https://www.zhaopin.com" + link
            jid = job_id
            if not jid and link:
                try:
                    jid = self.extract_job_id_from_link(link)
                except Exception:
                    jid = None
            svc.record_pending("zhilian", {
                "jobKey": jid or f"{company_name or ''}|{job_title or ''}",
                "jobTitle": job_title or "",
                "companyName": company_name or "",
                "salary": salary or "",
                "location": location or "",
                "experience": experience or "",
                "degree": degree or "",
                "jobUrl": link,
                "jdText": jd_text or "",
            }, reason)
        except Exception as exc:
            log.debug("[智联] 记录待投递岗位失败（忽略）：%s", exc)

    def remember_judged(
        self, job_title: Optional[str], company_name: Optional[str], city: Optional[str] = None
    ) -> None:
        """把刚被 AI 判定跳过/待定的岗位记入本轮已判定集合（后续组合不再重复评估）。"""
        if getattr(self, "judged_skip_keys", None) is None:
            self.judged_skip_keys = set()
        t = re.sub(r"\s+", "", job_title or "")
        c = re.sub(r"\s+", "", company_name or "")
        if t != "" and c != "":
            self.judged_skip_keys.add(t + "\u0001" + c)
        self._mark_seen(job_title, company_name, "AI已判定", city or "")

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
            return svc.order_combos("zhilian", combos)
        except Exception:
            return list(combos)

    def _record_combo(self, combo, delivered: int) -> None:
        svc = self._combo_stats_svc()
        if svc is None or combo is None:
            return
        try:
            svc.record("zhilian", combo.keyword, combo.city, delivered)
        except Exception:
            pass

    def _mark_seen(
        self, job_title: Optional[str], company_name: Optional[str],
        reason: str = "", city: Optional[str] = "",
    ) -> None:
        """记录岗位最近见过（写库 + 加入本轮内存集合），用于后续轮次的增量跳过。"""
        t = re.sub(r"\s+", "", job_title or "")
        c = re.sub(r"\s+", "", company_name or "")
        if t == "" or c == "":
            return
        key = t + "\u0001" + c
        svc = self._seen_svc()
        if svc is not None:
            try:
                svc.mark_seen("zhilian", key, job_title or "", company_name or "", reason, city or "")
            except Exception:
                pass
        if getattr(self, "judged_skip_keys", None) is not None:
            self.judged_skip_keys.add(key)

    def mark_delivered(self, job_id: Optional[str], job_title: Optional[str],
                       company_name: Optional[str], salary: Optional[str],
                       experience: Optional[str], degree: Optional[str],
                       city: Optional[str] = None) -> None:
        """标记投递成功并计入本次结果。"""
        try:
            if job_id is not None and job_id.strip() != "":
                if self.zhilian_service is not None:
                    self.zhilian_service.mark_delivered_by_job_id(job_id.strip())
                log.info("已标记投递：jobId=%s，title=%s，company=%s", job_id, job_title, company_name)
            elif (
                job_title is not None and job_title.strip() != ""
                and company_name is not None and company_name.strip() != ""
            ):
                if self.zhilian_service is not None:
                    self.zhilian_service.mark_delivered_by_title_and_company(
                        job_title.strip(), company_name.strip(),
                    )
                log.info("已标记投递：title=%s，company=%s", job_title, company_name)
            # 同步进内存去重集合：同一次运行里如果这个岗位又出现在别的城市/关键词结果里，
            # 不该再重复扫一遍（也是唯一能覆盖"刚投完马上又刷出来"的关键点）
            if self.delivered_keys is not None and job_title is not None and company_name is not None:
                t = re.sub(r"\s+", "", job_title)
                c = re.sub(r"\s+", "", company_name)
                if t != "" and c != "":
                    self.delivered_keys.add(t + "\u0001" + c)
            self._mark_seen(job_title, company_name, "已投递", city or "")
            job = Job()
            job.jobName = job_title
            job.salary = salary
            job.companyName = company_name
            job.jobInfo = ("" if experience is None else experience) + "·" + (
                "" if degree is None else degree
            )
            self.result_list.append(job)
            # 日上限检查放在"真正投出去一个"之后：这里才是唯一成功出口
            self.check_daily_quota()
        except Exception as ex:
            log.warning("更新投递状态失败: %s", ex)

    def check_daily_quota(self) -> None:
        """日投递量闸（2026-11-29 新增）。命中就置 is_limit，让整个投递任务收尾。

        判定方式（两段式，避免超投）：
        1. 每次投出去一个，本地 cached_today_count 就 +1，逐次与 DAILY_DELIVERY_QUOTA 比较；
        2. 每隔 DAILY_QUOTA_CHECK_INTERVAL 个，从库里重新校准一次，
           覆盖"多进程同时跑 / 手动改过库"这类本地计数看不到的情况。
        口径：只数"方向对口且真投出去"的 —— 被过滤的岗位不占额度。
        """
        if self.is_limit:
            return
        if self.zhilian_service is None:
            return
        if self.cached_today_count < 0:
            # 轮次开始后的第一次投递：先把库里的真实基数读出来（跨进程、跨重启都准）
            self.cached_today_count = self.zhilian_service.count_delivered_today()
        self.cached_today_count += 1
        # 每 N 个从库里校准一次，防止本地计数与库脱节
        self.quota_check_counter += 1
        if self.quota_check_counter >= self.DAILY_QUOTA_CHECK_INTERVAL:
            self.quota_check_counter = 0
            from_db = self.zhilian_service.count_delivered_today()
            if from_db > self.cached_today_count:
                log.info("智联今日投递数按库校准：本地 %s → 库 %s", self.cached_today_count, from_db)
                self.cached_today_count = from_db
        if self.cached_today_count >= self.DAILY_DELIVERY_QUOTA:
            log.warning(
                "智联当前账号今日累计已投递 %s 个，达到日上限 %s，主动收尾（不依赖站点弹窗）",
                self.cached_today_count, self.DAILY_DELIVERY_QUOTA,
            )
            self.local_quota_hit = True
            self.is_limit = True

    # ==================== 工具方法 ====================

    @staticmethod
    def extract_job_id_from_link(link: Optional[str]) -> Optional[str]:
        """从岗位链接中提取 jobId（jobdetail/<id>.htm）。"""
        if link is None:
            return None
        try:
            i = link.find("jobdetail/")
            j = link.rfind(".htm")
            if i >= 0 and j > i:
                return link[i + len("jobdetail/"):j]
        except Exception as e:
            log.debug("忽略异常（已降级）: %s", e)
        return None

    @staticmethod
    def first_line(msg: Optional[str]) -> str:
        """取异常信息的首行，用于日志（Playwright 的异常带几十行 Call log）。"""
        if msg is None:
            return ""
        idx = msg.find("\n")
        return msg if idx < 0 else msg[:idx].strip()

    def safe_get_text(self, parent: Locator, selector: str) -> str:
        """安全获取子元素文本内容（失败/不存在返回空串）。"""
        try:
            element = parent.locator(selector)
            if element.count() > 0:
                t = element.text_content()
                return "" if t is None else t
        except Exception as e:
            log.debug("获取文本失败: %s", e)
        return ""

    @staticmethod
    def format_duration(millis: int) -> str:
        """格式化时长（毫秒 → x小时y分钟 / x分钟y秒 / x秒）。"""
        seconds = int(millis) // 1000
        minutes = seconds // 60
        hours = minutes // 60

        if hours > 0:
            return "%d小时%d分钟" % (hours, minutes % 60)
        elif minutes > 0:
            return "%d分钟%d秒" % (minutes, seconds % 60)
        else:
            return "%d秒" % seconds

    def save_current_page_html(self) -> None:
        """将当前页面内容保存到本包目录下的 page.html，覆盖原文件。"""
        try:
            html = self.page.content()
            path = Path(__file__).resolve().parent / "page.html"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(html, encoding="utf-8")
        except Exception as e:
            raise RuntimeError("写入 page.html 失败") from e

    def send_progress(self, message: str, current: Optional[int] = None,
                      total: Optional[int] = None) -> None:
        """发送进度消息。"""
        if self.progress_callback is not None:
            self.progress_callback(message, current, total)

    def area_filter_active(self, city_code: Optional[str]) -> bool:
        """当前搜索城市是否要启用 area_filter 地域白名单。

        area_filter_scope 有值 → 只在范围内的城市启用；为空（老配置/单城市）→ 退化成全局行为。
        """
        if self.config is None or not self.config.area_filter:
            return False
        scope = self.config.area_filter_scope
        if not scope:
            return True
        return city_code is not None and city_code in scope

    def should_stop(self) -> bool:
        """检查是否应该停止。"""
        return self.should_stop_callback is not None and bool(self.should_stop_callback())

    # ==================== 页面存活与恢复 ====================

    def is_page_dead(self) -> bool:
        """浏览器页面是否已不可用（窗口被关掉 / Chrome 崩溃）。"""
        try:
            return self.page is None or self.page.is_closed()
        except Exception:
            return True

    def recover_page_if_dead(self) -> bool:
        """页面失效时重建浏览器并刷新页面引用（最多 2 次）。

        :return: true 表示页面已恢复可用
        """
        if self.playwright_manager is None:
            return False
        for attempt in range(1, 3):
            if self.should_stop():
                return False
            try:
                log.info("智联浏览器已关闭，正在重建（第%d/2次）", attempt)
                self.playwright_manager.ensure_ready("zhilian")
                fresh = self.playwright_manager.get_zhilian_page()
                if fresh is not None and not fresh.is_closed():
                    self.page = fresh
                    log.info("智联浏览器重建完成，继续投递")
                    self.send_progress("智联浏览器已恢复，继续投递", None, None)
                    return True
            except Exception as e:
                log.warning("智联浏览器第 %d 次重建失败：%s", attempt, e)
            sleep(5 if attempt == 1 else 15)
        return False

    def ensure_page_alive(self) -> bool:
        """每个关键词开始前确认页面还活着；死了就重建。

        :return: true 表示页面可用（原本就好，或重建成功）
        """
        if not self.is_page_dead():
            return True
        return self.recover_page_if_dead()
