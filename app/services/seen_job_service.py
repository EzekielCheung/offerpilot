"""已见岗位缓存：站点没有"最新发布"排序时，用本地已见集合实现增量扫描。

默认排序下搜索首页常年是同一批岗位；记录最近 N 天已经处理过的岗位，
后续轮次/组合再次遇到时直接跳过，只处理新出现的岗位。
"""
from __future__ import annotations

import logging
from datetime import datetime, timedelta
from typing import Iterable, Optional, Set

from app import db

log = logging.getLogger(__name__)


class SeenJobService:
    def __init__(self, db_path=None):
        self._db_path = db_path

    def _path(self):
        return self._db_path

    def ensure_tables(self) -> None:
        try:
            db.execute(
                "CREATE TABLE IF NOT EXISTS seen_jobs ("
                " platform TEXT NOT NULL,"
                " job_key TEXT NOT NULL,"
                " job_title TEXT,"
                " company_name TEXT,"
                " first_seen_at TEXT,"
                " last_seen_at TEXT,"
                " skip_reason TEXT,"
                " PRIMARY KEY(platform, job_key)"
                ")", path=self._path())
            db.execute(
                "CREATE INDEX IF NOT EXISTS idx_seen_jobs_platform_seen "
                "ON seen_jobs(platform, last_seen_at)", path=self._path())
        except Exception as exc:
            log.warning("[已见岗位] 建表失败：%s", exc)

    def list_recent_keys(self, platform: str, days: float = 3.0) -> Set[str]:
        """返回最近 days 天内见过的岗位 key 集合。"""
        p = str(platform or "").strip().lower()
        keys: Set[str] = set()
        try:
            since = (datetime.now() - timedelta(days=max(0.0, float(days)))).isoformat()
            rows = db.query_all(
                "SELECT job_key FROM seen_jobs WHERE platform=? AND last_seen_at >= ?",
                (p, since), path=self._path())
            for r in rows or []:
                k = str(r.get("job_key") or "").strip()
                if k:
                    keys.add(k)
        except Exception as exc:
            log.debug("[已见岗位] 读取最近已见集合失败（忽略）: %s", exc)
        return keys

    def mark_seen(self, platform: str, job_key: str, job_title: str = "",
                  company_name: str = "", skip_reason: str = "") -> None:
        """记录/刷新一个岗位的最近可见时间（已存在则更新 last_seen_at，不重置 first_seen_at）。"""
        p = str(platform or "").strip().lower()
        k = str(job_key or "").strip()
        if not p or not k:
            return
        now = db.now_iso()
        try:
            db.execute(
                "INSERT INTO seen_jobs(platform, job_key, job_title, company_name, "
                "first_seen_at, last_seen_at, skip_reason) VALUES(?,?,?,?,?,?,?) "
                "ON CONFLICT(platform, job_key) DO UPDATE SET "
                "last_seen_at=excluded.last_seen_at, skip_reason=excluded.skip_reason, "
                "job_title=excluded.job_title, company_name=excluded.company_name",
                (p, k, str(job_title or ""), str(company_name or ""), now, now, str(skip_reason or "")),
                path=self._path())
        except Exception as exc:
            log.debug("[已见岗位] 写入失败（忽略）: %s", exc)

    def mark_seen_many(self, platform: str, keys: Iterable[str], skip_reason: str = "") -> None:
        for k in keys or []:
            self.mark_seen(platform, k, skip_reason=skip_reason)
