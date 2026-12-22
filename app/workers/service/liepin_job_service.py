"""猎聘任务服务（对应原 LiepinJobService）。"""
from __future__ import annotations

import logging
import math
import random
from typing import Optional

from app.workers.dto import JobProgressMessage
from app.workers.service.abstract_job_service import AbstractJobService, RoundOutcome, SummaryContext
from app.workers.service.boss_job_service import _fill_blocked, _make_progress_callback

log = logging.getLogger(__name__)

PLATFORM = "liepin"


class LiepinJobService(AbstractJobService):
    def __init__(self, playwright_manager, start_cooldown, task_state_store, pause_gate,
                 config_service=None, liepin_service=None, local_filter_service=None):
        super().__init__(playwright_manager, start_cooldown, task_state_store, pause_gate)
        self._config_service = config_service
        self._liepin_service = liepin_service
        self._local_filter_service = local_filter_service
        self.judged_job_ids = set()

    def _deps(self):
        from app import deps
        return deps

    def _cfg(self):
        return self._config_service or self._deps().get_config_service()

    def _liepin_svc(self):
        return self._liepin_service or self._deps().get_liepin_service()

    def platform_display_name(self) -> str:
        return "猎聘"

    def supports_daily_limit(self) -> bool:
        return True

    def log_prefix(self) -> str:
        return "猎聘"

    def obtain_page(self, progress):
        return self._playwright_manager.get_liepin_page()

    def pause_monitoring(self) -> None:
        self._playwright_manager.pause_liepin_monitoring()

    def resume_monitoring(self) -> None:
        self._playwright_manager.resume_liepin_monitoring()

    def load_config(self, progress):
        return self._cfg().get_liepin_config()

    def max_idle_rounds(self) -> int:
        try:
            from app.services.local_filter_service import LocalFilterService
            from app.workers.liepin.liepin import Liepin
            from app.workers.utils.search_combos import split_salary_values
            cfg = self._cfg().get_liepin_config()
            kw = len(cfg.keywords) if cfg.keywords else 0
            city = len(cfg.city_code) if cfg.city_code else 1
            # 2026-12-22：组合只按「关键词 × 城市」展开，其余维度交给本地判定与 AI
            total = max(1, kw * city)
            rounds_per_cycle = int(math.ceil(total / float(Liepin.MAX_COMBOS_PER_ROUND)))
            return max(self.MAX_IDLE_ROUNDS, rounds_per_cycle + 2)
        except Exception:
            return self.MAX_IDLE_ROUNDS

    def auto_continue_rest_ms(self) -> int:
        return 5 * 60_000 + random.random() * 4 * 60_000

    def before_execute(self) -> None:
        self.judged_job_ids = set(self._liepin_svc().list_delivered_job_ids())
        # 2026-12-22：合并 AI 已判定跳过的岗位（job_evaluation），跨轮不再重复点开/调 LLM
        try:
            skipped = self._deps().get_job_match_service().list_skipped_keys("liepin")
            for k in skipped or set():
                try:
                    self.judged_job_ids.add(int(str(k).strip()))
                except (TypeError, ValueError):
                    continue
        except Exception as exc:
            log.debug("猎聘合并已判定跳过集合失败（忽略）：%s", exc)
        log.info("猎聘去重集合初始化完成：%d 条已投递/已判定跳过岗位", len(self.judged_job_ids))
        # 2026-12-22：合并最近几天已见过的岗位（站点无"最新发布"排序，用本地已见集合做增量）
        try:
            from app.workers.liepin.liepin import Liepin as _Liepin
            seen = self._deps().get_seen_job_service().list_recent_keys("liepin", _Liepin.SEEN_SKIP_DAYS)
            for k in seen or set():
                try:
                    self.judged_job_ids.add(int(str(k).strip()))
                except (TypeError, ValueError):
                    continue
        except Exception as exc:
            log.debug("猎聘合并最近已见集合失败（忽略）：%s", exc)

    def run_one_round(self, page, config, progress) -> RoundOutcome:
        from app.workers.liepin.liepin import Liepin
        deps = self._deps()
        liepin = Liepin(
            liepin_service=self._liepin_svc(),
            blacklist_service=deps.get_blacklist_service(),
            cursor_service=deps.get_task_cursor_service(),
            local_filter_service=self._local_filter_service or deps.get_local_filter_service(),
            playwright_manager=self._playwright_manager,
            risk_config=deps.get_risk_config(),
        )
        liepin.page = page
        liepin.set_judged_job_ids(self.judged_job_ids)
        liepin.config = config
        liepin.progress_callback = _make_progress_callback(PLATFORM, progress)
        liepin.should_stop_callback = self.pause_aware_stop_checker()
        try:
            delivered = self._playwright_manager.call_on_playwright(PLATFORM, liepin.execute)
            outcome = RoundOutcome.of(int(delivered or 0))
            outcome.scanned = int(liepin.get_scanned_count() or 0)
            outcome.already_judged = int(liepin.get_already_judged_skips() or 0)
            outcome.reached_limit = bool(liepin.is_daily_limit_reached())
            outcome.stop_reason = liepin.get_stop_reason()
            _fill_blocked(outcome, liepin.is_account_blocked(), liepin.get_account_blocked_url(),
                          liepin.get_account_blocked_until())
            return outcome
        except Exception:
            if liepin.is_account_blocked():
                outcome = RoundOutcome.of(0)
                _fill_blocked(outcome, True, liepin.get_account_blocked_url(), liepin.get_account_blocked_until())
                outcome.fatal_message = "猎聘账号被限制访问（403），本次任务立即停止，请勿重启重试"
                return outcome
            raise

    def build_round_message(self, outcome: RoundOutcome) -> str:
        if outcome.delivered == 0 and outcome.scanned > 0:
            return f"本轮无新岗位，已扫描{outcome.scanned}个、发起0个聊天"
        return f"共发起{outcome.delivered}个聊天"

    def build_summary(self, ctx: SummaryContext) -> str:
        dedup_note = f"（另跳过{ctx.total_already_judged}个本轮已判定的岗位）" if ctx.total_already_judged > 0 else ""
        if ctx.stop_reason:
            return f"{ctx.stop_reason}（本次共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天{dedup_note}）"
        if ctx.blocked_hit:
            return (f"猎聘账号被限制访问（403），已停止（本次共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天）；"
                    f"已记 {ctx.cooldown_text} 封禁冷却，期间请勿重启重试")
        if ctx.limit_hit:
            return (f"猎聘提示今日投递已达上限，任务结束（本次共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天、"
                    f"扫描{ctx.total_scanned}个{dedup_note}）；等配额恢复后再启动")
        if ctx.stop_requested:
            return f"任务已手动停止，共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天{dedup_note}"
        if ctx.idle_hit:
            return (f"连续 {ctx.idle_rounds} 轮无新岗位可投，已自动收尾（本次共 {ctx.rounds_done} 轮、"
                    f"发起{ctx.total_delivered}个聊天、扫描{ctx.total_scanned}个{dedup_note}）")
        if ctx.total_delivered == 0:
            return f"本次共 {ctx.rounds_done} 轮、扫描{ctx.total_scanned}个{dedup_note}、发起0个聊天（岗位均不匹配筛选条件）"
        return (f"投递任务完成，共 {ctx.rounds_done} 轮、发起{ctx.total_delivered}个聊天、"
                f"扫描{ctx.total_scanned}个{dedup_note}")

    def after_delivery(self, page, config, progress) -> None:
        try:
            from app.workers.liepin.liepin import Liepin
            deps = self._deps()
            scanner = Liepin(
                liepin_service=self._liepin_svc(),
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
            log.warning("猎聘黑名单同步失败（不影响投递结果）: %s", exc)

    def add_status_extras(self, status) -> None:
        from app.workers.service.task_state_store import STATE_FINISHED, STATE_STOPPED
        last = self._task_state_store.last_run(PLATFORM)
        if last is not None:
            status["lastRunFinishedNaturally"] = STATE_FINISHED == last.state
            status["lastRunStoppedByUser"] = STATE_STOPPED == last.state

    def get_platform_name(self) -> str:
        return PLATFORM
