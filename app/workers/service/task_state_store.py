"""任务运行状态持久化（对应原 TaskStateStore）。"""
from __future__ import annotations

import logging
import threading
import time
from typing import Dict, Optional

from app.services.platform_state_store import PlatformStateStore, RunState

log = logging.getLogger(__name__)

STATE_RUNNING = "running"
STATE_FINISHED = "finished"
STATE_STOPPED = "stopped"
STATE_INTERRUPTED = "interrupted"


class TaskStateStore:
    def __init__(self, store=None):
        self._store = store
        self._interrupted_notified: Dict[str, bool] = {}
        self._lock = threading.Lock()

    def _st(self):
        if self._store is not None:
            return self._store
        from app import deps
        return deps.get_platform_state_store()

    def recover_stale_running_state(self) -> None:
        for platform in ("boss", "liepin", "zhilian"):
            try:
                st = self._read(platform)
                if st is None or st.state != STATE_RUNNING:
                    continue
                log.warning("[%s] 检测到上次任务停留在运行中（进程被重启打断），已改判为 interrupted", platform)
                self._write(platform, STATE_INTERRUPTED, st.startedAt, int(time.time() * 1000),
                            "上次任务被进程重启打断")
                self._interrupted_notified[platform] = True
            except Exception as exc:
                log.debug("[%s] 启动自检读取任务状态失败：%s", platform, exc)

    def mark_running(self, platform: str) -> None:
        try:
            self._write(platform, STATE_RUNNING, int(time.time() * 1000), 0, "")
            self._interrupted_notified.pop(platform, None)
        except Exception as exc:
            log.debug("[%s] 写入运行状态失败：%s", platform, exc)

    def mark_finished(self, platform: str, reason: str = "", state: str = STATE_FINISHED) -> None:
        try:
            st = self._read(platform)
            started_at = st.startedAt if st is not None and st.startedAt > 0 else int(time.time() * 1000)
            self._write(platform, state, started_at, int(time.time() * 1000), reason)
        except Exception as exc:
            log.debug("[%s] 写入结束状态失败：%s", platform, exc)

    def consume_interrupted_flag(self, platform: str) -> bool:
        with self._lock:
            return bool(self._interrupted_notified.pop(platform, False))

    def last_run(self, platform: str) -> Optional[RunState]:
        try:
            return self._read(platform)
        except Exception:
            return None

    def _write(self, platform: str, state: str, started_at: int, finished_at: int, reason: str) -> None:
        self._st().save_run_state(platform, state, started_at, finished_at, reason)

    def _read(self, platform: str) -> Optional[RunState]:
        src = self._st().read_run_state(platform)
        if src is None:
            return None
        return RunState(state=src.state, startedAt=src.startedAt, finishedAt=src.finishedAt, reason=src.reason)
