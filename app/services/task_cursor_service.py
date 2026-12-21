"""任务游标持久化（对应原 TaskCursorService）。"""
from __future__ import annotations

import logging
import threading

from app import db

log = logging.getLogger(__name__)


class TaskCursorService:
    def __init__(self, db_path=None):
        self._db_path = db_path
        self._table_ready = False
        self._lock = threading.Lock()

    def _path(self):
        return self._db_path

    def _ensure_table(self) -> None:
        if self._table_ready:
            return
        with self._lock:
            if self._table_ready:
                return
            try:
                db.execute(
                    "CREATE TABLE IF NOT EXISTS task_cursor ("
                    " name TEXT PRIMARY KEY,"
                    " value INTEGER NOT NULL DEFAULT 0,"
                    " updated_at TEXT)", path=self._path())
            except Exception as exc:
                log.warning("[游标] 建表失败（查询将降级为默认值）: %s", exc)
            finally:
                self._table_ready = True

    def get(self, name: str, default_value: int) -> int:
        self._ensure_table()
        try:
            row = db.query_one("SELECT value FROM task_cursor WHERE name = ?", (name,), path=self._path())
            if row is not None:
                return int(row.get("value") or 0)
        except Exception as exc:
            log.debug("[游标] 读取 %s(%s) 失败，用默认值: %s", name, default_value, exc)
        return default_value

    def set(self, name: str, value: int) -> None:
        self._ensure_table()
        try:
            db.execute(
                "INSERT INTO task_cursor(name, value, updated_at) "
                "VALUES(?, ?, datetime('now','localtime')) "
                "ON CONFLICT(name) DO UPDATE SET "
                "value = excluded.value, updated_at = excluded.updated_at",
                (name, int(value)), path=self._path())
        except Exception as exc:
            log.debug("[游标] 写入 %s=%s 失败: %s", name, value, exc)
