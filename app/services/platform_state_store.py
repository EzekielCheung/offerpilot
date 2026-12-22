"""平台运行状态的结构化存储（对应原 PlatformStateStore）。

专表：platform_run_state（任务状态）、platform_ban（封禁冷却）、platform_cooldown（启停冷却）、platform_risk_state（账号级风控运行态）。
"""
from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Any, Dict, Optional

from app import db

log = logging.getLogger(__name__)


@dataclass
class RunState:
    state: str = ""
    startedAt: int = 0
    finishedAt: int = 0
    reason: str = ""


@dataclass
class BanState:
    untilTs: int = 0
    reason: str = ""


class PlatformStateStore:
    def __init__(self, config_service=None, account_scope=None, db_path=None):
        self._config_service = config_service
        self._account_scope = account_scope
        self._db_path = db_path

    def _path(self):
        return self._db_path

    def _config(self):
        if self._config_service is not None:
            return self._config_service
        from app import deps
        return deps.get_config_service()

    def resolve_scope(self, platform: str) -> str:
        """返回 platform 当前账号作用域 key（供需要固定作用域的调用方使用）。"""
        return self._scope(platform)

    def _scope(self, platform: str) -> str:
        if self._account_scope is not None:
            return self._account_scope.key(platform)
        from app import deps
        try:
            return deps.get_account_scope().key(platform)
        except Exception:
            return platform

    def init(self) -> None:
        try:
            db.execute(
                "CREATE TABLE IF NOT EXISTS platform_run_state ("
                "platform TEXT PRIMARY KEY, "
                "state TEXT NOT NULL, "
                "started_at INTEGER NOT NULL DEFAULT 0, "
                "finished_at INTEGER NOT NULL DEFAULT 0, "
                "reason TEXT NOT NULL DEFAULT '')", path=self._path())
            db.execute(
                "CREATE TABLE IF NOT EXISTS platform_ban ("
                "platform TEXT PRIMARY KEY, "
                "until_ts INTEGER NOT NULL DEFAULT 0, "
                "reason TEXT NOT NULL DEFAULT '')", path=self._path())
            db.execute(
                "CREATE TABLE IF NOT EXISTS platform_cooldown ("
                "platform TEXT PRIMARY KEY, "
                "last_start_at INTEGER NOT NULL DEFAULT 0, "
                "last_finish_at INTEGER NOT NULL DEFAULT 0)", path=self._path())
            # 账号级风控运行态：降速倍率、连续成功计数、最近 60 分钟投递时间戳
            db.execute(
                "CREATE TABLE IF NOT EXISTS platform_risk_state ("
                "platform TEXT PRIMARY KEY, "
                "slowdown_factor REAL NOT NULL DEFAULT 1.0, "
                "success_since_slowdown INTEGER NOT NULL DEFAULT 0, "
                "delivery_timestamps TEXT NOT NULL DEFAULT '[]', "
                "updated_at TEXT NOT NULL DEFAULT '')", path=self._path())
            self.migrate_legacy()
            log.info("平台状态表已就绪（platform_run_state / platform_ban / platform_cooldown / platform_risk_state）")
        except Exception as exc:
            log.warning("平台状态表初始化失败，沿用旧 config 存储: %s", exc)

    def migrate_legacy(self) -> None:
        for platform in ("boss", "liepin", "zhilian"):
            try:
                raw = self._config().get_config_value(f"TASK_STATE_{platform}")
                if raw and raw.strip():
                    count = db.query_scalar(
                        "SELECT COUNT(*) FROM platform_run_state WHERE platform=?",
                        (self._scope(platform),), default=0, path=self._path())
                    if not count:
                        parts = raw.split("|", 3)
                        self.save_run_state(
                            platform,
                            parts[0] if len(parts) > 0 else "",
                            _parse_long(parts[1]) if len(parts) > 1 else 0,
                            _parse_long(parts[2]) if len(parts) > 2 else 0,
                            parts[3] if len(parts) > 3 else "",
                        )
                        log.info("[%s] 已迁移旧任务状态到结构化表", platform)
                ban_raw = self._config().get_config_value(f"BAN_COOLDOWN_{platform}")
                if ban_raw and ban_raw.strip():
                    c = db.query_scalar(
                        "SELECT COUNT(*) FROM platform_ban WHERE platform=?",
                        (self._scope(platform),), default=0, path=self._path())
                    if not c:
                        bp = ban_raw.split("|", 1)
                        self.save_ban(platform, _parse_long(bp[0]) if len(bp) > 0 else 0,
                                      bp[1] if len(bp) > 1 else "")
                        log.info("[%s] 已迁移旧封禁冷却到结构化表", platform)
            except Exception as exc:
                log.warning("[%s] 迁移旧状态失败（忽略，不影响启动）: %s", platform, exc)

    # ----- 任务状态 -----

    def save_run_state(self, platform: str, state: str, started_at: int, finished_at: int, reason: str) -> None:
        try:
            db.execute(
                "INSERT OR REPLACE INTO platform_run_state"
                "(platform,state,started_at,finished_at,reason) VALUES(?,?,?,?,?)",
                (self._scope(platform), state, int(started_at or 0), int(finished_at or 0), _clamp(reason)),
                path=self._path())
        except Exception as exc:
            log.debug("[%s] 写结构化任务状态失败: %s", platform, exc)

    def read_run_state(self, platform: str) -> Optional[RunState]:
        try:
            row = db.query_one(
                "SELECT state,started_at,finished_at,reason FROM platform_run_state WHERE platform=?",
                (self._scope(platform),), path=self._path())
            if row:
                return RunState(
                    state=str(row.get("state") or ""),
                    startedAt=_to_long(row.get("started_at")),
                    finishedAt=_to_long(row.get("finished_at")),
                    reason=str(row.get("reason") or ""),
                )
        except Exception as exc:
            log.debug("[%s] 读结构化任务状态失败: %s", platform, exc)
        # 旧 config 兜底只对默认账号（scope == platform）生效，避免副号继承平台旧状态
        if self._scope(platform) != platform:
            return None
        raw = self._config().get_config_value(f"TASK_STATE_{platform}")
        if not raw or not raw.strip():
            return None
        parts = raw.split("|", 3)
        return RunState(
            state=parts[0] if len(parts) > 0 else "",
            startedAt=_parse_long(parts[1]) if len(parts) > 1 else 0,
            finishedAt=_parse_long(parts[2]) if len(parts) > 2 else 0,
            reason=parts[3] if len(parts) > 3 else "",
        )

    # ----- 封禁冷却 -----

    def save_ban(self, platform: str, until_ts: int, reason: str) -> None:
        try:
            db.execute(
                "INSERT OR REPLACE INTO platform_ban(platform,until_ts,reason) VALUES(?,?,?)",
                (self._scope(platform), int(until_ts or 0), _clamp(reason)), path=self._path())
        except Exception as exc:
            log.debug("[%s] 写结构化封禁冷却失败: %s", platform, exc)

    def read_ban(self, platform: str) -> Optional[BanState]:
        try:
            row = db.query_one(
                "SELECT until_ts,reason FROM platform_ban WHERE platform=?",
                (self._scope(platform),), path=self._path())
            if row:
                return BanState(untilTs=_to_long(row.get("until_ts")), reason=str(row.get("reason") or ""))
        except Exception as exc:
            log.debug("[%s] 读结构化封禁冷却失败: %s", platform, exc)
        # 旧 config 兜底只对默认账号生效，避免副号继承平台级旧封禁
        if self._scope(platform) != platform:
            return None
        raw = self._config().get_config_value(f"BAN_COOLDOWN_{platform}")
        if not raw or not raw.strip():
            return None
        parts = raw.split("|", 1)
        return BanState(untilTs=_parse_long(parts[0]) if len(parts) > 0 else 0,
                        reason=parts[1] if len(parts) > 1 else "")

    def clear_ban(self, platform: str) -> None:
        try:
            db.execute("DELETE FROM platform_ban WHERE platform=?", (self._scope(platform),), path=self._path())
        except Exception as exc:
            log.debug("[%s] 清除结构化封禁冷却失败: %s", platform, exc)

    # ----- 启停冷却（重启后仍然生效） -----

    def save_cooldown(self, platform: str, last_start_at: int, last_finish_at: int) -> None:
        try:
            db.execute(
                "INSERT OR REPLACE INTO platform_cooldown(platform,last_start_at,last_finish_at) VALUES(?,?,?)",
                (self._scope(platform), int(last_start_at or 0), int(last_finish_at or 0)),
                path=self._path())
        except Exception as exc:
            log.debug("[%s] 写结构化启停冷却失败: %s", platform, exc)

    def read_cooldown(self, platform: str):
        try:
            row = db.query_one(
                "SELECT last_start_at,last_finish_at FROM platform_cooldown WHERE platform=?",
                (self._scope(platform),), path=self._path())
            if row:
                return _to_long(row.get("last_start_at")), _to_long(row.get("last_finish_at"))
        except Exception as exc:
            log.debug("[%s] 读结构化启停冷却失败: %s", platform, exc)
        return None


    # ----- 账号级风控运行态（降速倍率 / 连续成功计数 / 最近小时投递时间戳） -----

    def _risk_scope(self, platform: str, scope_key: Optional[str]) -> str:
        return scope_key if scope_key is not None else self._scope(platform)

    def save_risk_state(self, platform: str, slowdown_factor: float,
                        success_since_slowdown: int, delivery_timestamps: list,
                        scope_key: Optional[str] = None) -> None:
        try:
            import json as _json
            import time as _time

            db.execute(
                "INSERT OR REPLACE INTO platform_risk_state"
                "(platform,slowdown_factor,success_since_slowdown,delivery_timestamps,updated_at) "
                "VALUES(?,?,?,?,?)",
                (
                    self._risk_scope(platform, scope_key),
                    float(slowdown_factor or 1.0),
                    int(success_since_slowdown or 0),
                    _json.dumps(list(delivery_timestamps or [])),
                    str(int(_time.time() * 1000)),
                ),
                path=self._path())
        except Exception as exc:
            log.debug("[%s] 写账号级风控状态失败: %s", platform, exc)

    def read_risk_state(self, platform: str, scope_key: Optional[str] = None) -> Optional[Dict[str, Any]]:
        try:
            row = db.query_one(
                "SELECT slowdown_factor,success_since_slowdown,delivery_timestamps "
                "FROM platform_risk_state WHERE platform=?",
                (self._risk_scope(platform, scope_key),), path=self._path())
            if not row:
                return None
            return {
                "slowdown_factor": float(row.get("slowdown_factor") or 1.0),
                "success_since_slowdown": int(row.get("success_since_slowdown") or 0),
                "delivery_timestamps": str(row.get("delivery_timestamps") or "[]"),
            }
        except Exception as exc:
            log.debug("[%s] 读账号级风控状态失败: %s", platform, exc)
            return None


def _clamp(s: Optional[str]) -> str:
    if s is None:
        return ""
    return s[:120] if len(s) > 120 else s


def _parse_long(s: Any) -> int:
    try:
        return int(str(s).strip())
    except Exception:
        return 0


def _to_long(v: Any) -> int:
    if isinstance(v, (int, float)):
        return int(v)
    return _parse_long(v)
