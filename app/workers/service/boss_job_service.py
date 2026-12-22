"""Boss直聘任务服务（对应原 BossJobService）。"""

from __future__ import annotations

import logging
import threading
import time
from typing import Callable, Optional

from app.workers.dto import JobProgressMessage
from app.workers.service.abstract_job_service import AbstractJobService, RoundOutcome, SummaryContext

log = logging.getLogger(__name__)

PLATFORM = "boss"
FORCE_RESET_GRACE_MS = 15_000


class BossJobService(AbstractJobService):
    def __init__(
        self,
        playwright_manager,
        start_cooldown,
        task_state_store,
        pause_gate,
        config_service=None,
        boss_service=None,
        local_filter_service=None,
    ):
        super().__init__(playwright_manager, start_cooldown, task_state_store, pause_gate)
        self._config_service = config_service
        self._boss_service = boss_service
        self._local_filter_service = local_filter_service
        self.chatted_encrypt_ids = set()

    def _deps(self):
        from app import deps

        return deps

    def _cfg(self):
        return self._config_service or self._deps().get_config_service()

    def _boss_svc(self):
        return self._boss_service or self._deps().get_boss_service()

    def max_idle_rounds(self) -> int:
        try:
            from app.workers.boss.boss import Boss
            from app.workers.utils.constant import UNLIMITED_CODE

            cfg = self._cfg().get_boss_config()
            kw = len(cfg.keywords) if cfg.keywords else 0
            city = len(cfg.city_code) if cfg.city_code else 1
            # 2026-12-22：组合只按「关键词 × 城市」展开，经验/学历/薪资交给本地判定与 AI
            total = max(1, kw * city)
            import math

            rounds = int(math.ceil(total / float(Boss.MAX_COMBOS_PER_ROUND)))
            return max(self.MAX_IDLE_ROUNDS, rounds + 2)
        except Exception:
            return self.MAX_IDLE_ROUNDS

    def platform_display_name(self) -> str:
        return "Boss直聘"

    def log_prefix(self) -> str:
        return "Boss"

    def supports_daily_limit(self) -> bool:
        return True

    def check_start_precondition(self) -> Optional[str]:
        ban_ms = self._start_cooldown.ban_remaining_ms(PLATFORM)
        if ban_ms <= 0:
            return None
        reason = self._start_cooldown.ban_reason(PLATFORM)
        msg = (
            f"Boss账号处于封禁冷却期，还需 {ban_ms // 3_600_000} 小时 {(ban_ms // 60_000) % 60} 分钟"
            f"（原因：{reason if reason and str(reason).strip() else '账号被限制访问'}）。"
            f"期间不会发起任何投递，请勿反复点开始"
        )
        log.warning("[%s] 拒绝启动：%s", PLATFORM, msg)
        return msg

    def before_execute(self) -> None:
        self.chatted_encrypt_ids = set(self._boss_svc().list_chatted_encrypt_ids())
        log.info("Boss 已沟通岗位去重集合初始化完成：%d 条", len(self.chatted_encrypt_ids))

    def obtain_page(self, progress):
        return self._playwright_manager.get_boss_page()

    def pause_monitoring(self) -> None:
        self._playwright_manager.pause_boss_monitoring()

    def resume_monitoring(self) -> None:
        self._playwright_manager.resume_boss_monitoring()

    def load_config(self, progress):
        return self._cfg().get_boss_config()

    def run_one_round(self, page, config, progress) -> RoundOutcome:
        from app.workers.boss.boss import Boss

        deps = self._deps()
        boss = Boss(
            boss_service=self._boss_svc(),
            cursor_service=deps.get_task_cursor_service(),
            playwright_manager=self._playwright_manager,
            risk_config=deps.get_risk_config(),
            local_filter_service=self._local_filter_service or deps.get_local_filter_service(),
        )
        boss.page = page
        boss.set_chatted_encrypt_ids(self.chatted_encrypt_ids)
        boss.config = config
        boss.progress_callback = _make_progress_callback(PLATFORM, progress)
        boss.should_stop_callback = self.pause_aware_stop_checker()
        boss.prepare()
        try:
            delivered = self._playwright_manager.call_on_playwright(PLATFORM, boss.execute)
            outcome = RoundOutcome.of(int(delivered or 0))
            outcome.reached_limit = bool(boss.is_daily_limit_reached())
            outcome.local_quota_reached = bool(getattr(boss, "is_local_quota_reached", lambda: False)())
            outcome.already_judged = int(boss.get_pre_skipped_already_chat() or 0)
            _fill_blocked(
                outcome, boss.is_account_blocked(), boss.get_account_blocked_url(), boss.get_account_blocked_until()
            )
            return outcome
        except Exception:
            if boss.is_account_blocked():
                outcome = RoundOutcome.of(0)
                _fill_blocked(outcome, True, boss.get_account_blocked_url(), boss.get_account_blocked_until())
                outcome.fatal_message = "Boss账号被限制访问（403），本次任务立即停止，请勿重启重试"
                return outcome
            raise

    def build_round_message(self, outcome: RoundOutcome) -> str:
        if outcome.reached_limit:
            return f"已发起{outcome.delivered}个聊天后撞上今日上限"
        return f"发起{outcome.delivered}个聊天"

    def build_summary(self, ctx: SummaryContext) -> str:
        dedup_note = (
            f"（另跳过{ctx.total_already_judged}个已沟通岗位，未打开详情页）" if ctx.total_already_judged > 0 else ""
        )
        if ctx.stop_reason:
            return f"{ctx.stop_reason}（本次共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天{dedup_note}）"
        if ctx.blocked_hit:
            return (
                f"Boss账号被限制访问（403），已停止（本次共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天）；"
                f"已记 {ctx.cooldown_text} 封禁冷却，期间请勿重启重试"
            )
        if ctx.limit_hit:
            return (
                f"已达设定的日投递上限（本地口径 150 个），任务收尾（本次共发起{ctx.total_delivered}个聊天）"
                if ctx.reach_local_quota
                else f"Boss今日沟通次数已达上限，任务结束（本次共发起{ctx.total_delivered}个聊天）"
            )
        if ctx.stop_requested:
            return f"任务已手动停止，共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天{dedup_note}"
        if ctx.idle_hit:
            return (
                f"连续 {ctx.idle_rounds} 轮无新岗位可投，已自动收尾（本次共 {ctx.rounds_done} 轮、"
                f"发起{ctx.total_delivered}个聊天{dedup_note}）"
            )
        return f"投递任务完成，共 {ctx.rounds_done} 轮、共发起{ctx.total_delivered}个聊天{dedup_note}"

    def after_delivery(self, page, config, progress) -> None:
        """投递结束后扫描聊天记录：只把 HR 明确拒绝的公司加入黑名单。"""
        try:
            from app.workers.boss.boss import Boss

            deps = self._deps()
            scanner = Boss(
                boss_service=self._boss_svc(),
                cursor_service=deps.get_task_cursor_service(),
                playwright_manager=self._playwright_manager,
                risk_config=deps.get_risk_config(),
                local_filter_service=self._local_filter_service or deps.get_local_filter_service(),
                match_service=deps.get_job_match_service(),
            )
            scanner.page = page
            scanner.progress_callback = _make_progress_callback(PLATFORM, progress)
            scanner.should_stop_callback = lambda: False
            self._playwright_manager.call_on_playwright(PLATFORM, scanner.update_blacklist_from_chats)
        except Exception as exc:
            log.warning("Boss 聊天记录黑名单扫描失败（不影响投递结果）: %s", exc)

    def after_stop_signal(self) -> None:
        def watchdog():
            deadline = time.time() + FORCE_RESET_GRACE_MS / 1000.0
            while self._is_running and time.time() < deadline:
                time.sleep(0.5)
            if self._is_running and self.stop_requested:
                log.warning(
                    "Boss投递任务在 %d 秒内未响应停止指令，强制复位运行状态（后台可能仍有残留操作）",
                    FORCE_RESET_GRACE_MS // 1000,
                )
                self._is_running = False
                self.running_since = 0
                try:
                    self._playwright_manager.resume_boss_monitoring()
                except Exception:
                    pass

        threading.Thread(target=watchdog, name="boss-stop-watchdog", daemon=True).start()

    def add_status_extras(self, status) -> None:
        ban_ms = self._start_cooldown.ban_remaining_ms(PLATFORM)
        status["banRemainingMs"] = ban_ms
        status["banRemainingHours"] = ban_ms // 3_600_000
        status["banned"] = ban_ms > 0
        if ban_ms > 0:
            status["banReason"] = self._start_cooldown.ban_reason(PLATFORM)

    def get_platform_name(self) -> str:
        return PLATFORM


def _make_progress_callback(platform: str, progress: Callable[[JobProgressMessage], None]):
    def callback(message: str, current=None, total=None) -> None:
        if current is not None and total is not None:
            progress(JobProgressMessage.progress(platform, message, int(current), int(total)))
        else:
            progress(JobProgressMessage.info(platform, message))

    return callback


def _fill_blocked(outcome: RoundOutcome, blocked: bool, detail, until) -> None:
    if blocked:
        outcome.blocked = True
        outcome.blocked_detail = detail
        outcome.blocked_until = int(until or 0)
