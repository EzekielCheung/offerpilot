"""智联招聘数据服务（对应原 ZhilianService）。"""
from __future__ import annotations

import logging
import re
from typing import Any, Dict, List, Optional

from app import db
from app.schemas import row_to_zhilian_config, row_to_zhilian_option
from app.workers.zhilian.zhilian_config import ZhilianConfig

log = logging.getLogger(__name__)

PLATFORM = "zhilian"
DISTRICT_TO_PARENT_CITY = {"容城县": "570"}
DISTRICT_CODE_TO_NAME = {"130629": "容城县"}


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


class ZhilianService:
    def __init__(self, account_scope=None, db_path=None):
        self._account_scope = account_scope
        self._db_path = db_path

    def _path(self):
        return self._db_path

    def _scope(self):
        if self._account_scope is not None:
            return self._account_scope
        from app import deps
        try:
            return deps.get_account_scope()
        except Exception:
            return None

    # ==================== 配置 ====================

    def get_first_config(self) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM zhilian_config LIMIT 1", path=self._path())
        return row_to_zhilian_config(row) if row else None

    def load_zhilian_config(self) -> ZhilianConfig:
        entity = self.get_first_config()
        config = ZhilianConfig()
        if entity is None:
            log.warning("zhilian_config 表为空，使用默认空配置")
            config.keywords = []
            config.city_code = "0"
            config.salary = "0"
            return config

        config.keywords = self.parse_list_string(entity.get("keywords"))

        city = (entity.get("cityCode") or "").strip() if entity.get("cityCode") is not None else None
        if not city or city == "不限":
            config.city_code = "0"
        elif all(ch.isdigit() or ch in ",，" for ch in city):
            config.city_code = city.replace("，", ",").replace(" ", "")
        else:
            code = self.get_code_by_type_and_name("city", city)
            if code is None:
                log.warning("智联配置中的城市 %s 未在 zhilian_option 表中找到，回退为 0", city)
                config.city_code = "0"
            else:
                config.city_code = code

        zl_area_filter: List[str] = []
        zl_resolved: List[str] = []
        zl_city_names: List[str] = []
        city_unlimited = False
        raw_city = config.city_code or ""
        for raw in raw_city.replace("，", ",").split(","):
            token = (raw or "").strip()
            if not token:
                continue
            if token in ("0", "不限", "全国"):
                city_unlimited = True
                continue
            district = DISTRICT_CODE_TO_NAME.get(token)
            if district is None and token in DISTRICT_TO_PARENT_CITY:
                district = token
            parent = DISTRICT_TO_PARENT_CITY.get(district) if district else None
            if parent is not None:
                if parent not in zl_resolved:
                    zl_resolved.append(parent)
                zl_area_filter.append(district)
                if district not in zl_city_names:
                    zl_city_names.append(district)
            else:
                if token not in zl_resolved:
                    zl_resolved.append(token)
                name = self.get_name_by_type_and_code("city", token) if token.isdigit() else token
                if name and name != "不限" and name not in zl_city_names:
                    zl_city_names.append(name)
        if zl_resolved:
            config.city_code = ",".join(zl_resolved)
        config.city_names = None if city_unlimited or not zl_city_names else zl_city_names
        if zl_area_filter:
            config.area_filter = list(dict.fromkeys(zl_area_filter))
            zl_scope = []
            for d in zl_area_filter:
                p = DISTRICT_TO_PARENT_CITY.get(d)
                if p is not None and p not in zl_scope:
                    zl_scope.append(p)
            config.area_filter_scope = zl_scope
            log.info("智联城市含区县 %s，搜索改用父城市 %s，并启用地域过滤 %s",
                     zl_area_filter, config.city_code, config.area_filter)

        salary = (entity.get("salary") or "").strip() if entity.get("salary") is not None else None
        if not salary or salary == "不限":
            config.salary = "0"
        else:
            config.salary = salary

        config.experience = self._normalize_filter(entity.get("experience"))
        config.degree = self._normalize_filter(entity.get("degree"))
        config.company_size = self._normalize_filter(entity.get("companySize"))
        config.activity = self._normalize_filter(entity.get("activity"))

        black: List[str] = []
        raw_black = entity.get("blacklist")
        if raw_black is not None:
            for part in re.split(r"[\n\r,，;；]", raw_black):
                t = part.strip()
                if t:
                    black.append(t)
        config.blacklist = black
        return config

    @staticmethod
    def _normalize_filter(v: Optional[str]) -> Optional[str]:
        if v is None:
            return None
        t = v.strip()
        if not t or t == "不限" or t == "-":
            return None
        return t

    def parse_list_string(self, raw: Optional[str]) -> List[str]:
        if raw is None or not raw.strip():
            return []
        s = raw.strip().replace("，", ",")
        if s.startswith("[") and s.endswith("]"):
            s = s[1:-1]
        if not s.strip():
            return []
        out = []
        for part in s.split(","):
            v = part.strip()
            if len(v) >= 2 and ((v[0] == '"' and v[-1] == '"') or (v[0] == "'" and v[-1] == "'")):
                v = v[1:-1].strip()
            if v:
                out.append(v)
        return out

    def update_config(self, config: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        if config is None:
            return None
        config_id = _field(config, "id")
        if config_id is not None:
            cols = db.table_columns("zhilian_config", path=self._path())
            mapping = {
                "keywords": _field(config, "keywords"),
                "city_code": _field(config, "cityCode", "city_code"),
                "salary": _field(config, "salary"),
                "experience": _field(config, "experience"),
                "degree": _field(config, "degree"),
                "company_size": _field(config, "companySize", "company_size"),
                "activity": _field(config, "activity"),
                "blacklist": _field(config, "blacklist"),
            }
            sets, params = [], []
            for k, v in mapping.items():
                if k in cols and v is not None:
                    sets.append(f"{k}=?")
                    params.append(v)
            if sets:
                params.append(config_id)
                db.execute(f"UPDATE zhilian_config SET {','.join(sets)} WHERE id=?", params, path=self._path())
            row = db.query_one("SELECT * FROM zhilian_config WHERE id=?", (config_id,), path=self._path())
            return row_to_zhilian_config(row) if row else None
        return self.save_or_update_first_selective(config)

    def save_or_update_first_selective(self, incoming: Dict[str, Any]) -> Optional[Dict[str, Any]]:
        first = self.get_first_config()
        now = db.now_iso()
        cols = db.table_columns("zhilian_config", path=self._path())
        if first is None:
            mapping = {
                "keywords": _field(incoming, "keywords"),
                "city_code": _field(incoming, "cityCode", "city_code"),
                "salary": _field(incoming, "salary"),
                "experience": _field(incoming, "experience"),
                "degree": _field(incoming, "degree"),
                "company_size": _field(incoming, "companySize", "company_size"),
                "activity": _field(incoming, "activity"),
                "blacklist": _field(incoming, "blacklist"),
            }
            use = {k: v for k, v in mapping.items() if k in cols}
            use["created_at"] = now
            use["updated_at"] = now
            names = list(use.keys())
            db.execute_insert(
                f"INSERT INTO zhilian_config ({','.join(names)}) VALUES ({','.join('?' for _ in names)})",
                [use[n] for n in names], path=self._path())
            return self.get_first_config()

        to_update: Dict[str, Any] = {}
        mapping_camel = {
            "keywords": "keywords", "cityCode": "city_code", "salary": "salary",
            "experience": "experience", "degree": "degree", "companySize": "company_size",
            "activity": "activity", "blacklist": "blacklist",
        }
        for camel, snake in mapping_camel.items():
            v = _field(incoming, camel, snake)
            if v is not None:
                to_update[snake] = v
        sets, params = [], []
        for k, v in to_update.items():
            if k in cols:
                sets.append(f"{k}=?")
                params.append(v)
        sets.append("updated_at=?")
        params.append(now)
        params.append(first["id"])
        db.execute(f"UPDATE zhilian_config SET {','.join(sets)} WHERE id=?", params, path=self._path())
        row = db.query_one("SELECT * FROM zhilian_config WHERE id=?", (first["id"],), path=self._path())
        return row_to_zhilian_config(row) if row else None

    # ==================== Option ====================

    def get_options_by_type(self, type_: str) -> List[Dict[str, Any]]:
        rows = db.query_all(
            "SELECT * FROM zhilian_option WHERE type=? ORDER BY sort_order ASC", (type_,), path=self._path())
        return [row_to_zhilian_option(r) for r in rows]

    def get_option_by_type_and_code(self, type_: str, code: Optional[str]) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM zhilian_option WHERE type=? AND code=? LIMIT 1",
                           (type_, code), path=self._path())
        return row_to_zhilian_option(row) if row else None

    def get_code_by_type_and_name(self, type_: str, name: Optional[str]) -> Optional[str]:
        row = db.query_one("SELECT * FROM zhilian_option WHERE type=? AND name=? LIMIT 1",
                           (type_, name), path=self._path())
        return row.get("code") if row else None

    def get_name_by_type_and_code(self, type_: str, code: Optional[str]) -> Optional[str]:
        e = self.get_option_by_type_and_code(type_, code)
        return e.get("name") if e else None

    # ==================== 数据表初始化 ====================

    def ensure_zhilian_data_table_exists(self) -> None:
        create_sql = (
            "CREATE TABLE IF NOT EXISTS zhilian_data ("
            " id INTEGER PRIMARY KEY AUTOINCREMENT,"
            " job_id VARCHAR(64),"
            " job_title VARCHAR(200),"
            " job_link VARCHAR(300),"
            " salary VARCHAR(100),"
            " location VARCHAR(100),"
            " experience VARCHAR(100),"
            " degree VARCHAR(100),"
            " company_name VARCHAR(200),"
            " delivery_status VARCHAR(20) DEFAULT '未投递',"
            " create_time DATETIME,"
            " update_time DATETIME,"
            " account_key TEXT"
            ")"
        )
        create_config_sql = (
            "CREATE TABLE IF NOT EXISTS zhilian_config ("
            " id            INTEGER PRIMARY KEY AUTOINCREMENT,"
            " keywords      VARCHAR(500),"
            " city_code     VARCHAR(200),"
            " salary        VARCHAR(50),"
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
            db.ensure_columns("zhilian_config", db.columns_of(
                "TEXT", "experience", "degree", "company_size", "activity", "blacklist"), path=self._path())
            db.ensure_columns("zhilian_data", db.columns_of("TEXT", "account_key"), path=self._path())
            log.info("确保 zhilian_data / zhilian_config 表已存在")
        except Exception as exc:
            log.warning("创建 zhilian_data 表失败: %s", exc)

    # ==================== 数据操作 ====================

    def exists_by_job_id(self, job_id: Optional[str]) -> bool:
        if not job_id or not job_id.strip():
            return False
        row = db.query_one("SELECT 1 AS x FROM zhilian_data WHERE job_id=? LIMIT 1", (job_id,), path=self._path())
        return row is not None

    def exists_by_title_and_company(self, job_title: Optional[str], company_name: Optional[str]) -> bool:
        if job_title is None or company_name is None:
            return False
        row = db.query_one(
            "SELECT 1 AS x FROM zhilian_data WHERE job_title=? AND company_name=? LIMIT 1",
            (job_title, company_name), path=self._path())
        return row is not None

    @staticmethod
    def _normalize_key_part(s: Optional[str]) -> str:
        return re.sub(r"\s+", "", s) if s else ""

    def list_delivered_title_company_keys(self) -> List[str]:
        keys: List[str] = []
        try:
            rows = db.query_all(
                "SELECT job_title, company_name FROM zhilian_data WHERE delivery_status = '已投递'",
                path=self._path())
            for e in rows:
                t = self._normalize_key_part(e.get("job_title"))
                c = self._normalize_key_part(e.get("company_name"))
                if not t or not c:
                    continue
                keys.append(t + "\u0001" + c)
        except Exception as exc:
            log.warning("读取已投递岗位列表失败（本次不做去重，仅为性能优化）：%s", exc)
        return keys

    def insert_job(self, entity: Any) -> None:
        if entity is None:
            return
        now = db.now_iso()
        cols = db.table_columns("zhilian_data", path=self._path())
        mapping = {
            "job_id": _field(entity, "jobId", "job_id"),
            "job_title": _field(entity, "jobTitle", "job_title"),
            "job_link": _field(entity, "jobLink", "job_link"),
            "salary": _field(entity, "salary"),
            "location": _field(entity, "location"),
            "experience": _field(entity, "experience"),
            "degree": _field(entity, "degree"),
            "company_name": _field(entity, "companyName", "company_name"),
            "delivery_status": _field(entity, "deliveryStatus", "delivery_status") or "未投递",
            "account_key": _field(entity, "accountKey", "account_key"),
            "create_time": now,
            "update_time": now,
        }
        use = {k: v for k, v in mapping.items() if k in cols}
        names = list(use.keys())
        db.execute_insert(
            f"INSERT INTO zhilian_data ({','.join(names)}) VALUES ({','.join('?' for _ in names)})",
            [use[n] for n in names], path=self._path())

    def mark_delivered_by_job_id(self, job_id: Optional[str]) -> None:
        if not job_id or not job_id.strip():
            return
        db.execute(
            "UPDATE zhilian_data SET delivery_status='已投递', account_key=?, update_time=? WHERE job_id=?",
            (self._current_account_key(), db.now_iso(), job_id), path=self._path())

    def mark_delivered_by_title_and_company(self, job_title: Optional[str], company_name: Optional[str]) -> None:
        if job_title is None or company_name is None:
            return
        db.execute(
            "UPDATE zhilian_data SET delivery_status='已投递', account_key=?, update_time=? "
            "WHERE job_title=? AND company_name=?",
            (self._current_account_key(), db.now_iso(), job_title, company_name), path=self._path())

    def count_delivered_today(self) -> int:
        try:
            start_of_day = f"{db.today_str()}T00:00:00"
            key = self._current_account_key()
            sql = ("SELECT COUNT(*) FROM zhilian_data WHERE delivery_status = '已投递' AND update_time >= ?")
            params: list[Any] = [start_of_day]
            scope = self._scope()
            if scope is None or scope.is_default_scope(PLATFORM):
                sql += " AND (account_key IS NULL OR account_key = ?)"
            else:
                sql += " AND account_key = ?"
            params.append(key)
            return int(db.query_scalar(sql, params, default=0, path=self._path()) or 0)
        except Exception as exc:
            log.warning("统计智联今日投递数失败（按 0 处理，不阻断投递）：%s", exc)
            return 0

    def _current_account_key(self) -> str:
        scope = self._scope()
        if scope is None:
            return PLATFORM
        try:
            return scope.key(PLATFORM)
        except Exception:
            return PLATFORM
