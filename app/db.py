"""SQLite 访问层。

对齐原项目 MyBatis-Plus + JdbcTemplate 的行为：
- 每次操作使用独立连接（SQLite 文件库，开启 WAL 与 busy_timeout），天然线程安全；
- 提供列迁移工具 ensure_columns（替代原 SqliteSchemaSupport）；
- 提供启动时的旧库迁移、模板建库与按天备份（替代原 OfferPilotApplication.main）。
"""

from __future__ import annotations

import logging
import re
import shutil
import sqlite3
import threading
from contextlib import contextmanager
from datetime import date, datetime
from pathlib import Path
from typing import Any, Iterable, Iterator, Sequence

from app import config

log = logging.getLogger(__name__)

_db_path: Path | None = None
_db_lock = threading.RLock()


def set_db_path(path: str | Path | None) -> None:
    """切换数据库文件路径（测试用；传 None 恢复默认）。"""
    global _db_path
    _db_path = Path(path) if path is not None else None


def get_db_path() -> Path:
    return _db_path or config.DB_PATH


def connect(path: str | Path | None = None) -> sqlite3.Connection:
    """创建一个新的 SQLite 连接。"""
    target = Path(path) if path is not None else get_db_path()
    target.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(target), timeout=15.0, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA busy_timeout = 15000")
    return conn


@contextmanager
def transaction(path: str | Path | None = None) -> Iterator[sqlite3.Connection]:
    """事务上下文：正常提交，异常回滚。"""
    conn = connect(path)
    try:
        conn.execute("BEGIN IMMEDIATE")
        yield conn
        conn.commit()
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def query_all(sql: str, params: Sequence[Any] = (), path: str | Path | None = None) -> list[dict[str, Any]]:
    conn = connect(path)
    try:
        rows = conn.execute(sql, tuple(params)).fetchall()
        return [dict(r) for r in rows]
    finally:
        conn.close()


def query_one(sql: str, params: Sequence[Any] = (), path: str | Path | None = None) -> dict[str, Any] | None:
    conn = connect(path)
    try:
        row = conn.execute(sql, tuple(params)).fetchone()
        return dict(row) if row is not None else None
    finally:
        conn.close()


def query_scalar(sql: str, params: Sequence[Any] = (), default: Any = None, path: str | Path | None = None) -> Any:
    row = query_one(sql, params, path)
    if not row:
        return default
    value = next(iter(row.values()))
    return default if value is None else value


def execute(sql: str, params: Sequence[Any] = (), path: str | Path | None = None) -> int:
    """执行单条写语句，返回受影响行数。"""
    with _db_lock:
        conn = connect(path)
        try:
            cur = conn.execute(sql, tuple(params))
            conn.commit()
            return cur.rowcount
        finally:
            conn.close()


def execute_insert(sql: str, params: Sequence[Any] = (), path: str | Path | None = None) -> int:
    """执行 INSERT，返回自增主键。"""
    with _db_lock:
        conn = connect(path)
        try:
            cur = conn.execute(sql, tuple(params))
            conn.commit()
            return int(cur.lastrowid or 0)
        finally:
            conn.close()


def execute_many(sql: str, seq_params: Iterable[Sequence[Any]], path: str | Path | None = None) -> int:
    with _db_lock:
        conn = connect(path)
        try:
            cur = conn.executemany(sql, [tuple(p) for p in seq_params])
            conn.commit()
            return cur.rowcount
        finally:
            conn.close()


def execute_script(sql_script: str, path: str | Path | None = None) -> None:
    with _db_lock:
        conn = connect(path)
        try:
            conn.executescript(sql_script)
            conn.commit()
        finally:
            conn.close()


# ---------------------------------------------------------------------------
# 列迁移工具（对齐 SqliteSchemaSupport）
# ---------------------------------------------------------------------------

_TABLE_RE = re.compile(r"^[a-z0-9_]+$")
_COLUMN_RE = re.compile(r"^[a-z0-9_]+$")


def table_columns(table: str, path: str | Path | None = None) -> set[str]:
    if not _TABLE_RE.match(table or ""):
        return set()
    try:
        rows = query_all(f"PRAGMA table_info({table})", path=path)
    except Exception as exc:
        log.debug("读取 %s 表结构失败: %s", table, exc)
        return set()
    return {str(r.get("name", "")).lower() for r in rows if r.get("name")}


def ensure_columns(table: str, columns: dict[str, str], path: str | Path | None = None) -> set[str]:
    """按需给表补列（幂等）。返回实际新增的列名集合。"""
    added: set[str] = set()
    if not table or not columns or not _TABLE_RE.match(table):
        return added
    existing = table_columns(table, path)
    if not existing:
        return added
    for column, definition in columns.items():
        if not column or not definition or not _COLUMN_RE.match(column):
            log.warning("跳过迁移：非法列定义 %s -> %s", column, definition)
            continue
        if column.lower() in existing:
            continue
        ddl = f"ALTER TABLE {table} ADD COLUMN {column} {definition}"
        try:
            execute(ddl, path=path)
            added.add(column)
            log.info("数据库升级：%s 表新增列 %s", table, column)
        except Exception as exc:
            log.warning("为 %s 表补列 %s 失败（不影响启动）: %s", table, column, exc)
    return added


def columns_of(column_type: str, *names: str) -> dict[str, str]:
    return {n.strip(): column_type for n in names if n and n.strip()}


def now_iso() -> str:
    """本地时间的 ISO 字符串（与 Java LocalDateTime.toString() 同形）。"""
    return datetime.now().isoformat()


def today_str() -> str:
    return date.today().isoformat()


# ---------------------------------------------------------------------------
# 启动期数据库准备（对齐 OfferPilotApplication.main）
# ---------------------------------------------------------------------------


def migrate_legacy_database() -> None:
    """把旧库 db/getjobs.db 复制成 db/offerpilot.db（保留旧文件）。"""
    try:
        old_db = config.LEGACY_DB_PATH
        new_db = config.DB_PATH
        if new_db.exists() or not old_db.exists():
            return
        new_db.parent.mkdir(parents=True, exist_ok=True)
        copied = 0
        for suffix in ("", "-wal", "-shm"):
            src = Path(str(old_db) + suffix)
            if not src.exists():
                continue
            shutil.copy2(src, Path(str(new_db) + suffix))
            copied += 1
        log.info("[数据库迁移] 已将 db/getjobs.db 复制为 db/offerpilot.db（共 %d 个文件，旧文件保留未删）", copied)
    except Exception as exc:
        log.warning("[数据库迁移] 迁移异常（不影响启动）: %s", exc)


def ensure_database_exists() -> None:
    """没有数据库时自动从模板建库。"""
    db = config.DB_PATH
    if db.exists() and db.stat().st_size > 0:
        return
    try:
        db.parent.mkdir(parents=True, exist_ok=True)
        for candidate in (config.DB_TEMPLATE_RESOURCE, config.DB_TEMPLATE_FILE):
            if candidate.is_file():
                shutil.copy2(candidate, db)
                log.info("[数据库] 未找到 %s，已从模板 %s 创建（含完整表结构）", db, candidate.name)
                return
        log.warning("[数据库] 警告：既没有 %s 也没有模板，将创建空库", db)
        db.touch()
    except Exception as exc:
        log.warning("[数据库] 自动建库失败，程序仍会启动但可能缺少表结构: %s", exc)


def backup_database_on_startup() -> None:
    """每次启动把运行库复制到 db/backup/，按天去重，保留最近 7 份。"""
    db = config.DB_PATH
    if not db.exists() or db.stat().st_size == 0:
        return
    try:
        backup_dir = config.DB_BACKUP_DIR
        backup_dir.mkdir(parents=True, exist_ok=True)
        name = f"offerpilot-{date.today().isoformat()}.db"
        target = backup_dir / name
        if target.exists():
            return
        shutil.copy2(db, target)
        for suffix in ("-wal", "-shm"):
            side = Path(str(db) + suffix)
            if side.exists():
                shutil.copy2(side, backup_dir / (name + suffix))
        log.info("[数据库] 启动备份已生成：%s", target)
        backups = sorted(
            [p for p in backup_dir.iterdir() if re.match(r"offerpilot-\d{4}-\d{2}-\d{2}\.db$", p.name)],
            reverse=True,
        )
        for old in backups[7:]:
            try:
                old.unlink()
            except OSError:
                pass
    except Exception as exc:
        log.warning("[数据库] 启动备份失败（不影响启动）：%s", exc)


def enable_wal() -> None:
    try:
        conn = connect()
        try:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.commit()
        finally:
            conn.close()
    except Exception as exc:
        log.debug("开启 WAL 失败（忽略）: %s", exc)


def prepare_database() -> None:
    """启动顺序：迁移旧库 → 模板建库 → 启动备份 → 开启 WAL。"""
    migrate_legacy_database()
    ensure_database_exists()
    backup_database_on_startup()
    enable_wal()
