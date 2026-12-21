"""多账号存储与切换的权威组件（对应原 AccountService）。"""
from __future__ import annotations

import logging
import time
from typing import Any, Dict, List, Optional, Set

from app import db
from app.schemas import row_to_account

log = logging.getLogger(__name__)

PLATFORMS: Set[str] = {"boss", "liepin", "zhilian"}
DEFAULT_NAME = "默认账号"


class AccountService:
    PLATFORMS: Set[str] = PLATFORMS
    DEFAULT_NAME = DEFAULT_NAME

    def __init__(self, db_path=None):
        self._db_path = db_path

    def _path(self):
        return self._db_path

    # ---------------- 初始化 ----------------

    def init(self) -> None:
        try:
            db.execute(
                "CREATE TABLE IF NOT EXISTS account ("
                "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                "platform TEXT NOT NULL, "
                "name TEXT NOT NULL, "
                "cookie_value TEXT NOT NULL DEFAULT '', "
                "remark TEXT NOT NULL DEFAULT '', "
                "is_active INTEGER NOT NULL DEFAULT 0, "
                "profile_dir TEXT NOT NULL DEFAULT '', "
                "status TEXT NOT NULL DEFAULT 'unknown', "
                "ban_until INTEGER NOT NULL DEFAULT 0, "
                "ban_reason TEXT NOT NULL DEFAULT '', "
                "last_used_at INTEGER NOT NULL DEFAULT 0, "
                "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
                path=self._path(),
            )
            db.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_account_platform_name "
                "ON account(platform, name)", path=self._path())
            db.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_account_one_active "
                "ON account(platform) WHERE is_active = 1", path=self._path())
            self.migrate_legacy_cookies()
            self.ensure_active_account()
            log.info("账号表已就绪（account），共 %d 个账号", self.count_all())
        except Exception as exc:
            log.error("账号表初始化失败，多账号功能不可用: %s", exc, exc_info=True)

    def migrate_legacy_cookies(self) -> None:
        for platform in ("boss", "liepin", "zhilian"):
            try:
                count = db.query_scalar(
                    "SELECT COUNT(*) FROM account WHERE platform=?", (platform,), default=0, path=self._path())
                if count and int(count) > 0:
                    continue
                legacy = db.query_all(
                    "SELECT cookie_value, remark FROM cookie WHERE platform=?", (platform,), path=self._path())
                cookie_value = (legacy[0].get("cookie_value") or "") if legacy else ""
                remark = (legacy[0].get("remark") or "") if legacy else "从旧登录态迁移"
                db.execute(
                    "INSERT INTO account(platform,name,cookie_value,remark,is_active,profile_dir,status,"
                    "created_at,updated_at) VALUES(?,?,?,?,1,'','unknown',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                    (platform, DEFAULT_NAME, cookie_value, remark), path=self._path())
                log.info("[%s] 已迁移旧 Cookie 为默认账号（cookie 长度 %d）", platform, len(cookie_value))
            except Exception:
                try:
                    c = db.query_scalar(
                        "SELECT COUNT(*) FROM account WHERE platform=?", (platform,), default=0, path=self._path())
                    if not c:
                        db.execute(
                            "INSERT INTO account(platform,name,cookie_value,remark,is_active,profile_dir,status,"
                            "created_at,updated_at) VALUES(?,?,?,?,1,'','unknown',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                            (platform, DEFAULT_NAME, "", ""), path=self._path())
                except Exception as exc2:
                    log.warning("[%s] 建默认账号失败: %s", platform, exc2)

    def ensure_active_account(self) -> None:
        for platform in ("boss", "liepin", "zhilian"):
            active = db.query_scalar(
                "SELECT COUNT(*) FROM account WHERE platform=? AND is_active=1",
                (platform,), default=0, path=self._path())
            if active and int(active) > 0:
                continue
            all_accounts = self.list(platform)
            if all_accounts:
                db.execute(
                    "UPDATE account SET is_active=1, last_used_at=? WHERE id=?",
                    (int(time.time() * 1000), all_accounts[0]["id"]), path=self._path())

    # ---------------- 查询 ----------------

    @staticmethod
    def _require_platform(platform: Optional[str]) -> None:
        if platform is None or platform not in PLATFORMS:
            raise ValueError(f"不支持的平台: {platform}")

    def list(self, platform: str) -> List[Dict[str, Any]]:
        self._require_platform(platform)
        rows = db.query_all(
            "SELECT * FROM account WHERE platform=? ORDER BY is_active DESC, id ASC",
            (platform,), path=self._path())
        return [row_to_account(r) for r in rows]

    def list_all(self) -> List[Dict[str, Any]]:
        rows = db.query_all("SELECT * FROM account ORDER BY platform, is_active DESC, id ASC", path=self._path())
        return [row_to_account(r) for r in rows]

    def get(self, account_id: Optional[int]) -> Optional[Dict[str, Any]]:
        if account_id is None:
            return None
        row = db.query_one("SELECT * FROM account WHERE id=?", (account_id,), path=self._path())
        return row_to_account(row) if row else None

    def get_active(self, platform: str) -> Optional[Dict[str, Any]]:
        self._require_platform(platform)
        row = db.query_one(
            "SELECT * FROM account WHERE platform=? AND is_active=1", (platform,), path=self._path())
        return row_to_account(row) if row else None

    # ---------------- 增删改 ----------------

    def create(self, platform: str, name: Optional[str], cookie_value: Optional[str],
               remark: Optional[str]) -> Dict[str, Any]:
        self._require_platform(platform)
        clean_name = (name or "").strip()
        if not clean_name:
            raise ValueError("账号名称不能为空")
        dup = db.query_scalar(
            "SELECT COUNT(*) FROM account WHERE platform=? AND name=?",
            (platform, clean_name), default=0, path=self._path())
        if dup and int(dup) > 0:
            raise ValueError(f"该平台已存在同名账号：{clean_name}")
        new_id = db.execute_insert(
            "INSERT INTO account(platform,name,cookie_value,remark,is_active,profile_dir,status,"
            "created_at,updated_at) VALUES(?,?,?,?,0,'','unknown',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
            (platform, clean_name, cookie_value or "", remark or ""), path=self._path())
        if not new_id:
            raise RuntimeError("新建账号失败：数据库未返回主键")
        db.execute("UPDATE account SET profile_dir=? WHERE id=?", (f"-a{new_id}", new_id), path=self._path())
        log.info("[%s] 新建账号 %s（id=%d, profile 后缀=-a%d）", platform, clean_name, new_id, new_id)
        return self.get(new_id)

    def update(self, account_id: int, name: Optional[str], remark: Optional[str]) -> bool:
        a = self.get(account_id)
        if a is None:
            return False
        clean_name = name.strip() if (name is not None and name.strip()) else a["name"]
        db.execute(
            "UPDATE account SET name=?, remark=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
            (clean_name, a["remark"] if remark is None else remark, account_id), path=self._path())
        return True

    def delete(self, account_id: int) -> bool:
        a = self.get(account_id)
        if a is None or a.get("active"):
            return False
        count = db.query_scalar(
            "SELECT COUNT(*) FROM account WHERE platform=?", (a["platform"],), default=0, path=self._path())
        if count and int(count) <= 1:
            return False
        return db.execute("DELETE FROM account WHERE id=?", (account_id,), path=self._path()) > 0

    def activate(self, account_id: int) -> bool:
        a = self.get(account_id)
        if a is None:
            return False
        with db.transaction(self._path()) as conn:
            conn.execute("UPDATE account SET is_active=0 WHERE platform=?", (a["platform"],))
            conn.execute(
                "UPDATE account SET is_active=1, last_used_at=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                (int(time.time() * 1000), account_id))
        log.info("[%s] 已切换账号：%s（id=%s）", a["platform"], a["name"], account_id)
        return True

    def save_cookie(self, platform: str, cookie_value: Optional[str], remark: Optional[str]) -> bool:
        a = self.get_active(platform)
        if a is None:
            return False
        return db.execute(
            "UPDATE account SET cookie_value=?, remark=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
            (cookie_value or "", remark or "", a["id"]), path=self._path()) > 0

    def clear_cookie(self, platform: str, remark: Optional[str]) -> bool:
        a = self.get_active(platform)
        if a is None:
            return False
        return db.execute(
            "UPDATE account SET cookie_value='', remark=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
            (remark or "", a["id"]), path=self._path()) > 0

    def mark_status(self, account_id: Optional[int], status: str) -> None:
        if account_id is not None:
            db.execute(
                "UPDATE account SET status=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                (status, account_id), path=self._path())

    def mark_ban(self, account_id: Optional[int], until: int, reason: Optional[str]) -> None:
        if account_id is not None:
            db.execute(
                "UPDATE account SET ban_until=?, ban_reason=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                (until, reason or "", account_id), path=self._path())

    def touch(self, account_id: Optional[int]) -> None:
        if account_id is not None:
            db.execute("UPDATE account SET last_used_at=? WHERE id=?",
                       (int(time.time() * 1000), account_id), path=self._path())

    def count_all(self) -> int:
        n = db.query_scalar("SELECT COUNT(*) FROM account", default=0, path=self._path())
        return int(n or 0)

    @staticmethod
    def is_default_profile(account: Optional[Dict[str, Any]]) -> bool:
        return account is None or not (account.get("profileDir") or "").strip()
