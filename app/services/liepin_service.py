"""猎聘数据服务（对应原 LiepinService）。"""
from __future__ import annotations

import logging
import re
from typing import Any, Dict, List, Optional, Set

from app import db
from app.schemas import row_to_liepin_config, row_to_liepin_option

log = logging.getLogger(__name__)


def _field(obj: Any, camel: str, snake: str | None = None, default: Any = None) -> Any:
    if obj is None:
        return default
    if isinstance(obj, dict):
        if camel in obj:
            return obj[camel]
        if snake and snake in obj:
            return obj[snake]
        return default
    if hasattr(obj, camel):
        return getattr(obj, camel)
    if snake and hasattr(obj, snake):
        return getattr(obj, snake)
    return default


class LiepinService:
    def __init__(self, db_path=None):
        self._db_path = db_path

    def _path(self):
        return self._db_path

    # ==================== 初始化 ====================

    def ensure_table_exists(self) -> None:
        create_sql = (
            "CREATE TABLE IF NOT EXISTS liepin_data ("
            " job_id            BIGINT PRIMARY KEY,"
            " job_title         VARCHAR(200),"
            " job_link          VARCHAR(300),"
            " job_salary_text   VARCHAR(100),"
            " job_area          VARCHAR(100),"
            " job_edu_req       VARCHAR(50),"
            " job_exp_req       VARCHAR(50),"
            " job_publish_time  VARCHAR(50),"
            " comp_id           BIGINT,"
            " comp_name         VARCHAR(200),"
            " comp_industry     VARCHAR(100),"
            " comp_scale        VARCHAR(50),"
            " hr_id             VARCHAR(64),"
            " hr_name           VARCHAR(50),"
            " hr_title          VARCHAR(100),"
            " hr_im_id          VARCHAR(64),"
            " hr_active         VARCHAR(50),"
            " delivered         INTEGER DEFAULT 0,"
            " create_time       DATETIME,"
            " update_time       DATETIME"
            ")"
        )
        create_config_sql = (
            "CREATE TABLE IF NOT EXISTS liepin_config ("
            " id            INTEGER PRIMARY KEY AUTOINCREMENT,"
            " keywords      VARCHAR(500),"
            " city          VARCHAR(200),"
            " salary_code   VARCHAR(200),"
            " experience    TEXT,"
            " degree        TEXT,"
            " company_size  TEXT,"
            " activity      TEXT,"
            " blacklist     TEXT,"
            " created_at    DATETIME DEFAULT CURRENT_TIMESTAMP,"
            " updated_at    DATETIME DEFAULT CURRENT_TIMESTAMP"
            ")"
        )
        try:
            db.execute(create_sql, path=self._path())
            db.execute(create_config_sql, path=self._path())
            db.ensure_columns("liepin_data", {"delivered": "INTEGER DEFAULT 0"}, path=self._path())
            db.ensure_columns("liepin_config", db.columns_of(
                "TEXT", "experience", "degree", "company_size", "activity", "blacklist"), path=self._path())
            db.ensure_columns("liepin_data", db.columns_of("TEXT", "hr_active"), path=self._path())
            # 老库冗余列清理（SQLite 3.35+ 支持，失败忽略）
            for col in ("job_function", "job_city", "comp_full_name", "comp_kind"):
                try:
                    db.execute(f"ALTER TABLE liepin_data DROP COLUMN {col}", path=self._path())
                except Exception:
                    pass
            # 配置表补齐 send_resume 列
            db.ensure_columns("liepin_config", {"send_resume": "INTEGER DEFAULT 0"}, path=self._path())
            self._migrate_numeric_timestamps()
            log.info("确保 liepin_data / liepin_config 表已存在")
        except Exception as exc:
            log.warning("创建 liepin_data 表失败: %s", exc)

    def _migrate_numeric_timestamps(self) -> None:
        for col in ("create_time", "update_time"):
            try:
                affected = db.execute(
                    f"UPDATE liepin_data SET {col} = strftime('%Y-%m-%dT%H:%M:%f', {col} / 1000.0, "
                    f"'unixepoch', 'localtime') WHERE {col} IS NOT NULL "
                    f"AND typeof({col}) IN ('integer','real')", path=self._path())
                if affected > 0:
                    log.info("[猎聘] %s 时间格式迁移完成：%d 条毫秒数字转为 ISO 字符串", col, affected)
            except Exception as exc:
                log.warning("[猎聘] %s 时间格式迁移失败（已跳过）：%s", col, exc)

    # ==================== 记录表 ====================

    _ENTITY_FIELDS = [
        ("jobId", "job_id"), ("jobTitle", "job_title"), ("jobLink", "job_link"),
        ("jobSalaryText", "job_salary_text"), ("jobArea", "job_area"),
        ("jobEduReq", "job_edu_req"), ("jobExpReq", "job_exp_req"),
        ("jobPublishTime", "job_publish_time"), ("compId", "comp_id"), ("compName", "comp_name"),
        ("compIndustry", "comp_industry"), ("compScale", "comp_scale"),
        ("hrId", "hr_id"), ("hrName", "hr_name"), ("hrTitle", "hr_title"), ("hrImId", "hr_im_id"),
        ("hrActive", "hr_active"), ("delivered", "delivered"),
        ("createTime", "create_time"), ("updateTime", "update_time"),
    ]

    def _row_from_entity(self, entity: Any) -> Dict[str, Any]:
        out: Dict[str, Any] = {}
        for camel, snake in self._ENTITY_FIELDS:
            out[snake] = _field(entity, camel, snake)
        return out

    def save_or_update_snapshot(self, entity: Any) -> None:
        job_id = _field(entity, "jobId", "job_id")
        if entity is None or job_id is None:
            return
        try:
            existing = db.query_one("SELECT * FROM liepin_data WHERE job_id=?", (job_id,), path=self._path())
            data = self._row_from_entity(entity)
            now = db.now_iso()
            if existing is None:
                if data.get("create_time") is None:
                    data["create_time"] = now
                data["update_time"] = now
                if data.get("delivered") is None:
                    data["delivered"] = 0
                cols = [c for c, v in data.items() if v is not None]
                sql = f"INSERT INTO liepin_data ({','.join(cols)}) VALUES ({','.join('?' for _ in cols)})"
                db.execute(sql, [data[c] for c in cols], path=self._path())
            else:
                sets, params = [], []
                for k, v in data.items():
                    if k in ("job_id", "create_time") or v is None:
                        continue
                    sets.append(f"{k}=?")
                    params.append(v)
                sets.append("update_time=?")
                params.append(now)
                params.append(job_id)
                db.execute(f"UPDATE liepin_data SET {','.join(sets)} WHERE job_id=?", params, path=self._path())
        except Exception as exc:
            log.warning("保存猎聘岗位快照失败 job_id=%s: %s", job_id, exc)

    def insert_snapshot_if_not_exists(self, entity: Any) -> None:
        job_id = _field(entity, "jobId", "job_id")
        if entity is None or job_id is None:
            return
        try:
            existing = db.query_one("SELECT 1 AS x FROM liepin_data WHERE job_id=?", (job_id,), path=self._path())
            if existing is not None:
                return
            data = self._row_from_entity(entity)
            now = db.now_iso()
            if data.get("create_time") is None:
                data["create_time"] = now
            data["update_time"] = now
            if data.get("delivered") is None:
                data["delivered"] = 0
            cols = list(data.keys())
            sql = f"INSERT INTO liepin_data ({','.join(cols)}) VALUES ({','.join('?' for _ in cols)})"
            db.execute(sql, [data[c] for c in cols], path=self._path())
        except Exception as exc:
            log.warning("插入猎聘岗位快照失败 job_id=%s: %s", job_id, exc)

    def list_delivered_job_ids(self) -> Set[int]:
        ids: Set[int] = set()
        try:
            rows = db.query_all("SELECT job_id FROM liepin_data WHERE delivered = 1", path=self._path())
            for r in rows:
                if r.get("job_id") is not None:
                    ids.add(int(r["job_id"]))
        except Exception as exc:
            log.warning("读取猎聘已投递 jobId 失败（本次不做去重）：%s", exc)
        return ids

    def mark_delivered(self, job_id: Optional[int]) -> None:
        if job_id is None:
            return
        try:
            existing = db.query_one("SELECT 1 AS x FROM liepin_data WHERE job_id=?", (job_id,), path=self._path())
            if existing is not None:
                db.execute("UPDATE liepin_data SET delivered=1, update_time=? WHERE job_id=?",
                           (db.now_iso(), job_id), path=self._path())
        except Exception as exc:
            log.warning("更新投递状态失败 job_id=%s: %s", job_id, exc)

    def insert_snapshots_if_not_exists_batch(self, entities: Optional[List[Any]]) -> None:
        if not entities:
            return
        ids = set()
        for e in entities:
            jid = _field(e, "jobId", "job_id")
            if e is not None and jid is not None:
                ids.add(jid)
        if not ids:
            return
        try:
            id_list = list(ids)
            placeholders = ",".join("?" for _ in id_list)
            existing_rows = db.query_all(
                f"SELECT job_id FROM liepin_data WHERE job_id IN ({placeholders})", id_list, path=self._path())
            existing_ids = {r.get("job_id") for r in existing_rows}
            existing_ids |= {int(x) for x in existing_ids if x is not None}
            now = db.now_iso()
            to_insert = []
            for e in entities:
                jid = _field(e, "jobId", "job_id")
                if e is None or jid is None or jid in existing_ids:
                    continue
                data = self._row_from_entity(e)
                if data.get("create_time") is None:
                    data["create_time"] = now
                data["update_time"] = now
                if data.get("delivered") is None:
                    data["delivered"] = 0
                to_insert.append([
                    data.get("job_id"), data.get("job_title"), data.get("job_link"),
                    data.get("job_salary_text"), data.get("job_area"), data.get("job_edu_req"),
                    data.get("job_exp_req"), data.get("job_publish_time"), data.get("comp_id"),
                    data.get("comp_name"), data.get("comp_industry"), data.get("comp_scale"),
                    data.get("hr_id"), data.get("hr_name"), data.get("hr_title"), data.get("hr_im_id"),
                    data.get("delivered"), data.get("create_time"), data.get("update_time"),
                ])
            if not to_insert:
                return
            db.execute_many(
                "INSERT INTO liepin_data ("
                "job_id, job_title, job_link, job_salary_text, job_area, job_edu_req, job_exp_req, job_publish_time, "
                "comp_id, comp_name, comp_industry, comp_scale, hr_id, hr_name, hr_title, hr_im_id, delivered, "
                "create_time, update_time) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                to_insert, path=self._path())
        except Exception as exc:
            log.warning("批量插入猎聘岗位快照失败: %s", exc)

    # ==================== 配置 ====================

    def get_first_config(self) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM liepin_config ORDER BY id ASC LIMIT 1", path=self._path())
        return row_to_liepin_config(row) if row else None

    def update_config(self, config: Dict[str, Any]) -> Dict[str, Any]:
        now = db.now_iso()
        cols = db.table_columns("liepin_config", path=self._path())
        mapping = {
            "keywords": _field(config, "keywords"),
            "city": _field(config, "city"),
            "salary_code": _field(config, "salaryCode", "salary_code"),
            "experience": _field(config, "experience"),
            "degree": _field(config, "degree"),
            "company_size": _field(config, "companySize", "company_size"),
            "activity": _field(config, "activity"),
            "blacklist": _field(config, "blacklist"),
            "send_resume": _field(config, "sendResume", "send_resume"),
        }
        sets, params = [], []
        for k, v in mapping.items():
            if k in cols and v is not None:
                sets.append(f"{k}=?")
                params.append(v)
        sets.append("updated_at=?")
        params.append(now)
        config_id = _field(config, "id")
        if config_id is not None:
            params.append(config_id)
            db.execute(f"UPDATE liepin_config SET {','.join(sets)} WHERE id=?", params, path=self._path())
            result = self.get_first_config()
            return result or config
        return config

    def save_or_update_first_selective(self, config: Dict[str, Any]) -> Dict[str, Any]:
        existing = self.get_first_config()
        if existing is None:
            now = db.now_iso()
            data = {
                "keywords": _field(config, "keywords"),
                "city": _field(config, "city"),
                "salaryCode": _field(config, "salaryCode", "salary_code"),
                "experience": _field(config, "experience"),
                "degree": _field(config, "degree"),
                "companySize": _field(config, "companySize", "company_size"),
                "activity": _field(config, "activity"),
                "blacklist": _field(config, "blacklist"),
                "sendResume": _field(config, "sendResume", "send_resume"),
            }
            cols = db.table_columns("liepin_config", path=self._path())
            mapping = {
                "keywords": data["keywords"], "city": data["city"],
                "salary_code": data["salaryCode"], "experience": data["experience"],
                "degree": data["degree"], "company_size": data["companySize"],
                "activity": data["activity"], "blacklist": data["blacklist"],
                "send_resume": data["sendResume"],
            }
            use = {k: v for k, v in mapping.items() if k in cols}
            use["created_at"] = now
            use["updated_at"] = now
            names = list(use.keys())
            new_id = db.execute_insert(
                f"INSERT INTO liepin_config ({','.join(names)}) VALUES ({','.join('?' for _ in names)})",
                [use[n] for n in names], path=self._path())
            result = self.get_first_config()
            if result is not None:
                return result
            return {"id": new_id, **data}

        # 选择性更新：仅非 null 字段覆盖（空串能清空条件）
        pairs = [
            ("keywords", "keywords"), ("city", "city"), ("salaryCode", "salary_code"),
            ("experience", "experience"), ("degree", "degree"), ("companySize", "company_size"),
            ("activity", "activity"), ("blacklist", "blacklist"), ("sendResume", "send_resume"),
        ]
        for camel, snake in pairs:
            v = _field(config, camel, snake)
            if v is not None:
                existing[camel] = v
        existing["id"] = existing["id"]
        return self.update_config(existing)

    # ==================== Option ====================

    def get_options_by_type(self, type_: str) -> List[Dict[str, Any]]:
        rows = db.query_all(
            "SELECT * FROM liepin_option WHERE type=? ORDER BY sort_order ASC, id ASC",
            (type_,), path=self._path())
        return [row_to_liepin_option(r) for r in rows]

    def get_option_by_type_and_code(self, type_: str, code: Optional[str]) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM liepin_option WHERE type=? AND code=?", (type_, code), path=self._path())
        return row_to_liepin_option(row) if row else None

    def get_code_by_type_and_name(self, type_: str, name: Optional[str]) -> str:
        row = db.query_one("SELECT * FROM liepin_option WHERE type=? AND name=?", (type_, name), path=self._path())
        return row.get("code") if row and row.get("code") is not None else ""

    def get_name_by_type_and_code(self, type_: str, code: Optional[str]) -> Optional[str]:
        entity = self.get_option_by_type_and_code(type_, code)
        return entity.get("name") if entity else code

    def normalize_city_to_name(self, city_code_or_name: Optional[str]) -> str:
        if not city_code_or_name:
            return ""
        entity = self.get_option_by_type_and_code("city", city_code_or_name)
        if entity is not None:
            return entity.get("name") or ""
        return city_code_or_name

    def normalize_cities_to_names(self, raw: Optional[str]) -> str:
        if raw is None or not raw.strip():
            return ""
        s = raw.strip().replace("，", ",")
        if s.startswith("[") and s.endswith("]"):
            s = s[1:-1]
        names: List[str] = []
        for part in s.split(","):
            token = re.sub(r'^"|"$', "", part.strip())
            if not token:
                continue
            name = self.normalize_city_to_name(token)
            if name not in names:
                names.append(name)
        return ",".join(names)
