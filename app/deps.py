"""依赖容器：懒加载各单例服务/组件。

对应原 Spring 的单例 Bean 管理。模块内部通过 `from app import deps` 获取依赖，
避免循环导入；测试可直接实例化具体类并传入临时数据库路径。
"""
from __future__ import annotations

import threading
from typing import Any, Optional

_lock = threading.RLock()
_singletons: dict[str, Any] = {}


def _get(key: str, factory):
    obj = _singletons.get(key)
    if obj is None:
        with _lock:
            obj = _singletons.get(key)
            if obj is None:
                obj = factory()
                _singletons[key] = obj
    return obj


def reset() -> None:
    """清空所有单例（测试用）。"""
    with _lock:
        _singletons.clear()


# ---------------- 应用服务 ----------------

def get_account_service():
    from app.services.account_service import AccountService
    return _get("account_service", AccountService)


def get_account_scope():
    from app.services.account_scope import AccountScope
    return _get("account_scope", lambda: AccountScope(get_account_service()))


def get_blacklist_service():
    from app.services.blacklist_service import BlacklistService
    return _get("blacklist_service", BlacklistService)


def get_cookie_service():
    from app.services.cookie_service import CookieService
    return _get("cookie_service", lambda: CookieService(get_account_service()))


def get_boss_service():
    from app.services.boss_service import BossService
    return _get("boss_service", lambda: BossService(
        account_scope=get_account_scope(), blacklist_service=get_blacklist_service()))


def get_liepin_service():
    from app.services.liepin_service import LiepinService
    return _get("liepin_service", LiepinService)


def get_zhilian_service():
    from app.services.zhilian_service import ZhilianService
    return _get("zhilian_service", lambda: ZhilianService(account_scope=get_account_scope()))


def get_local_filter_service():
    from app.services.local_filter_service import LocalFilterService
    return _get("local_filter_service", LocalFilterService)


def get_config_service():
    from app.services.config_service import ConfigService
    return _get("config_service", lambda: ConfigService(
        liepin_service=get_liepin_service(),
        boss_service=get_boss_service(),
        zhilian_service=get_zhilian_service(),
        blacklist_service=get_blacklist_service(),
    ))


def get_platform_state_store():
    from app.services.platform_state_store import PlatformStateStore
    return _get("platform_state_store", lambda: PlatformStateStore(
        config_service=get_config_service(), account_scope=get_account_scope()))


def get_task_cursor_service():
    from app.services.task_cursor_service import TaskCursorService
    return _get("task_cursor_service", TaskCursorService)


def get_boss_resume_image_service():
    from app.services.boss_resume_image_service import BossResumeImageService
    return _get("boss_resume_image_service", BossResumeImageService)


def get_delivery_stats_service():
    from app.services.delivery_stats_service import DeliveryStatsService
    return _get("delivery_stats_service", lambda: DeliveryStatsService(
        task_state_store=get_task_state_store(),
        live_activity_store=get_live_activity_store(),
        boss_job_service=get_boss_job_service(),
        liepin_job_service=get_liepin_job_service(),
        zhilian_job_service=get_zhilian_job_service(),
    ))


# ---------------- Worker 基础组件 ----------------

def get_risk_config():
    from app.workers.utils.risk_config import RiskConfig
    return _get("risk_config", lambda: RiskConfig(get_config_service()))


def get_seen_job_service():
    from app.services.seen_job_service import SeenJobService
    return _get("seen_job_service", SeenJobService)


def get_combo_stats_service():
    from app.services.combo_stats_service import ComboStatsService
    return _get("combo_stats_service", ComboStatsService)


def get_delivery_pause_gate():
    from app.workers.service.delivery_pause_gate import DeliveryPauseGate
    return _get("delivery_pause_gate", DeliveryPauseGate)


def get_live_activity_store():
    from app.workers.service.live_activity_store import LiveActivityStore
    return _get("live_activity_store", LiveActivityStore)


def get_start_cooldown():
    from app.workers.service.start_cooldown import StartCooldown
    return _get("start_cooldown", lambda: StartCooldown(
        config_service=get_config_service(),
        platform_state_store=get_platform_state_store(),
        account_service=get_account_service(),
        account_scope=get_account_scope(),
    ))


def get_task_state_store():
    from app.workers.service.task_state_store import TaskStateStore
    return _get("task_state_store", lambda: TaskStateStore(get_platform_state_store()))


# ---------------- AI 简历与匹配服务 ----------------

def get_resume_service():
    from app.services.resume_service import ResumeService
    return _get("resume_service", ResumeService)


def get_job_match_service():
    from app.services.job_match_service import JobMatchService
    return _get("job_match_service", lambda: JobMatchService(resume_service=get_resume_service()))


def get_pending_job_service():
    from app.services.pending_job_service import PendingJobService
    return _get("pending_job_service", lambda: PendingJobService(match_service=get_job_match_service()))


def get_manual_delivery_service():
    from app.services.manual_delivery_service import ManualDeliveryService
    return _get("manual_delivery_service", lambda: ManualDeliveryService(playwright_manager=get_playwright_manager()))


# ---------------- 浏览器管理器与任务服务 ----------------

def get_playwright_manager():
    from app.workers.manager.playwright_manager import PlaywrightManager
    return _get("playwright_manager", lambda: PlaywrightManager(
        cookie_service=get_cookie_service(), account_service=get_account_service()))


def get_boss_job_service():
    from app.workers.service.boss_job_service import BossJobService
    return _get("boss_job_service", lambda: BossJobService(
        playwright_manager=get_playwright_manager(),
        start_cooldown=get_start_cooldown(),
        task_state_store=get_task_state_store(),
        pause_gate=get_delivery_pause_gate(),
        config_service=get_config_service(),
        boss_service=get_boss_service(),
        local_filter_service=get_local_filter_service(),
    ))


def get_liepin_job_service():
    from app.workers.service.liepin_job_service import LiepinJobService
    return _get("liepin_job_service", lambda: LiepinJobService(
        playwright_manager=get_playwright_manager(),
        start_cooldown=get_start_cooldown(),
        task_state_store=get_task_state_store(),
        pause_gate=get_delivery_pause_gate(),
        config_service=get_config_service(),
        liepin_service=get_liepin_service(),
        local_filter_service=get_local_filter_service(),
    ))


def get_zhilian_job_service():
    from app.workers.service.zhilian_job_service import ZhilianJobService
    return _get("zhilian_job_service", lambda: ZhilianJobService(
        playwright_manager=get_playwright_manager(),
        start_cooldown=get_start_cooldown(),
        task_state_store=get_task_state_store(),
        pause_gate=get_delivery_pause_gate(),
        config_service=get_config_service(),
        zhilian_service=get_zhilian_service(),
        local_filter_service=get_local_filter_service(),
    ))


# ---------------- SSE 通道 ----------------

def get_boss_progress_registry():
    from app.services.sse_registry import SseEmitterRegistry
    return _get("boss_progress_registry", lambda: SseEmitterRegistry("boss-progress"))


def get_login_status_registry():
    from app.services.sse_registry import SseEmitterRegistry
    return _get("login_status_registry", lambda: SseEmitterRegistry("login-status"))
