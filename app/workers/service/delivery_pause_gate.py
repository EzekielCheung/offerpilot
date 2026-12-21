"""投递暂停闸门（断点续跑，对应原 DeliveryPauseGate）。"""
from __future__ import annotations

import logging
import threading
import time
from typing import Callable, Dict, Optional

log = logging.getLogger(__name__)

TICK_MS = 500


class DeliveryPauseGate:
    def __init__(self):
        self._paused: Dict[str, bool] = {}
        self._paused_since: Dict[str, int] = {}
        self._lock = threading.RLock()

    def pause(self, platform: str) -> None:
        with self._lock:
            first = self._paused_since.get(platform)
            if first is None:
                self._paused_since[platform] = int(time.time() * 1000)
            self._paused[platform] = True
        if first is None:
            log.info("[%s] 投递已暂停，任务将停在最近的检查点等待恢复（页面与进度保持原样）", platform)

    def resume(self, platform: str) -> None:
        if not self.is_paused(platform):
            return
        with self._lock:
            self._paused[platform] = False
            self._paused_since.pop(platform, None)
        log.info("[%s] 投递已恢复，从断点继续", platform)

    def is_paused(self, platform: str) -> bool:
        return bool(self._paused.get(platform))

    def paused_for_millis(self, platform: str) -> int:
        since = self._paused_since.get(platform)
        if since is None or not self.is_paused(platform):
            return 0
        return int(time.time() * 1000) - since

    def clear(self, platform: str) -> None:
        with self._lock:
            self._paused.pop(platform, None)
            self._paused_since.pop(platform, None)

    def await_if_paused(self, platform: str, should_stop: Optional[Callable[[], bool]] = None,
                        heartbeat: Optional[Callable[[], None]] = None) -> None:
        if not self.is_paused(platform):
            return
        log.info("[%s] 投递已在检查点暂停，等待用户恢复（期间持续打心跳，不会被判卡死）", platform)
        last_notice = 0
        while self.is_paused(platform):
            if should_stop is not None and should_stop():
                log.info("[%s] 暂停期间收到停止指令，放行 worker 走停止收尾", platform)
                return
            if heartbeat is not None:
                heartbeat()
            waited = self.paused_for_millis(platform)
            if waited - last_notice >= 30_000:
                log.info("[%s] 已暂停 %d 秒，等待恢复中", platform, waited // 1000)
                last_notice = waited
            time.sleep(TICK_MS / 1000.0)
        log.info("[%s] 暂停结束，从断点继续投递", platform)
