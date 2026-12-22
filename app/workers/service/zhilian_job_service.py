"""智联招聘任务服务（对应原 ZhilianJobService）。"""
from __future__ import annotations

import logging
import math

from app.workers.dto import JobProgressMessage
from app.workers.service.abstract_job_service import AbstractJobService, RoundOutcome, SummaryContext
from app.workers.service.boss_job_service import _fill_blocked, _make_progress_callback

log = logging.getLogger(__name__)

PLATFORM = "zhilian"


class ZhilianJobService(AbstractJobService):
    def __init__(self, playwright_manager, start_cooldown, task_state_store, pause_gate,
                 config_service=None, zhilian_service=None, local_filter_service=None):
        super().__init__(playwright_manager, start_cooldown, task_state_store, pause_gate)
        self._config_service = config_service
        self._zhilian_service = zhilian_service
        self._local_filter_service = local_filter_service

    def _deps(self):
        from app import deps
        return deps

    def _cfg(self):
        return self._config_service or self._deps().get_config_service()

    def _zhilian_svc(self):
        return self._zhilian_service or self._deps().get_zhilian_service()

    def max_idle_rounds(self) -> int:
        try:
            import re
            from app.services.local_filter_service import LocalFilterService
            from app.workers.utils.search_combos import split_salary_values
            from app.workers.zhilian.zhilian import ZhiLian
            cfg = self._cfg().get_zhilian_config()
            kw = len(cfg.keywords) if cfg.keywords else 0
            cities = cfg.city_code
            city = 1 if not cities or not cities.strip() else len(re.split(r"[,，]", cities))
            # 2026-12-22：经验/学历在 URL 上合并为多选参数，不再乘进组合数
            sal = max(1, len(split_salary_values(cfg.salary)))
            total = max(1, kw * city * sal)
            rounds = int(math.ceil(total / float(ZhiLian.MAX_COMBOS_PER_ROUND)))
            return max(self.MAX_IDLE_ROUNDS, rounds + 2)
        except Exception:
            return self.MAX_IDLE_ROUNDS

    def platform_display_name(self) -> str:
        return "智联招聘"

    def log_prefix(self) -> str:
        return "智联"

    def supports_daily_limit(self) -> bool:
        return True

    def obtain_page(self, progress):
        return self._playwright_manager.get_zhilian_page()

    def pause_monitoring(self) -> None:
        self._playwright_manager.pause_zhilian_monitoring()

    def resume_monitoring(self) -> None:
        self._playwright_manager.resume_zhilian_monitoring()

    def load_config(self, progress):
        return self._cfg().get_zhilian_config()

    def run_one_round(self, page, config, progress) -> RoundOutcome:
        from app.workers.zhilian.zhilian import ZhiLian
        deps = self._deps()
        zhilian = ZhiLian(
            zhilian_service=self._zhilian_svc(),
            blacklist_service=deps.get_blacklist_service(),
            cursor_service=deps.get_task_cursor_service(),
            local_filter_service=self._local_filter_service or deps.get_local_filter_service(),
            playwright_manager=self._playwright_manager,
            risk_config=deps.get_risk_config(),
        )
        zhilian.page = page
        zhilian.config = config
        zhilian.progress_callback = _make_progress_callback(PLATFORM, progress)
        zhilian.should_stop_callback = self.pause_aware_stop_checker()
        zhilian.prepare()
        try:
            delivered = self._playwright_manager.call_on_playwright(PLATFORM, zhilian.execute)
            outcome = RoundOutcome.of(int(delivered or 0))
            outcome.reached_limit = bool(zhilian.is_limit_reached())
            outcome.local_quota_reached = bool(zhilian.is_local_quota_reached())
            outcome.duplicate_skips = int(zhilian.get_already_delivered_skips() or 0)
            outcome.stop_reason = zhilian.get_stop_reason()
            _fill_blocked(outcome, zhilian.is_account_blocked(), zhilian.get_account_blocked_url(),
                          zhilian.get_account_blocked_until())
            return outcome
        except Exception:
            if zhilian.is_account_blocked():
                outcome = RoundOutcome.of(0)
                _fill_blocked(outcome, True, zhilian.get_account_blocked_url(), zhilian.get_account_blocked_until())
                outcome.fatal_message = "智联账号被限制访问（403），本次任务立即停止，请勿重启重试"
                return outcome
            raise

    def build_round_message(self, outcome: RoundOutcome) -> str:
        return (f"已投递{outcome.delivered}个后撞上今日上限" if outcome.reached_limit
                else f"投递{outcome.delivered}个职位")

    def build_summary(self, ctx: SummaryContext) -> str:
        if ctx.stop_reason:
            return f"{ctx.stop_reason}（本次共 {ctx.rounds_done} 轮、投递{ctx.total_delivered}个职位）"
        if ctx.blocked_hit:
            return (f"智联账号被限制访问（403），已停止（本次共 {ctx.rounds_done} 轮、投递{ctx.total_delivered}个职位）；"
                    f"已记 {ctx.cooldown_text} 封禁冷却，期间请勿重启重试")
        if ctx.limit_hit:
            return (f"已达设定的日投递上限（本地口径 100 个），任务收尾（本次共投递{ctx.total_delivered}个职位）"
                    if ctx.reach_local_quota else
                    f"智联提示今日投递已达上限，任务结束（本次共投递{ctx.total_delivered}个职位）")
        if ctx.stop_requested:
            return f"任务已手动停止，共 {ctx.rounds_done} 轮、投递{ctx.total_delivered}个职位"
        if ctx.idle_hit:
            if ctx.duplicate_skips > 0:
                return (f"连续 {ctx.idle_rounds} 轮无新岗位可投，已自动收尾（本次共 {ctx.rounds_done} 轮、"
                        f"投递{ctx.total_delivered}个；另有 {ctx.duplicate_skips} 个岗位此前已投递过，跳过）")
            return (f"连续 {ctx.idle_rounds} 轮无新岗位可投，已自动收尾（本次共 {ctx.rounds_done} 轮、"
                    f"投递{ctx.total_delivered}个职位）")
        if ctx.duplicate_skips > 0:
            return (f"投递任务完成，共 {ctx.rounds_done} 轮、共投递{ctx.total_delivered}个职位"
                    f"（另有 {ctx.duplicate_skips} 个此前已投递过，跳过）")
        return f"投递任务完成，共 {ctx.rounds_done} 轮、共投递{ctx.total_delivered}个职位"

    def after_delivery(self, page, config, progress) -> None:
        try:
            from app.workers.zhilian.zhilian import ZhiLian
            deps = self._deps()
            scanner = ZhiLian(
                zhilian_service=self._zhilian_svc(),
                blacklist_service=deps.get_blacklist_service(),
                cursor_service=deps.get_task_cursor_service(),
                local_filter_service=self._local_filter_service or deps.get_local_filter_service(),
                playwright_manager=self._playwright_manager,
                risk_config=deps.get_risk_config(),
            )
            scanner.page = page
            scanner.progress_callback = _make_progress_callback(PLATFORM, progress)
            scanner.should_stop_callback = lambda: False
            new_black = self._playwright_manager.call_on_playwright(PLATFORM, scanner.sync_blacklist_from_chats)
            if new_black and new_black > 0:
                progress(JobProgressMessage.info(PLATFORM, f"已自动加入黑名单：{new_black} 家公司"))
        except Exception as exc:
            log.warning("智联黑名单同步失败（不影响投递结果）: %s", exc)

    def get_platform_name(self) -> str:
        return PLATFORM
