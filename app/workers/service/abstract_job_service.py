"""三平台投递服务的公共骨架（模板方法，对应原 AbstractJobService）。"""
from __future__ import annotations

import logging
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable, Dict, Generic, Optional, TypeVar

from app.workers.dto import JobProgressMessage

log = logging.getLogger(__name__)

C = TypeVar("C")


@dataclass
class RoundOutcome:
    delivered: int = 0
    scanned: int = 0
    already_judged: int = 0
    duplicate_skips: int = 0
    reached_limit: bool = False
    local_quota_reached: bool = False
    blocked: bool = False
    blocked_detail: Optional[str] = None
    blocked_until: int = 0
    fatal_message: Optional[str] = None
    stop_reason: Optional[str] = None

    @classmethod
    def of(cls, delivered: int) -> "RoundOutcome":
        return cls(delivered=delivered)


@dataclass
class SummaryContext:
    rounds_done: int = 0
    total_delivered: int = 0
    total_scanned: int = 0
    total_already_judged: int = 0
    duplicate_skips: int = 0
    blocked_hit: bool = False
    limit_hit: bool = False
    reach_local_quota: bool = False
    stop_requested: bool = False
    idle_hit: bool = False
    idle_rounds: int = 0
    cooldown_text: str = ""
    stop_reason: Optional[str] = None


class AbstractJobService(Generic[C]):
    AUTO_CONTINUE_REST_MS = 3 * 60 * 1000
    AUTO_CONTINUE_MAX_ROUNDS = 2**31 - 1
    MAX_IDLE_ROUNDS = 3
    MAX_CONSECUTIVE_FAILS = 3
    STARTUP_GUARD_MS = 3000

    def __init__(self, playwright_manager, start_cooldown, task_state_store, pause_gate):
        self._playwright_manager = playwright_manager
        self._start_cooldown = start_cooldown
        self._task_state_store = task_state_store
        self._pause_gate = pause_gate

        self._is_running = False
        self.should_stop_flag = False
        self.stop_requested = False
        self.run_started_at = 0
        self.running_since = 0
        self.auto_continue = True
        self.auto_continue_round = 0
        self.auto_continue_countdown = 0
        self.progress_callback_ref: Optional[Callable[[JobProgressMessage], None]] = None
        self._start_guard_lock = threading.Lock()
        self._start_guard_busy = False
        self._state_lock = threading.RLock()

    # ===================== 平台差异钩子 =====================

    def platform_display_name(self) -> str:
        raise NotImplementedError

    def log_prefix(self) -> str:
        raise NotImplementedError

    def check_start_precondition(self) -> Optional[str]:
        return None

    def obtain_page(self, progress):
        raise NotImplementedError

    def pause_monitoring(self) -> None:
        raise NotImplementedError

    def resume_monitoring(self) -> None:
        raise NotImplementedError

    def load_config(self, progress):
        raise NotImplementedError

    def run_one_round(self, page, config, progress) -> RoundOutcome:
        raise NotImplementedError

    def build_round_message(self, outcome: RoundOutcome) -> str:
        raise NotImplementedError

    def build_summary(self, ctx: SummaryContext) -> str:
        raise NotImplementedError

    def after_delivery(self, page, config, progress) -> None:
        pass

    def supports_daily_limit(self) -> bool:
        return False

    def max_idle_rounds(self) -> int:
        return self.MAX_IDLE_ROUNDS

    def add_status_extras(self, status: Dict[str, Any]) -> None:
        pass

    def after_stop_signal(self) -> None:
        pass

    def before_execute(self) -> None:
        pass

    def auto_continue_rest_ms(self) -> int:
        return self.AUTO_CONTINUE_REST_MS

    def get_platform_name(self) -> str:
        raise NotImplementedError

    # ===================== 模板方法：投递主流程 =====================

    def execute_delivery(self, progress: Callable[[JobProgressMessage], None]) -> None:
        platform = self.get_platform_name()
        if self._is_running:
            progress(JobProgressMessage.warning(platform, "任务已在运行中"))
            return
        with self._start_guard_lock:
            if self._start_guard_busy:
                occupied = True
            else:
                self._start_guard_busy = True
                occupied = False
        if occupied:
            log.info("[%s] 已有启动/投递流程在进行中，忽略这次重复启动请求", platform)
            progress(JobProgressMessage.warning(platform, "任务正在启动中，请勿重复点击"))
            return
        self.progress_callback_ref = progress
        self._pause_gate.clear(platform)
        self.before_execute()

        delivered_summary = "已结束"
        state_marked = False
        total_delivered = 0
        total_scanned = 0
        total_already_judged = 0
        duplicate_skips = 0
        rounds_done = 0
        limit_hit = False
        reach_local_quota = False
        idle_hit = False
        idle_rounds = 0
        consecutive_fails = 0
        blocked_hit = False
        blocked_detail = None
        blocked_until = 0
        cooldown_text = ""
        stop_reason = None

        try:
            abort_reason = self.check_start_precondition()
            if abort_reason is not None:
                progress(JobProgressMessage.warning(platform, abort_reason))
                delivered_summary = abort_reason
                return

            progress(JobProgressMessage.info(platform, "检查浏览器状态..."))
            self._playwright_manager.ensure_ready(platform)
            page = self.obtain_page(progress)
            if page is None:
                progress(JobProgressMessage.error(platform, self.log_prefix() + "页面未初始化"))
                return
            if not self._playwright_manager.is_logged_in(platform):
                progress(JobProgressMessage.error(platform, "请先登录" + self.platform_display_name()))
                return

            progress(JobProgressMessage.info(platform, "检查启停节奏..."))
            self.should_stop_flag = False
            self.stop_requested = False
            self._is_running = True
            if not self._start_cooldown.acquire_and_wait(
                platform, self.platform_display_name(), self.should_stop,
                lambda wait_sec: progress(JobProgressMessage.info(
                    platform, f"距上次启停太近，{wait_sec} 秒后自动启动（等待期间可点停止取消）")),
            ):
                progress(JobProgressMessage.info(platform, "已在等待期间取消启动"))
                return

            self.auto_continue_round = 0
            self.run_started_at = int(time.time() * 1000)
            self.running_since = self.run_started_at
            self._task_state_store.mark_running(platform)
            state_marked = True

            self.pause_monitoring()
            config = self.load_config(progress)
            progress(JobProgressMessage.info(platform, "配置加载成功"))

            while True:
                rounds_done += 1
                if self.should_stop():
                    self.stop_requested = True
                    break

                if rounds_done > 1:
                    try:
                        self._playwright_manager.ensure_ready(platform)
                        page = self.obtain_page(progress)
                        if page is None:
                            progress(JobProgressMessage.error(platform, self.log_prefix() + "页面未初始化"))
                            break
                    except Exception as exc:
                        log.error("[%s] 第 %d 轮开始前重建浏览器失败", platform, rounds_done, exc_info=True)
                        progress(JobProgressMessage.error(
                            platform, f"第 {rounds_done} 轮开始前准备浏览器失败: {exc}"))
                        consecutive_fails += 1
                        if not self.auto_continue or consecutive_fails >= self.MAX_CONSECUTIVE_FAILS:
                            delivered_summary = (
                                f"连续 {consecutive_fails} 轮准备浏览器失败，已停止自动续跑（最后一次: {exc}）"
                                if consecutive_fails >= self.MAX_CONSECUTIVE_FAILS
                                else f"第 {rounds_done} 轮开始前准备浏览器失败: {exc}")
                            break
                        continue

                progress(JobProgressMessage.info(
                    platform,
                    "开始投递任务..." if rounds_done == 1 else f"开始第 {rounds_done} 轮投递（自动续跑）..."))

                try:
                    outcome = self.run_one_round(page, config, progress)
                except Exception as exc:
                    log.error("[%s] 第 %d 轮投递失败", platform, rounds_done, exc_info=True)
                    progress(JobProgressMessage.error(platform, f"第 {rounds_done} 轮投递失败: {exc}"))
                    consecutive_fails += 1
                    if not self.auto_continue or consecutive_fails >= self.MAX_CONSECUTIVE_FAILS:
                        delivered_summary = (
                            f"连续 {consecutive_fails} 轮投递失败，已停止自动续跑（最后一次: {exc}）"
                            if consecutive_fails >= self.MAX_CONSECUTIVE_FAILS
                            else f"第 {rounds_done} 轮投递失败: {exc}")
                        break
                    continue

                if outcome.blocked:
                    blocked_hit = True
                    blocked_detail = outcome.blocked_detail
                    blocked_until = outcome.blocked_until
                    if outcome.fatal_message is not None:
                        progress(JobProgressMessage.error(platform, outcome.fatal_message))
                    break

                total_delivered += max(0, outcome.delivered)
                total_scanned += max(0, outcome.scanned)
                total_already_judged += max(0, outcome.already_judged)
                duplicate_skips += max(0, outcome.duplicate_skips)
                consecutive_fails = 0

                log.info("[%s] 第 %d 轮结束：%s", platform, rounds_done, self.build_round_message(outcome))
                progress(JobProgressMessage.info(
                    platform, f"第 {rounds_done} 轮结束：{self.build_round_message(outcome)}"))

                # 保护性节奏命中（静默时段 / 小时上限 / 单轮超时）：本轮收尾，不再自动续跑
                stop_reason = getattr(outcome, "stop_reason", None)
                if stop_reason:
                    log.info("[%s] %s，任务收尾", platform, stop_reason)
                    progress(JobProgressMessage.info(platform, stop_reason))
                    break

                if self.supports_daily_limit() and outcome.reached_limit:
                    limit_hit = True
                    reach_local_quota = outcome.local_quota_reached
                    break
                if self.should_stop():
                    self.stop_requested = True
                    break

                idle_rounds = idle_rounds + 1 if outcome.delivered <= 0 else 0
                under_round_cap = self.auto_continue_round + 1 < self.AUTO_CONTINUE_MAX_ROUNDS
                max_idle = self.max_idle_rounds()
                if not self.auto_continue or not under_round_cap or idle_rounds >= max_idle:
                    if not self.auto_continue:
                        progress(JobProgressMessage.info(platform, "已关闭自动续跑，本次任务收尾"))
                    elif idle_rounds >= max_idle:
                        log.info("[%s] 连续 %d 轮 0 投递，判定候选池已投空，主动收尾", platform, idle_rounds)
                        progress(JobProgressMessage.info(
                            platform, f"连续 {idle_rounds} 轮没有新岗位可投，自动收尾"))
                        idle_hit = True
                    else:
                        progress(JobProgressMessage.info(
                            platform,
                            f"已自动续跑 {self.AUTO_CONTINUE_MAX_ROUNDS} 轮，达到轮次上限，收尾交回手动判断"))
                    break

                self.auto_continue_round += 1
                progress(JobProgressMessage.info(
                    platform,
                    f"第 {rounds_done} 轮已跑完，{max(1, self.auto_continue_rest_ms() // 60000)} 分钟后自动开始第 "
                    f"{rounds_done + 1} 轮（点「停止投递」可随时取消）"))
                if not self.sleep_for_auto_continue():
                    self.stop_requested = True
                    break

            if blocked_hit:
                reason = self.log_prefix() + "账号级封禁（403）" + (
                    f"：{blocked_detail}" if blocked_detail and str(blocked_detail).strip() else "")
                now = int(time.time() * 1000)
                cooldown_ms = (blocked_until - now) if blocked_until > now + 60_000 else self._start_cooldown.BAN_COOLDOWN_MILLIS
                self._start_cooldown.mark_banned(platform, cooldown_ms, reason)
                hours = cooldown_ms // 3_600_000
                mins = (cooldown_ms // 60_000) % 60
                cooldown_text = f"{hours} 小时 {mins} 分" if hours > 0 else f"{mins} 分钟"

            ctx = SummaryContext(
                rounds_done=rounds_done, total_delivered=total_delivered, total_scanned=total_scanned,
                total_already_judged=total_already_judged, duplicate_skips=duplicate_skips,
                blocked_hit=blocked_hit, limit_hit=limit_hit, reach_local_quota=reach_local_quota,
                stop_requested=self.stop_requested, idle_hit=idle_hit, idle_rounds=idle_rounds,
                cooldown_text=cooldown_text, stop_reason=stop_reason,
            )
            delivered_summary = self.build_summary(ctx)
            progress(JobProgressMessage.warning(platform, delivered_summary) if blocked_hit
                     else JobProgressMessage.success(platform, delivered_summary))

            if blocked_hit:
                log.info("[%s] 账号处于封禁状态，跳过黑名单扫描（不再发额外请求）", platform)
            else:
                self.after_delivery(page, config, progress)
        except Exception as exc:
            if blocked_hit:
                self._start_cooldown.mark_banned(
                    platform, self._start_cooldown.BAN_COOLDOWN_MILLIS,
                    self.log_prefix() + "账号级封禁（403）" + (
                        f"：{blocked_detail}" if blocked_detail and str(blocked_detail).strip() else ""))
            log.error("[%s] 投递任务执行失败", platform, exc_info=True)
            delivered_summary = f"投递失败: {exc}"
            progress(JobProgressMessage.error(platform, delivered_summary))
        finally:
            self.auto_continue_countdown = 0
            self._is_running = False
            self.should_stop_flag = False
            self.running_since = 0
            self._pause_gate.clear(platform)
            self.progress_callback_ref = None
            with self._start_guard_lock:
                self._start_guard_busy = False
            self._start_cooldown.mark_finished(platform)
            if state_marked:
                from app.workers.service.task_state_store import STATE_FINISHED, STATE_STOPPED
                self._task_state_store.mark_finished(
                    platform,
                    delivered_summary,
                    STATE_STOPPED if self.stop_requested else STATE_FINISHED,
                )
            try:
                self.resume_monitoring()
            except Exception:
                pass

    # ===================== 公共方法 =====================

    def sleep_for_auto_continue(self) -> bool:
        platform = self.get_platform_name()
        deadline = time.time() + self.auto_continue_rest_ms() / 1000.0
        while time.time() < deadline:
            self._pause_gate.await_if_paused(
                platform, self.should_stop, lambda: self._playwright_manager.heartbeat(platform))
            if self.should_stop():
                self.auto_continue_countdown = 0
                return False
            remaining = deadline - time.time()
            if remaining <= 0:
                break
            self.auto_continue_countdown = int(remaining)
            time.sleep(1.0)
        self.auto_continue_countdown = 0
        return True

    def pause_delivery(self) -> bool:
        platform = self.get_platform_name()
        if not self._is_running:
            log.info("[%s] 没有运行中的任务，暂停请求忽略", platform)
            return False
        self._pause_gate.pause(platform)
        cb = self.progress_callback_ref
        if cb is not None:
            cb(JobProgressMessage.warning(
                platform, "投递已暂停，任务停在最近的检查点等待恢复；期间不会重新导航、不会重复投递"))
        return True

    def resume_delivery(self) -> bool:
        platform = self.get_platform_name()
        if not self._pause_gate.is_paused(platform):
            return False
        self._pause_gate.resume(platform)
        cb = self.progress_callback_ref
        if cb is not None:
            cb(JobProgressMessage.success(platform, "投递已恢复，从断点继续"))
        return True

    def stop_delivery(self) -> None:
        if not self._is_running:
            return
        platform = self.get_platform_name()
        log.info("[%s] 收到停止投递任务的请求", platform)
        self._pause_gate.resume(platform)
        self.stop_requested = True
        self.should_stop_flag = True
        self.after_stop_signal()

    def is_within_startup_guard(self) -> bool:
        return (self._is_running and self.run_started_at > 0
                and int(time.time() * 1000) - self.run_started_at < self.STARTUP_GUARD_MS)

    def running_for_millis(self) -> int:
        since = self.running_since
        return 0 if since == 0 else int(time.time() * 1000) - since

    def clear_ban_cooldown(self) -> None:
        platform = self.get_platform_name()
        self._start_cooldown.clear_ban(platform)
        log.info("[%s] 封禁冷却已被手动清除（用户确认已更换账号或站点限制已解除）", platform)

    def get_status(self) -> Dict[str, Any]:
        platform = self.get_platform_name()
        status: Dict[str, Any] = {
            "platform": platform,
            "isRunning": self._is_running,
            "isLoggedIn": self._playwright_manager.is_logged_in(platform),
            "paused": self._pause_gate.is_paused(platform),
            "pausedForMillis": self._pause_gate.paused_for_millis(platform),
        }
        last = self._task_state_store.last_run(platform)
        if last is not None:
            status["lastRunState"] = last.state
            status["lastRunStartedAt"] = last.startedAt
            status["lastRunFinishedAt"] = last.finishedAt
            status["lastRunReason"] = last.reason
        status["interrupted"] = self._task_state_store.consume_interrupted_flag(platform)
        status["autoContinue"] = self.auto_continue
        status["autoContinueRound"] = self.auto_continue_round
        status["autoContinueCountdown"] = self.auto_continue_countdown
        status["autoContinueMaxRounds"] = self.AUTO_CONTINUE_MAX_ROUNDS
        self.add_status_extras(status)
        return status

    def set_auto_continue(self, enabled: bool) -> None:
        self.auto_continue = bool(enabled)
        log.info("[%s] 自动续跑已%s", self.get_platform_name(), "开启" if enabled else "关闭")

    def is_auto_continue(self) -> bool:
        return self.auto_continue

    def is_running(self) -> bool:
        return self._is_running

    def should_stop(self) -> bool:
        return self.should_stop_flag

    def pause_aware_stop_checker(self) -> Callable[[], bool]:
        platform = self.get_platform_name()

        def checker() -> bool:
            self._pause_gate.await_if_paused(
                platform, self.should_stop, lambda: self._playwright_manager.heartbeat(platform))
            return self.should_stop()

        return checker
