"""三平台共用的投递风控组件（对应原 RiskGuard）。"""

from __future__ import annotations

import json
import logging
import random
import time
from collections import deque
from datetime import datetime
from typing import Callable, Deque, Dict, List, Optional

from app.workers.utils.risk_config import (
    KEY_BATCH_REST_MAX,
    KEY_BATCH_REST_MIN,
    KEY_BATCH_SIZE,
    KEY_FAIL_BACKOFF_MS,
    KEY_FAIL_THRESHOLD,
    KEY_HOURLY_QUOTA,
    KEY_JOB_WAIT_MAX,
    KEY_JOB_WAIT_MIN,
    KEY_KEYWORD_WAIT_MAX,
    KEY_KEYWORD_WAIT_MIN,
    KEY_MAX_ROUND_MINUTES,
    KEY_PAGE_WAIT_MAX,
    KEY_PAGE_WAIT_MIN,
    KEY_QUIET_END_HOUR,
    KEY_QUIET_START_HOUR,
    KEY_SCAN_MAX,
    KEY_SCAN_MIN,
    KEY_STRICT_BATCH_SIZE,
    KEY_STRICT_JOB_MAX,
    KEY_STRICT_JOB_MIN,
    RiskConfig,
)

log = logging.getLogger(__name__)


class RiskGuard:
    # ===== 平衡档参数默认值 =====
    JOB_WAIT_MIN_MS = 5_000
    JOB_WAIT_MAX_MS = 10_000
    PAGE_WAIT_MIN_MS = 4_000
    PAGE_WAIT_MAX_MS = 8_000
    KEYWORD_WAIT_MIN_MS = 20_000
    KEYWORD_WAIT_MAX_MS = 30_000
    BATCH_SIZE = 18
    BATCH_REST_MIN_MS = 12 * 60 * 1000
    BATCH_REST_MAX_MS = 20 * 60 * 1000
    STRICT_JOB_WAIT_MIN_MS = 20_000
    STRICT_JOB_WAIT_MAX_MS = 40_000
    STRICT_BATCH_SIZE = 8
    STRICT_SCAN_WAIT_MIN_MS = 8_000
    STRICT_SCAN_WAIT_MAX_MS = 12_000
    # 猎聘 / 智联的默认节奏比通用档更保守（仍可被 config 表里的 RISK_* 覆盖）
    STANDARD_PLATFORM_DEFAULTS = {
        "liepin": {
            "job_min": 8_000,
            "job_max": 16_000,
            "page_min": 5_000,
            "page_max": 10_000,
            "keyword_min": 25_000,
            "keyword_max": 40_000,
            "batch_size": 12,
            "batch_rest_min": 15 * 60 * 1000,
            "batch_rest_max": 25 * 60 * 1000,
        },
        "zhilian": {
            "job_min": 8_000,
            "job_max": 16_000,
            "page_min": 5_000,
            "page_max": 10_000,
            "keyword_min": 25_000,
            "keyword_max": 40_000,
            "batch_size": 12,
            "batch_rest_min": 15 * 60 * 1000,
            "batch_rest_max": 25 * 60 * 1000,
        },
    }
    FAIL_BACKOFF_THRESHOLD = 5
    FAIL_BACKOFF_MS = 60_000
    FAIL_BACKOFF_MAX_MS = 10 * 60 * 1000
    # 通过验证后先冷却一下再继续，避免立刻再次触发风控
    VERIFY_PASS_COOLDOWN_MIN_MS = 15_000
    VERIFY_PASS_COOLDOWN_MAX_MS = 30_000
    # 岗位之间偶尔多停一会儿，打破完全均匀的节奏
    MICRO_PAUSE_CHANCE = 0.08
    MICRO_PAUSE_MIN_MS = 3_000
    MICRO_PAUSE_MAX_MS = 9_000
    VERIFY_WAIT_CYCLE_MS = 60_000
    VERIFY_NOTIFY_INTERVAL_MS = 20_000
    # 保护性节奏（防止集中高频操作触发风控；Boss 另有自己的小时配额与静默时段）
    HOURLY_DELIVERY_QUOTA = 40
    QUIET_START_HOUR = 1
    QUIET_END_HOUR = 7
    MAX_ROUND_MINUTES = 120
    # 验证命中后的自适应降速：每命中一次把间隔放大 25%（封顶 2 倍），连续成功 5 次回落 10%
    SLOWDOWN_MAX_FACTOR = 2.0
    SLOWDOWN_STEP = 1.25
    SLOWDOWN_RECOVER_STEP = 0.9
    SLOWDOWN_RECOVER_AFTER = 5
    # 等待期间每隔多久做一次拟人动作（鼠标移动）
    HUMANIZE_INTERVAL_MS = 2_500

    VERIFY_TEXTS = [
        "账号行为异常",
        "安全验证",
        "人机验证",
        "人机身份验证",
        "安全校验",
        "滑块验证",
        "滑动验证",
        "拖动滑块",
        "请按住滑块",
        "滑动拼图",
        "完成安全验证",
        "图形验证码",
        "访问验证",
        "操作过于频繁",
        "访问过于频繁",
        "请求过于频繁",
        "访问频率过高",
        "请完成下方验证",
        "请完成安全验证",
        "点击完成验证",
    ]
    VERIFY_URL_MARKS = (
        "/captcha",
        "captcha",
        "verify",
        "geetest",
        "safe.liepin.com",
        "safe.zhipin.com",
        "safe.zhaopin.com",
        "security-check",
        "verify-slider",
    )
    NORMAL_HOST_MARKS = {"liepin": "liepin.com", "boss": "zhipin.com", "zhilian": "zhaopin.com"}
    NEW_TAB_DETECT_AFTER_MS = 3_000

    def __init__(self, platform: str, platform_name: str, cfg: Optional[dict] = None,
                 state_store=None):
        self.platform = platform
        self.platform_name = platform_name
        cfg = cfg or {}
        # 账号级风控运行态持久化（按 platform 作用域隔离；不传则退化为纯内存）
        self._state_store = state_store
        self._state_scope_key: Optional[str] = None

        prof = self.STANDARD_PLATFORM_DEFAULTS.get(platform, {})
        self.job_wait_min = _long(cfg, KEY_JOB_WAIT_MIN, prof.get("job_min", self.JOB_WAIT_MIN_MS))
        self.job_wait_max = _long(cfg, KEY_JOB_WAIT_MAX, prof.get("job_max", self.JOB_WAIT_MAX_MS))
        self.page_wait_min = _long(cfg, KEY_PAGE_WAIT_MIN, prof.get("page_min", self.PAGE_WAIT_MIN_MS))
        self.page_wait_max = _long(cfg, KEY_PAGE_WAIT_MAX, prof.get("page_max", self.PAGE_WAIT_MAX_MS))
        self.keyword_wait_min = _long(cfg, KEY_KEYWORD_WAIT_MIN, prof.get("keyword_min", self.KEYWORD_WAIT_MIN_MS))
        self.keyword_wait_max = _long(cfg, KEY_KEYWORD_WAIT_MAX, prof.get("keyword_max", self.KEYWORD_WAIT_MAX_MS))
        self.batch_rest_min = _long(cfg, KEY_BATCH_REST_MIN, prof.get("batch_rest_min", self.BATCH_REST_MIN_MS))
        self.batch_rest_max = _long(cfg, KEY_BATCH_REST_MAX, prof.get("batch_rest_max", self.BATCH_REST_MAX_MS))
        self.fail_backoff_threshold = _int(cfg, KEY_FAIL_THRESHOLD, self.FAIL_BACKOFF_THRESHOLD)
        self.fail_backoff_ms = _long(cfg, KEY_FAIL_BACKOFF_MS, self.FAIL_BACKOFF_MS)

        strict = platform == "boss"
        self.job_wait_min_ms = (
            _long(cfg, KEY_STRICT_JOB_MIN, self.STRICT_JOB_WAIT_MIN_MS) if strict else self.job_wait_min
        )
        self.job_wait_max_ms = (
            _long(cfg, KEY_STRICT_JOB_MAX, self.STRICT_JOB_WAIT_MAX_MS) if strict else self.job_wait_max
        )
        self.batch_size = (
            _int(cfg, KEY_STRICT_BATCH_SIZE, self.STRICT_BATCH_SIZE)
            if strict
            else _int(cfg, KEY_BATCH_SIZE, prof.get("batch_size", self.BATCH_SIZE))
        )
        self.scan_wait_min_ms = _long(cfg, KEY_SCAN_MIN, self.STRICT_SCAN_WAIT_MIN_MS) if strict else 0
        self.scan_wait_max_ms = _long(cfg, KEY_SCAN_MAX, self.STRICT_SCAN_WAIT_MAX_MS) if strict else 0

        self.delivered = 0
        self.consecutive_failures = 0
        self._fail_backoff_level = 0
        self.heartbeat: Optional[Callable[[], None]] = None
        self.stop_checker: Optional[Callable[[], bool]] = None

        # 保护性节奏配置（小时配额 / 静默时段 / 单轮最长时长）
        self.hourly_quota = _int(cfg, KEY_HOURLY_QUOTA, self.HOURLY_DELIVERY_QUOTA)
        self.quiet_start_hour = _hour(cfg, KEY_QUIET_START_HOUR, self.QUIET_START_HOUR)
        self.quiet_end_hour = _hour(cfg, KEY_QUIET_END_HOUR, self.QUIET_END_HOUR)
        self.max_round_ms = _int(cfg, KEY_MAX_ROUND_MINUTES, self.MAX_ROUND_MINUTES) * 60 * 1000
        self.delivery_timestamps: Deque[float] = deque()
        self.hourly_quota_hit = False
        self.quiet_hours_hit = False
        self.round_time_hit = False
        # 自适应降速倍率（验证命中后放大，连续成功后回落）
        self.slowdown_factor = 1.0
        self._success_since_slowdown = 0
        # 拟人动作回调（等待期间周期性调用，避免页面长时间完全静止）
        self.humanizer: Optional[Callable[[], None]] = None
        self._last_humanize_at = 0.0
        # 环节耗时统计（秒），供每轮结束输出
        self.timings: Dict[str, float] = {}
        # 从账号级存储加载历史状态（降速倍率 / 小时投递时间戳），切换账号互不影响
        self._load_persisted_state()

    # ---------- 账号级风控状态持久化 ----------
    def _load_persisted_state(self) -> None:
        store = self._state_store
        if store is None:
            return
        try:
            self._state_scope_key = store.resolve_scope(self.platform)
            row = store.read_risk_state(self.platform, scope_key=self._state_scope_key)
            if not row:
                return
            factor = float(row.get("slowdown_factor") or 1.0)
            self.slowdown_factor = min(self.SLOWDOWN_MAX_FACTOR, max(1.0, factor))
            self._success_since_slowdown = max(0, int(row.get("success_since_slowdown") or 0))
            raw = row.get("delivery_timestamps") or "[]"
            try:
                items = json.loads(raw) if isinstance(raw, str) else list(raw)
            except Exception:
                items = []
            cutoff = time.time() - 3600.0
            self.delivery_timestamps = deque(
                float(t) for t in (items or []) if isinstance(t, (int, float)) and float(t) >= cutoff
            )
        except Exception as exc:
            log.debug("[%s] 加载账号级风控状态失败（忽略）: %s", self.platform, exc)

    def _persist_state(self) -> None:
        store = self._state_store
        if store is None:
            return
        try:
            self._prune_delivery_timestamps()
            store.save_risk_state(
                self.platform,
                self.slowdown_factor,
                self._success_since_slowdown,
                list(self.delivery_timestamps),
                scope_key=self._state_scope_key,
            )
        except Exception as exc:
            log.debug("[%s] 保存账号级风控状态失败（忽略）: %s", self.platform, exc)

    def _prune_delivery_timestamps(self, now: Optional[float] = None) -> None:
        cutoff = (time.time() if now is None else now) - 3600.0
        while self.delivery_timestamps and self.delivery_timestamps[0] < cutoff:
            self.delivery_timestamps.popleft()

    def recent_delivery_count(self, now: Optional[float] = None) -> int:
        """最近 60 分钟投递次数（账号级，跨轮累计）。"""
        self._prune_delivery_timestamps(now)
        return len(self.delivery_timestamps)

    # ---------- 回调 ----------
    def set_heartbeat(self, heartbeat: Optional[Callable[[], None]]) -> None:
        self.heartbeat = heartbeat

    def set_stop_checker(self, stop_checker: Optional[Callable[[], bool]]) -> None:
        self.stop_checker = stop_checker

    def set_humanizer(self, humanizer: Optional[Callable[[], None]]) -> None:
        """设置拟人动作回调（等待期间每 2~3 秒调用一次，如移动鼠标）。"""
        self.humanizer = humanizer

    def maybe_humanize(self) -> None:
        """等待期间按间隔触发一次拟人动作；无回调或间隔未到直接返回。"""
        cb = self.humanizer
        if cb is None:
            return
        now = time.monotonic()
        if now - self._last_humanize_at < self.HUMANIZE_INTERVAL_MS / 1000.0:
            return
        self._last_humanize_at = now
        try:
            cb()
        except Exception:
            pass

    # ---------- 计时统计 ----------
    def add_timing(self, name: str, seconds: float) -> None:
        """累加某个环节的耗时（秒）。"""
        if not name or seconds is None or seconds <= 0:
            return
        self.timings[name] = self.timings.get(name, 0.0) + float(seconds)

    def format_timings(self) -> str:
        """格式化为「环节 秒」列表，按耗时降序。"""
        if not self.timings:
            return ""
        parts = [f"{k} {v:.1f}s" for k, v in sorted(self.timings.items(), key=lambda kv: -kv[1])]
        return " | ".join(parts)

    # ---------- 保护性节奏 ----------
    def check_protective_limits(self, started_at_ms: Optional[int] = None) -> Optional[str]:
        """检查静默时段 / 滑动窗口小时配额 / 单轮最长时长。

        :return: 命中时返回中文原因（调用方应结束本輪）；未命中返回 None
        """
        # 1) 静默时段（凌晨不投，避免真人不会出现的时段操作）
        if self.quiet_start_hour != self.quiet_end_hour:
            hour = datetime.now().hour
            if self.quiet_start_hour <= hour < self.quiet_end_hour:
                if not self.quiet_hours_hit:
                    self.quiet_hours_hit = True
                    log.info(
                        "[%s] 当前处于静默时段（%d:00-%d:00），本轮不投递",
                        self.platform,
                        self.quiet_start_hour,
                        self.quiet_end_hour,
                    )
                return f"当前处于静默时段（{self.quiet_start_hour}:00-{self.quiet_end_hour}:00），本轮收尾"

        # 2) 滑动窗口小时配额：最近 60 分钟投递数达到上限
        now = time.time()
        self._prune_delivery_timestamps(now)
        last_hour = len(self.delivery_timestamps)
        if self.hourly_quota > 0 and last_hour >= self.hourly_quota:
            if not self.hourly_quota_hit:
                self.hourly_quota_hit = True
                log.warning(
                    "[%s] 最近 60 分钟已投递 %d 个，达到小时上限 %d，本轮收尾"
                    "（长时间高频活跃本身是风控特征，不是投得越多越好）",
                    self.platform,
                    last_hour,
                    self.hourly_quota,
                )
            return f"最近 60 分钟已投递 {last_hour} 个，达到小时上限 {self.hourly_quota}，本轮收尾"

        # 3) 单轮最长运行时长：防止单轮跑得过久、持续暴露操作
        if started_at_ms is not None and started_at_ms > 0 and self.max_round_ms > 0:
            elapsed = int(time.time() * 1000) - int(started_at_ms)
            if elapsed >= self.max_round_ms:
                if not self.round_time_hit:
                    self.round_time_hit = True
                    log.info(
                        "[%s] 本轮已运行 %d 分钟（上限 %d 分钟），提前收尾",
                        self.platform,
                        elapsed // 60000,
                        self.max_round_ms // 60000,
                    )
                return f"本轮运行已超过 {self.max_round_ms // 60000} 分钟，提前收尾"
        return None

    def _is_stop_requested(self) -> bool:
        sc = self.stop_checker
        if sc is None:
            return False
        try:
            return bool(sc())
        except Exception:
            return False

    def _beat(self) -> None:
        hb = self.heartbeat
        if hb is not None:
            try:
                hb()
            except Exception:
                pass

    # ---------- 计数 ----------
    def reset(self) -> None:
        """复位本次运行计数。

        注意：小时投递时间戳与降速倍率属于账号级风控状态（跨轮保留、按账号隔离），
        这里不清空，避免同一账号每轮开始就绕过小时上限/降速。
        """
        self.delivered = 0
        self.consecutive_failures = 0
        self._fail_backoff_level = 0
        self.hourly_quota_hit = False
        self.quiet_hours_hit = False
        self.round_time_hit = False
        self.timings = {}

    def delivered_count(self) -> int:
        return self.delivered

    def can_deliver(self) -> bool:
        if self.delivered >= self.batch_size:
            rest_ms = self._random_between(self.batch_rest_min, self.batch_rest_max)
            log.info(
                "[%s] 已投递 %d 个，进入批次休整 %d 秒（不结束任务，休整后自动继续）",
                self.platform,
                self.delivered,
                rest_ms // 1000,
            )
            self._sleep_interruptible(rest_ms, self._is_stop_requested)
            if self._is_stop_requested():
                log.info("[%s] 批次休整期间收到停止指令，提前结束休整", self.platform)
                return True
            self.delivered = 0
            self.consecutive_failures = 0
            log.info("[%s] 批次休整结束，继续投递下一批", self.platform)
        return True

    def on_delivered(self) -> None:
        self.delivered += 1
        self.consecutive_failures = 0
        self._fail_backoff_level = 0
        # 记录投递时刻，供滑动窗口小时配额统计
        self.delivery_timestamps.append(time.time())
        # 验证命中后的降速，连续成功若干次后逐步恢复
        if self.slowdown_factor > 1.0:
            self._success_since_slowdown += 1
            if self._success_since_slowdown >= self.SLOWDOWN_RECOVER_AFTER:
                self._success_since_slowdown = 0
                self.slowdown_factor = max(1.0, self.slowdown_factor * self.SLOWDOWN_RECOVER_STEP)
                log.info("[%s] 连续投递成功，降速倍率回落至 %.2f", self.platform, self.slowdown_factor)
        self._persist_state()

    def note_verify_hit(self) -> None:
        """验证页命中后自适应降速：后续岗位间隔放大，避免短时间内再次触发风控。"""
        self._success_since_slowdown = 0
        self.slowdown_factor = min(self.SLOWDOWN_MAX_FACTOR, self.slowdown_factor * self.SLOWDOWN_STEP)
        self._persist_state()
        log.warning(
            "[%s] 命中风控验证，后续岗位间隔放大至 %.2f 倍",
            self.platform,
            self.slowdown_factor,
        )

    def on_failure(self, should_stop: Optional[Callable[[], bool]] = None) -> None:
        self.consecutive_failures += 1
        if self.consecutive_failures >= self.fail_backoff_threshold:
            # 连续失败通常是限流/风控逐步升级，退避时间按 2 倍逐级拉长，成功后再归零
            self._fail_backoff_level = min(self._fail_backoff_level + 1, 4)
            wait_ms = min(
                self.fail_backoff_ms * (2 ** (self._fail_backoff_level - 1)),
                self.FAIL_BACKOFF_MAX_MS,
            )
            log.warning(
                "[%s] 连续 %d 次投递失败，判定可能已被限流，第 %d 级退避 %d 秒",
                self.platform,
                self.consecutive_failures,
                self._fail_backoff_level,
                wait_ms // 1000,
            )
            self._sleep_interruptible(wait_ms, should_stop)
            self.consecutive_failures = 0

    # ---------- 停顿 ----------
    def pause_between_jobs(self, should_stop: Optional[Callable[[], bool]] = None) -> None:
        wait_ms = self._random_between(self.job_wait_min_ms, self.job_wait_max_ms)
        # 自适应降速：验证命中后间隔放大（封顶 2 倍）
        wait_ms = int(round(wait_ms * self.slowdown_factor))
        # 偶发多停 3~9 秒：真人不会每次间隔都落在同一窄区间里
        if random.random() < self.MICRO_PAUSE_CHANCE:
            wait_ms += random.randint(self.MICRO_PAUSE_MIN_MS, self.MICRO_PAUSE_MAX_MS)
        self.add_timing("等待", wait_ms / 1000.0)
        self._sleep_interruptible(wait_ms, should_stop)

    def pause_between_scans(self, should_stop: Optional[Callable[[], bool]] = None) -> None:
        if self.scan_wait_max_ms <= 0:
            return
        wait_ms = self._random_between(self.scan_wait_min_ms, self.scan_wait_max_ms)
        self.add_timing("等待", wait_ms / 1000.0)
        self._sleep_interruptible(wait_ms, should_stop)

    def pause_between_pages(self, should_stop: Optional[Callable[[], bool]] = None) -> None:
        wait_ms = self._random_between(self.page_wait_min, self.page_wait_max)
        self.add_timing("等待", wait_ms / 1000.0)
        self._sleep_interruptible(wait_ms, should_stop)

    def pause_between_keywords(self, should_stop: Optional[Callable[[], bool]] = None) -> None:
        wait_ms = self._random_between(self.keyword_wait_min, self.keyword_wait_max)
        self.add_timing("等待", wait_ms / 1000.0)
        self._sleep_interruptible(wait_ms, should_stop)

    def pause_between_combos(self, should_stop: Optional[Callable[[], bool]] = None) -> None:
        wait_ms = self._random_between(40_000, 70_000)
        self.add_timing("等待", wait_ms / 1000.0)
        self._sleep_interruptible(wait_ms, should_stop)

    @staticmethod
    def _random_between(min_ms: int, max_ms: int) -> int:
        if max_ms <= min_ms:
            return max(0, int(min_ms))
        # 三角分布更接近真人操作间隔（中间概率高、两端概率低），且仍落在配置区间内
        return int(round(random.triangular(min_ms, max_ms, (min_ms + max_ms) / 2.0)))

    def _sleep_interruptible(self, millis: float, should_stop: Optional[Callable[[], bool]]) -> None:
        deadline = time.time() + millis / 1000.0
        while time.time() < deadline:
            if should_stop is not None and should_stop():
                return
            self._beat()
            # 等待期间周期性做拟人动作（鼠标小幅移动），避免页面长时间完全静止
            self.maybe_humanize()
            remaining = deadline - time.time()
            if remaining <= 0:
                return
            time.sleep(min(1.0, remaining))

    # ---------- 验证页 ----------
    def is_verify_page(self, page) -> bool:
        if page is None:
            return False
        try:
            url = (page.url or "").lower()
            if any(m in url for m in self.VERIFY_URL_MARKS):
                return True
        except Exception:
            return False
        try:
            text = page.locator("body").inner_text(timeout=1500)
            if not text:
                return False
            return any(kw in text for kw in self.VERIFY_TEXTS)
        except Exception:
            return False

    def wait_for_verify_and_resolve(
        self,
        page,
        should_stop: Optional[Callable[[], bool]],
        notifier: Optional[Callable[[str], None]] = None,
        retry_action: Optional[Callable[[], bool]] = None,
    ):
        log.warning(
            "[%s] 检测到%s风控验证页，暂停投递等待人工完成（不会超时，任务不会自行结束）",
            self.platform,
            self.platform_name,
        )
        total_wait_start = time.time()
        last_notify = 0.0
        last_retry = total_wait_start
        next_tab_check_at = total_wait_start + self.NEW_TAB_DETECT_AFTER_MS / 1000.0
        urls_at_start = self._snapshot_page_urls(page)
        while True:
            if should_stop is not None and should_stop():
                log.info("[%s] 等待验证期间收到停止指令，结束本次任务", self.platform)
                return None
            if not self.is_verify_page(page):
                log.info("[%s] 验证页已通过，继续投递", self.platform)
                return self._finish_verify(page, should_stop)
            now = time.time()
            if now >= next_tab_check_at:
                next_tab_check_at = now + 3.0
                verified_elsewhere = self._find_new_normal_page(page, urls_at_start)
                if verified_elsewhere is not None:
                    log.info(
                        "[%s] 检测到新打开的招聘页面（%s），判定验证已完成，改用该页继续投递",
                        self.platform,
                        self._safe_url(verified_elsewhere),
                    )
                    return self._finish_verify(verified_elsewhere, should_stop)
            if retry_action is not None and now - last_retry >= self.VERIFY_WAIT_CYCLE_MS / 1000.0:
                last_retry = now
                passed = False
                try:
                    passed = bool(retry_action())
                except Exception as exc:
                    log.debug("[%s] 自动重试过验证异常（忽略）：%s", self.platform, exc)
                if passed or not self.is_verify_page(page):
                    log.info("[%s] 自动重试已通过验证，继续投递", self.platform)
                    return self._finish_verify(page, should_stop)
            if now - last_notify >= self.VERIFY_NOTIFY_INTERVAL_MS / 1000.0:
                last_notify = now
                waited_sec = int(now - total_wait_start)
                if notifier is not None:
                    notifier(
                        f"等待{self.platform_name}安全验证（已等待 {waited_sec} 秒，任务不会中断，"
                        f"请在浏览器里完成验证；点「停止投递」才会结束）"
                    )
            self._sleep_interruptible(2000, should_stop)

    def wait_for_verify(self, page, should_stop=None, notifier=None, retry_action=None) -> bool:
        return self.wait_for_verify_and_resolve(page, should_stop, notifier, retry_action) is not None

    def cooldown_after_verify(self, should_stop: Optional[Callable[[], bool]] = None) -> None:
        """验证通过后先冷却一段时间再继续，降低立刻二次触发风控的概率。"""
        wait_ms = self._random_between(self.VERIFY_PASS_COOLDOWN_MIN_MS, self.VERIFY_PASS_COOLDOWN_MAX_MS)
        log.info(
            "[%s] 验证已通过，先冷却 %d 秒再继续投递",
            self.platform,
            wait_ms // 1000,
        )
        self._sleep_interruptible(wait_ms, should_stop)

    def _finish_verify(self, page, should_stop: Optional[Callable[[], bool]]):
        # 验证通过后记录一次降速信号，避免短时间内再次触发验证
        self.note_verify_hit()
        self.cooldown_after_verify(should_stop)
        if should_stop is not None and should_stop():
            return None
        return page

    def _snapshot_page_urls(self, page) -> set:
        urls = set()
        try:
            for p in page.context.pages:
                try:
                    if p.is_closed():
                        continue
                    u = p.url
                    if u:
                        urls.add(u)
                except Exception:
                    pass
        except Exception as exc:
            log.debug("[%s] 快照标签页 URL 失败（忽略）：%s", self.platform, exc)
        return urls

    def _find_new_normal_page(self, page, urls_at_start: set):
        host_mark = self.NORMAL_HOST_MARKS.get(self.platform)
        if not host_mark:
            return None
        try:
            for p in page.context.pages:
                try:
                    if p.is_closed():
                        continue
                    u = p.url
                    if not u or not u.strip():
                        continue
                    if u in urls_at_start:
                        continue
                    if host_mark not in u:
                        continue
                    if self.is_verify_page(p):
                        continue
                    return p
                except Exception:
                    pass
        except Exception as exc:
            log.debug("[%s] 扫描新标签页失败（忽略）：%s", self.platform, exc)
        return None

    @staticmethod
    def _safe_url(page) -> str:
        try:
            u = page.url if page is not None else None
            return u or "?"
        except Exception:
            return "?"


def _int(cfg: dict, key: str, default: int) -> int:
    from app.workers.utils import risk_config

    return risk_config.int_from(cfg, key, default)


def _long(cfg: dict, key: str, default: int) -> int:
    from app.workers.utils import risk_config

    return risk_config.long_from(cfg, key, default)


def _hour(cfg: dict, key: str, default: int) -> int:
    """读取 0~23 的小时配置；非法值回落默认值。"""
    raw = cfg.get(key) if cfg else None
    if raw is None or not str(raw).strip():
        return default
    try:
        v = int(str(raw).strip())
        if 0 <= v <= 23:
            return v
    except (TypeError, ValueError):
        pass
    log.warning("风控配置 %s = %s 不是合法小时(0-23)，回落默认值 %s", key, raw, default)
    return default
