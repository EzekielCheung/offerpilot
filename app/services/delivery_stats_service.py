"""首页仪表盘数据来源（对应原 DeliveryStatsService）。"""
from __future__ import annotations

import logging
import time
from datetime import date, datetime, timedelta
from typing import Any, Dict

from app import db

log = logging.getLogger(__name__)


class DeliveryStatsService:
    PLATFORMS = [("boss", "Boss直聘"), ("liepin", "猎聘"), ("zhilian", "智联招聘")]

    def __init__(self, task_state_store=None, live_activity_store=None,
                 boss_job_service=None, liepin_job_service=None, zhilian_job_service=None,
                 db_path=None):
        self._task_state_store = task_state_store
        self._live_activity_store = live_activity_store
        self._boss_job_service = boss_job_service
        self._liepin_job_service = liepin_job_service
        self._zhilian_job_service = zhilian_job_service
        self._db_path = db_path

    def _path(self):
        return self._db_path

    def _deps(self):
        from app import deps
        return deps

    def _task_state(self):
        return self._task_state_store or self._deps().get_task_state_store()

    def _live_activity(self):
        return self._live_activity_store or self._deps().get_live_activity_store()

    def _is_running(self, platform: str) -> bool:
        try:
            if platform == "boss":
                svc = self._boss_job_service or self._deps().get_boss_job_service()
            elif platform == "liepin":
                svc = self._liepin_job_service or self._deps().get_liepin_job_service()
            elif platform == "zhilian":
                svc = self._zhilian_job_service or self._deps().get_zhilian_job_service()
            else:
                return False
            return bool(svc.is_running())
        except Exception:
            return False

    def overview(self) -> Dict[str, Any]:
        today = date.today()
        day = today.isoformat()
        day_start = int(datetime(today.year, today.month, today.day).timestamp() * 1000)
        day_end = int((datetime(today.year, today.month, today.day) + timedelta(days=1)).timestamp() * 1000)

        today_by_platform = {
            "boss": self._count(
                "SELECT COUNT(*) FROM boss_data WHERE delivery_status IN ('已投递', '重复沟通') "
                "AND substr(updated_at, 1, 10) = ?", day),
            "liepin": self._count(
                "SELECT COUNT(*) FROM liepin_data WHERE delivered = 1 AND ("
                " substr(update_time, 1, 10) = ?"
                " OR (typeof(update_time) IN ('integer', 'real') AND update_time >= ? AND update_time < ?))",
                day, day_start, day_end),
            "zhilian": self._count(
                "SELECT COUNT(*) FROM zhilian_data WHERE delivery_status = '已投递' "
                "AND substr(update_time, 1, 10) = ?", day),
        }
        total_by_platform = {
            "boss": self._count(
                "SELECT COUNT(*) FROM boss_data WHERE delivery_status IN ('已投递', '重复沟通')"),
            "liepin": self._count("SELECT COUNT(*) FROM liepin_data WHERE delivered = 1"),
            "zhilian": self._count(
                "SELECT COUNT(*) FROM zhilian_data WHERE delivery_status = '已投递'"),
        }

        any_running = False
        platforms: Dict[str, Any] = {}
        for pid, name in self.PLATFORMS:
            running = self._is_running(pid)
            any_running = any_running or running
            platforms[pid] = self._platform_status(pid, name, running)

        return {
            "today": self._bucket(today_by_platform),
            "total": self._bucket(total_by_platform),
            "platforms": platforms,
            "running": any_running,
            "timestamp": int(time.time() * 1000),
        }

    @staticmethod
    def _bucket(by_platform: Dict[str, int]) -> Dict[str, Any]:
        total = sum(int(v or 0) for v in by_platform.values())
        return {"total": total, "byPlatform": by_platform}

    def _platform_status(self, pid: str, name: str, running: bool) -> Dict[str, Any]:
        status: Dict[str, Any] = {"name": name, "isRunning": running}
        try:
            last = self._task_state().last_run(pid)
            if last is not None:
                status["lastRunState"] = last.state
                status["lastRunStartedAt"] = last.startedAt
                status["lastRunFinishedAt"] = last.finishedAt
                status["lastRunReason"] = last.reason
        except Exception as exc:
            log.debug("[%s] 读取上次运行状态失败: %s", pid, exc)
        try:
            status["activity"] = self._live_activity().snapshot(pid)
        except Exception:
            status["activity"] = None
        return status

    def _count(self, sql: str, *args: Any) -> int:
        try:
            return int(db.query_scalar(sql, args, default=0, path=self._path()) or 0)
        except Exception as exc:
            log.debug("投递计数失败（按 0 处理）：%s", exc)
            return 0
