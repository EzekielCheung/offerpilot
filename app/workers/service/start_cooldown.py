"""启动冷却（对应原 StartCooldown）：启停冷却 + 封禁冷却。"""
from __future__ import annotations

import logging
import threading
import time
from typing import Callable, Dict, Optional

log = logging.getLogger(__name__)

COOLDOWN_MILLIS = 3 * 60 * 1000
RESTART_GAP_MILLIS = 45 * 1000
BAN_COOLDOWN_MILLIS = 8 * 60 * 60 * 1000
BAN_KEY_PREFIX = "BAN_COOLDOWN_"


class StartCooldown:
    def __init__(self, config_service=None, platform_state_store=None,
                 account_service=None, account_scope=None):
        self._config_service = config_service
        self._platform_state_store = platform_state_store
        self._account_service = account_service
        self._account_scope = account_scope
        self._last_start_at: Dict[str, int] = {}
        self._last_finish_at: Dict[str, int] = {}
        self._acquiring: Dict[str, bool] = {}
        self._ban_until: Dict[str, int] = {}
        self._lock = threading.RLock()

    def _deps(self):
        from app import deps
        return deps

    def _store(self):
        return self._platform_state_store or self._deps().get_platform_state_store()

    def _accounts(self):
        return self._account_service or self._deps().get_account_service()

    def _scope(self, platform: str) -> str:
        scope = self._account_scope
        if scope is None:
            try:
                scope = self._deps().get_account_scope()
            except Exception:
                return platform
        return scope.key(platform)

    # ---------------- 启停冷却 ----------------

    def acquire_and_wait(self, platform: str, platform_name: str,
                         should_stop: Optional[Callable[[], bool]] = None,
                         on_wait: Optional[Callable[[int], None]] = None) -> bool:
        with self._lock:
            if self._acquiring.get(platform):
                log.info("[%s] 已有启动流程在进行中，忽略这次重复启动请求", platform)
                return False
            self._acquiring[platform] = True
        try:
            ban_ms = self.ban_remaining_ms(platform)
            if ban_ms > 0:
                log.warning("[%s] 账号仍在封禁冷却期，拒绝启动：还需 %d 小时 %d 分钟",
                            platform, ban_ms // 3_600_000, (ban_ms // 60_000) % 60)
                return False

            wait_ms = self.remaining_wait_ms(platform)
            if wait_ms > 0:
                wait_sec = wait_ms // 1000
                log.info("[%s] 距上次启停太近，自动延后 %d 秒后启动（不拒绝，无需手动重试）", platform, wait_sec)
                if on_wait is not None:
                    try:
                        on_wait(wait_sec)
                    except Exception:
                        pass
                self._sleep_sliced(wait_ms, should_stop)
                if should_stop is not None and should_stop():
                    log.info("[%s] 等待冷却期间收到停止指令，放弃启动", platform)
                    self.release(platform)
                    return False
            self._last_start_at[self._scope(platform)] = int(time.time() * 1000)
            self._persist(platform)
            return True
        finally:
            self._acquiring.pop(platform, None)

    def _persist(self, platform: str) -> None:
        try:
            key = self._scope(platform)
            self._store().save_cooldown(
                platform,
                self._last_start_at.get(key, 0),
                self._last_finish_at.get(key, 0),
            )
        except Exception as exc:
            log.debug("[%s] 保存启停冷却失败（忽略）: %s", platform, exc)

    def _hydrate(self, platform: str) -> None:
        key = self._scope(platform)
        if key in self._last_start_at or key in self._last_finish_at:
            return
        try:
            row = self._store().read_cooldown(platform)
        except Exception:
            row = None
        if not row:
            return
        last_start, last_finish = row
        if last_start > 0:
            self._last_start_at[key] = last_start
        if last_finish > 0:
            self._last_finish_at[key] = last_finish

    def remaining_wait_ms(self, platform: str) -> int:
        now = int(time.time() * 1000)
        wait = 0
        key = self._scope(platform)
        self._hydrate(platform)
        last_start = self._last_start_at.get(key)
        if last_start is not None:
            elapsed = now - last_start
            if elapsed < COOLDOWN_MILLIS:
                wait = max(wait, COOLDOWN_MILLIS - elapsed)
        last_finish = self._last_finish_at.get(key)
        if last_finish is not None:
            elapsed = now - last_finish
            if elapsed < RESTART_GAP_MILLIS:
                wait = max(wait, RESTART_GAP_MILLIS - elapsed)
        return wait

    def _sleep_sliced(self, millis: int, should_stop: Optional[Callable[[], bool]]) -> None:
        deadline = time.time() + millis / 1000.0
        while time.time() < deadline:
            if should_stop is not None and should_stop():
                return
            time.sleep(min(1.0, max(0.001, deadline - time.time())))

    # ---------------- 封禁冷却 ----------------

    def mark_banned(self, platform: str, duration_ms: int, reason: str) -> None:
        ms = duration_ms if duration_ms and duration_ms > 0 else BAN_COOLDOWN_MILLIS
        until = int(time.time() * 1000) + ms
        self._store().save_ban(platform, until, reason)
        try:
            active = self._accounts().get_active(platform)
            if active is not None:
                self._accounts().mark_ban(active.get("id"), until, reason)
        except Exception as exc:
            log.debug("[%s] 更新账号封禁信息失败: %s", platform, exc)
        log.warning("[%s] 已记录封禁冷却：%d 小时后解除（原因：%s）", platform, ms // 3_600_000, reason)
        self._ban_until[self._scope(platform)] = until

    def ban_remaining_ms(self, platform: str) -> int:
        key = self._scope(platform)
        mem = self._ban_until.get(key)
        if mem is not None:
            remain = mem - int(time.time() * 1000)
            if remain > 0:
                return remain
            self._ban_until.pop(key, None)
        try:
            st = self._store().read_ban(platform)
            if st is None or st.untilTs <= 0:
                return 0
            remain = st.untilTs - int(time.time() * 1000)
            if remain > 0:
                self._ban_until[key] = st.untilTs
                return remain
            return 0
        except Exception as exc:
            log.debug("[%s] 读取封禁冷却失败（按无封禁处理）：%s", platform, exc)
            return 0

    def ban_reason(self, platform: str) -> Optional[str]:
        try:
            st = self._store().read_ban(platform)
            return st.reason if st is not None else None
        except Exception:
            return None

    def clear_ban(self, platform: str) -> None:
        self._ban_until.pop(self._scope(platform), None)
        self._store().clear_ban(platform)
        try:
            active = self._accounts().get_active(platform)
            if active is not None:
                self._accounts().mark_ban(active.get("id"), 0, "")
        except Exception as exc:
            log.debug("[%s] 清除账号封禁信息失败: %s", platform, exc)
        log.info("[%s] 封禁冷却已手动解除", platform)

    def acquire(self, platform: str, platform_name: str) -> Optional[str]:
        wait_ms = self.remaining_wait_ms(platform)
        if wait_ms > 0:
            remain_sec = wait_ms // 1000
            log.warning("[%s] 启动被冷却拦截：还需等待 %d 秒", platform, remain_sec)
            return f"{platform_name} 请 {remain_sec // 60} 分 {remain_sec % 60} 秒后再开始（频繁启停容易触发平台风控）"
        self._last_start_at[self._scope(platform)] = int(time.time() * 1000)
        self._persist(platform)
        return None

    def mark_finished(self, platform: str) -> None:
        self._last_finish_at[self._scope(platform)] = int(time.time() * 1000)
        self._persist(platform)

    def release(self, platform: str) -> None:
        self._last_start_at.pop(self._scope(platform), None)
        self._persist(platform)
