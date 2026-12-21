"""黑名单统一服务（对应原 BlacklistService，多平台共用 boss_blacklist 表）。"""
from __future__ import annotations

import logging
from typing import Any, Dict, List, Optional, Set

from app import db
from app.schemas import row_to_blacklist

log = logging.getLogger(__name__)

PLATFORM_BOSS = "boss"
PLATFORM_LIEPIN = "liepin"
PLATFORM_ZHILIAN = "zhilian"
TYPE_COMPANY = "company"
TYPE_RECRUITER = "recruiter"
TYPE_JOB = "job"
GLOBAL_PLATFORM = "all"
UNIFIED_VIEW = GLOBAL_PLATFORM

_UNIFIED_SCOPE = [GLOBAL_PLATFORM, PLATFORM_BOSS, PLATFORM_LIEPIN, PLATFORM_ZHILIAN]


def is_unified_view(platform: Optional[str]) -> bool:
    return platform is None or not platform.strip() or GLOBAL_PLATFORM == platform


def scope_of(platform: Optional[str]) -> List[str]:
    if is_unified_view(platform):
        return list(_UNIFIED_SCOPE)
    return [GLOBAL_PLATFORM, platform]


class BlacklistService:
    def __init__(self, db_path=None):
        self._db_path = db_path

    def _path(self):
        return self._db_path

    def get_values(self, platform: str, type_: Optional[str]) -> Set[str]:
        return {row["value"] for row in self.list(platform, type_) if row.get("value") is not None}

    def get_companies(self, platform: str) -> Set[str]:
        return self.get_values(platform, TYPE_COMPANY)

    def list(self, platform: Optional[str], type_: Optional[str] = None) -> List[Dict[str, Any]]:
        scope = scope_of(platform)
        placeholders = ",".join("?" for _ in scope)
        sql = f"SELECT * FROM boss_blacklist WHERE platform IN ({placeholders})"
        params: list[Any] = list(scope)
        if type_ is not None and type_.strip():
            sql += " AND type = ?"
            params.append(type_)
        sql += " ORDER BY id ASC"
        rows = [row_to_blacklist(r) for r in db.query_all(sql, params, path=self._path())]
        if is_unified_view(platform):
            return self._dedupe(rows)
        return rows

    @staticmethod
    def _dedupe(rows: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
        unique: Dict[str, Dict[str, Any]] = {}
        for row in rows:
            if row is None:
                continue
            key = f"{row.get('type')}\u0000{(row.get('value') or '').strip().lower()}"
            unique.setdefault(key, row)
        return list(unique.values())

    def list_all(self, platform: Optional[str]) -> List[Dict[str, Any]]:
        return self.list(platform, None)

    def add(self, platform: Optional[str], type_: Optional[str], value: Optional[str]) -> bool:
        if type_ is None or value is None:
            return False
        trimmed = value.strip()
        if not trimmed:
            return False
        if self.exists(platform, type_, trimmed):
            return False
        try:
            db.execute(
                "INSERT INTO boss_blacklist(platform, type, value, created_at, updated_at) "
                "VALUES(?,?,?,?,?)",
                (GLOBAL_PLATFORM, type_, trimmed, db.now_iso(), db.now_iso()), path=self._path())
            return True
        except Exception as exc:
            if "UNIQUE" in str(exc).upper():
                log.debug("黑名单已存在（并发插入）: %s %s %s", platform, type_, trimmed)
                return False
            raise

    def exists(self, platform: Optional[str], type_: Optional[str], value: Optional[str]) -> bool:
        if value is None:
            return False
        scope = scope_of(platform)
        placeholders = ",".join("?" for _ in scope)
        count = db.query_scalar(
            f"SELECT COUNT(*) FROM boss_blacklist WHERE platform IN ({placeholders}) "
            f"AND type = ? AND value = ?",
            (*scope, type_, value.strip()), default=0, path=self._path())
        return int(count or 0) > 0

    def remove_by_id(self, platform: Optional[str], row_id: Optional[int]) -> bool:
        if row_id is None:
            return False
        scope = scope_of(platform)
        placeholders = ",".join("?" for _ in scope)
        if not is_unified_view(platform):
            return db.execute(
                f"DELETE FROM boss_blacklist WHERE platform IN ({placeholders}) AND id = ?",
                (*scope, row_id), path=self._path()) > 0

        hit = db.query_one(
            f"SELECT * FROM boss_blacklist WHERE platform IN ({placeholders}) AND id = ?",
            (*scope, row_id), path=self._path())
        if not hit:
            return False
        type_ = hit.get("type")
        value = (hit.get("value") or "").strip()
        sql = f"DELETE FROM boss_blacklist WHERE platform IN ({placeholders})"
        params: list[Any] = list(scope)
        if type_ is not None:
            sql += " AND type = ?"
            params.append(type_)
        sql += " AND lower(trim(value)) = ?"
        params.append(value.lower())
        return db.execute(sql, params, path=self._path()) > 0

    def remove(self, platform: Optional[str], type_: Optional[str], value: Optional[str]) -> bool:
        if value is None:
            return False
        scope = scope_of(platform)
        placeholders = ",".join("?" for _ in scope)
        return db.execute(
            f"DELETE FROM boss_blacklist WHERE platform IN ({placeholders}) "
            f"AND type = ? AND value = ?",
            (*scope, type_, value.strip()), path=self._path()) > 0
