"""Boss 数据服务（对应原 BossService）。"""
from __future__ import annotations

import logging
import re
import time
from typing import Any, Dict, Iterable, List, Optional, Set

from app import db
from app.schemas import row_to_boss_config, row_to_boss_option
from app.workers.boss.boss_config import BossConfig, DEFAULT_REPEAT_CHAT_MESSAGES
from app.workers.utils.constant import UNLIMITED_CODE

log = logging.getLogger(__name__)

PLATFORM = "boss"
NATIONWIDE_CITY_CODE = "100010000"

DISTRICT_TO_PARENT_CITY = {"容城县": "101090200"}
DISTRICT_CODE_TO_NAME = {"130629": "容城县"}


def _field(obj: Any, camel: str, snake: str | None = None, default: Any = None) -> Any:
    """兼容 dict（camelCase/snake_case）与对象属性（camelCase/snake_case）读取字段。"""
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


class BossService:
    def __init__(self, account_scope=None, blacklist_service=None, db_path=None):
        self._account_scope = account_scope
        self._blacklist_service = blacklist_service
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

    def _blacklist(self):
        if self._blacklist_service is not None:
            return self._blacklist_service
        from app import deps
        return deps.get_blacklist_service()

    # ==================== 启动迁移 ====================

    def init_migrations(self) -> None:
        self.ensure_repeat_chat_column()
        self.ensure_boss_data_account_key_column()
        self.ensure_blacklist_platform_column()

    def ensure_repeat_chat_column(self) -> None:
        try:
            cols = db.table_columns("boss_config", path=self._path())
            if cols and "allow_repeat_chat" not in cols:
                db.execute("ALTER TABLE boss_config ADD COLUMN allow_repeat_chat INTEGER NOT NULL DEFAULT 0",
                           path=self._path())
                log.info("已添加Boss重复沟通开关，默认关闭")
            if cols and "repeat_chat_messages" not in cols:
                db.execute("ALTER TABLE boss_config ADD COLUMN repeat_chat_messages TEXT", path=self._path())
        except Exception as exc:
            raise RuntimeError("无法初始化Boss重复沟通配置") from exc

    def ensure_boss_data_account_key_column(self) -> None:
        try:
            db.ensure_columns("boss_data", {"account_key": "TEXT"}, path=self._path())
        except Exception as exc:
            log.warning("boss_data 补充 account_key 列失败（不影响启动）: %s", exc)

    def ensure_blacklist_platform_column(self) -> None:
        try:
            db.ensure_columns("boss_blacklist", {"platform": "TEXT NOT NULL DEFAULT 'boss'"}, path=self._path())
        except Exception as exc:
            log.warning("黑名单表补充 platform 列失败（不影响启动）: %s", exc)
        try:
            rows = db.query_all(
                "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='boss_blacklist'", path=self._path())
            names = {r.get("name") for r in rows}
            if "idx_blacklist_type_value" in names:
                db.execute("DROP INDEX IF EXISTS idx_blacklist_type_value", path=self._path())
                log.info("黑名单表升级：已移除不含 platform 的旧唯一索引")
            if "idx_blacklist_platform_type_value" not in names:
                db.execute(
                    "CREATE UNIQUE INDEX IF NOT EXISTS idx_blacklist_platform_type_value "
                    "ON boss_blacklist(platform, type, value)", path=self._path())
                log.info("黑名单表升级：已创建 (platform, type, value) 唯一索引")
        except Exception as exc:
            log.warning("黑名单表索引升级失败（不影响启动）: %s", exc)

    # ==================== Option ====================

    def get_options_by_type(self, type_: str) -> List[Dict[str, Any]]:
        try:
            count = db.query_scalar(
                "SELECT COUNT(*) FROM boss_option WHERE type=? AND code=?",
                (type_, UNLIMITED_CODE), default=0, path=self._path())
            if not count:
                now = db.now_iso()
                db.execute(
                    "INSERT INTO boss_option(type, name, code, sort_order, created_at, updated_at) "
                    "VALUES(?,?,?,?,?,?)",
                    (type_, "不限", UNLIMITED_CODE, 0, now, now), path=self._path())
            if type_ == "city":
                c2 = db.query_scalar(
                    "SELECT COUNT(*) FROM boss_option WHERE type='city' AND code=?",
                    (NATIONWIDE_CITY_CODE,), default=0, path=self._path())
                if not c2:
                    now = db.now_iso()
                    db.execute(
                        "INSERT INTO boss_option(type, name, code, sort_order, created_at, updated_at) "
                        "VALUES('city',?,?,?,?,?)",
                        ("全国", NATIONWIDE_CITY_CODE, 1, now, now), path=self._path())
        except Exception as exc:
            log.debug("补齐 boss_option 默认项失败: %s", exc)

        if type_ in ("city", "industry"):
            sql = ("SELECT * FROM boss_option WHERE type=? "
                   "ORDER BY sort_order IS NULL, sort_order ASC, id ASC")
        else:
            sql = "SELECT * FROM boss_option WHERE type=? ORDER BY id ASC"
        return [row_to_boss_option(r) for r in db.query_all(sql, (type_,), path=self._path())]

    def get_all_options(self) -> List[Dict[str, Any]]:
        return [row_to_boss_option(r) for r in db.query_all("SELECT * FROM boss_option", path=self._path())]

    def get_option_by_type_and_code(self, type_: str, code: Optional[str]) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM boss_option WHERE type=? AND code=?", (type_, code), path=self._path())
        return row_to_boss_option(row) if row else None

    def get_code_by_type_and_name(self, type_: str, name: Optional[str]) -> str:
        row = db.query_one("SELECT * FROM boss_option WHERE type=? AND name=?", (type_, name), path=self._path())
        return row.get("code") if row and row.get("code") is not None else "0"

    def get_city_code_by_name(self, name: Optional[str]) -> str:
        row = db.query_one("SELECT * FROM boss_option WHERE type='city' AND name=?", (name,), path=self._path())
        return row.get("code") if row and row.get("code") is not None else "0"

    # ==================== 配置 ====================

    def get_all_configs(self) -> List[Dict[str, Any]]:
        rows = db.query_all("SELECT * FROM boss_config", path=self._path())
        return [row_to_boss_config(r) for r in rows]

    def get_config_by_id(self, config_id: int) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM boss_config WHERE id=?", (config_id,), path=self._path())
        return row_to_boss_config(row) if row else None

    def get_first_config(self) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM boss_config LIMIT 1", path=self._path())
        return row_to_boss_config(row) if row else None

    def _boss_columns(self) -> Set[str]:
        return db.table_columns("boss_config", path=self._path())

    def save_config(self, config: Dict[str, Any]) -> Dict[str, Any]:
        now = db.now_iso()
        cols = self._boss_columns()
        mapping = {
            "debugger": _field(config, "debugger"),
            "wait_time": _field(config, "waitTime", "wait_time"),
            "keywords": _field(config, "keywords"),
            "city_code": _field(config, "cityCode", "city_code"),
            "industry": _field(config, "industry"),
            "job_type": _field(config, "jobType", "job_type"),
            "experience": _field(config, "experience"),
            "degree": _field(config, "degree"),
            "salary": _field(config, "salary"),
            "scale": _field(config, "scale"),
            "stage": _field(config, "stage"),
            "say_hi": _field(config, "sayHi", "say_hi"),
            "expected_salary_min": _field(config, "expectedSalaryMin", "expected_salary_min"),
            "expected_salary_max": _field(config, "expectedSalaryMax", "expected_salary_max"),
            "send_img_resume": _field(config, "sendImgResume", "send_img_resume"),
            "allow_repeat_chat": _field(config, "allowRepeatChat", "allow_repeat_chat"),
            "repeat_chat_messages": _field(config, "repeatChatMessages", "repeat_chat_messages"),
            "filter_dead_hr": _field(config, "filterDeadHr", "filter_dead_hr"),
            "dead_status": _field(config, "deadStatus", "dead_status"),
        }
        use = {k: v for k, v in mapping.items() if k in cols}
        use["created_at"] = now
        use["updated_at"] = now
        names = list(use.keys())
        sql = f"INSERT INTO boss_config ({','.join(names)}) VALUES ({','.join('?' for _ in names)})"
        new_id = db.execute_insert(sql, [use[n] for n in names], path=self._path())
        result = dict(config)
        result["id"] = new_id
        return result

    def update_config(self, config: Dict[str, Any]) -> Dict[str, Any]:
        now = db.now_iso()
        cols = self._boss_columns()
        mapping = {
            "debugger": _field(config, "debugger"),
            "wait_time": _field(config, "waitTime", "wait_time"),
            "keywords": _field(config, "keywords"),
            "city_code": _field(config, "cityCode", "city_code"),
            "industry": _field(config, "industry"),
            "job_type": _field(config, "jobType", "job_type"),
            "experience": _field(config, "experience"),
            "degree": _field(config, "degree"),
            "salary": _field(config, "salary"),
            "scale": _field(config, "scale"),
            "stage": _field(config, "stage"),
            "say_hi": _field(config, "sayHi", "say_hi"),
            "expected_salary_min": _field(config, "expectedSalaryMin", "expected_salary_min"),
            "expected_salary_max": _field(config, "expectedSalaryMax", "expected_salary_max"),
            "send_img_resume": _field(config, "sendImgResume", "send_img_resume"),
            "allow_repeat_chat": _field(config, "allowRepeatChat", "allow_repeat_chat"),
            "repeat_chat_messages": _field(config, "repeatChatMessages", "repeat_chat_messages"),
            "filter_dead_hr": _field(config, "filterDeadHr", "filter_dead_hr"),
            "dead_status": _field(config, "deadStatus", "dead_status"),
        }
        # 只更新显式传入的字段（MyBatis-Plus updateById 默认忽略 null）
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
            db.execute(f"UPDATE boss_config SET {','.join(sets)} WHERE id=?", params, path=self._path())
        result = self.get_config_by_id(config_id) if config_id is not None else config
        return result or config

    def save_or_update_first_selective(self, partial: Dict[str, Any]) -> Dict[str, Any]:
        existing = self.get_first_config()
        now = db.now_iso()
        if existing is None:
            to_insert = dict(partial)
            to_insert.pop("id", None)
            to_insert["createdAt"] = now
            to_insert["updatedAt"] = now
            return self.save_config(to_insert)
        # 选择性合并：仅当请求体字段非 null 时才覆盖（空串 "" 会覆盖）
        fields = [
            ("sayHi", "say_hi"), ("debugger", "debugger"), ("filterDeadHr", "filter_dead_hr"),
            ("sendImgResume", "send_img_resume"), ("allowRepeatChat", "allow_repeat_chat"),
            ("repeatChatMessages", "repeat_chat_messages"), ("waitTime", "wait_time"),
            ("keywords", "keywords"), ("cityCode", "city_code"), ("industry", "industry"),
            ("jobType", "job_type"), ("experience", "experience"), ("degree", "degree"),
            ("salary", "salary"), ("scale", "scale"), ("stage", "stage"),
            ("expectedSalaryMin", "expected_salary_min"), ("expectedSalaryMax", "expected_salary_max"),
            ("deadStatus", "dead_status"),
        ]
        for camel, snake in fields:
            v = _field(partial, camel, snake)
            if v is not None:
                existing[camel] = v
        existing["updatedAt"] = now
        return self.update_config(existing)

    def delete_config(self, config_id: int) -> bool:
        return db.execute("DELETE FROM boss_config WHERE id=?", (config_id,), path=self._path()) > 0

    # ==================== 配置加载 ====================

    def load_boss_config(self) -> BossConfig:
        entity = self.get_first_config()
        config = BossConfig()
        if entity is None:
            log.warning("boss_config 表为空，使用默认空配置")
            return config

        config.say_hi = entity.get("sayHi")
        config.debugger = entity.get("debugger") == 1
        config.filter_dead_hr = entity.get("filterDeadHr") == 1
        config.send_img_resume = entity.get("sendImgResume") == 1
        config.allow_repeat_chat = entity.get("allowRepeatChat") == 1
        config.repeat_chat_messages = (entity.get("repeatChatMessages")
                                       if entity.get("repeatChatMessages") is not None
                                       else DEFAULT_REPEAT_CHAT_MESSAGES)
        wt = entity.get("waitTime")
        config.wait_time = str(wt) if wt is not None else None

        config.keywords = self.parse_list_string(entity.get("keywords"))

        city_codes = self.to_codes("city", self.parse_list_string(entity.get("cityCode")))
        if not city_codes or UNLIMITED_CODE in city_codes:
            city_codes = [UNLIMITED_CODE]

        area_filter: List[str] = []
        if UNLIMITED_CODE not in city_codes:
            tokens = self.parse_list_string(entity.get("cityCode"))
            resolved: List[str] = []
            for i, token in enumerate(tokens):
                if i >= len(city_codes):
                    break
                token = (token or "").strip()
                mapped = city_codes[i]
                district = DISTRICT_CODE_TO_NAME.get(token, token)
                parent = DISTRICT_TO_PARENT_CITY.get(district)
                if parent is not None:
                    if parent not in resolved:
                        resolved.append(parent)
                    area_filter.append(district)
                elif mapped is not None and mapped not in resolved:
                    resolved.append(mapped)
            if resolved:
                city_codes = resolved
        config.city_code = city_codes
        config.city_names = self._resolve_city_whitelist(entity.get("cityCode"), city_codes)
        if area_filter:
            scope: List[str] = []
            for district in area_filter:
                parent = DISTRICT_TO_PARENT_CITY.get(district)
                if parent is not None and parent not in scope:
                    scope.append(parent)
            config.area_filter_scope = scope
            # 去重保序
            config.area_filter = list(dict.fromkeys(area_filter))
            log.info("Boss城市含区县，搜索改用父城市码 %s，并启用地域过滤 %s（仅限城市 %s）",
                     city_codes, config.area_filter, config.area_filter_scope)

        config.industry = self.to_codes("industry", self.parse_list_string(entity.get("industry")))
        config.experience = self.to_codes("experience", self.parse_list_string(entity.get("experience")))
        config.degree = self.to_codes("degree", self.parse_list_string(entity.get("degree")))
        config.scale = self.to_codes("scale", self.parse_list_string(entity.get("scale")))
        config.stage = self.to_codes("stage", self.parse_list_string(entity.get("stage")))

        job_type_codes = self.to_codes("jobType", self.parse_list_string(entity.get("jobType")))
        job_type_code: Optional[str] = None
        if job_type_codes:
            job_type_code = job_type_codes[0]
        elif entity.get("jobType") and str(entity.get("jobType")).strip():
            by_code = self.get_option_by_type_and_code("jobType", entity.get("jobType"))
            job_type_code = by_code.get("code") if by_code and by_code.get("code") is not None else \
                self.get_code_by_type_and_name("jobType", entity.get("jobType"))
        if not job_type_code or not str(job_type_code).strip():
            job_type_code = UNLIMITED_CODE
        config.job_type = job_type_code
        config.salary = self.to_codes("salary", self.parse_list_string(entity.get("salary")))

        if entity.get("expectedSalaryMin") is not None or entity.get("expectedSalaryMax") is not None:
            config.expected_salary = [
                entity.get("expectedSalaryMin") if entity.get("expectedSalaryMin") is not None else 0,
                entity.get("expectedSalaryMax") if entity.get("expectedSalaryMax") is not None else 0,
            ]
        config.dead_status = self.parse_list_string(entity.get("deadStatus"))
        log.info("已从 boss_config 加载Boss配置，并完成括号列表解析")
        return config

    @staticmethod
    def parse_list_string(raw: Optional[str]) -> List[str]:
        if raw is None or not str(raw).strip():
            return []
        s = str(raw).strip()
        if s.startswith("[") and s.endswith("]"):
            s = s[1:-1]
        if not s.strip():
            return []
        items = []
        for part in s.split(","):
            item = part.strip()
            item = re.sub(r'^"|"$', "", item)
            if item:
                items.append(item)
        return items

    @staticmethod
    def to_bracket_list_string(items: Optional[List[str]]) -> str:
        if not items:
            return ""
        return "[" + ",".join(items) + "]"

    def to_names(self, type_: str, items: Optional[List[str]]) -> List[str]:
        if not items:
            return []
        out = []
        for it in items:
            by_code = self.get_option_by_type_and_code(type_, it)
            if by_code and by_code.get("name") is not None:
                out.append(by_code["name"])
            else:
                out.append(it)
        return out

    def to_codes(self, type_: str, items: Optional[List[str]]) -> List[str]:
        if not items:
            return []
        out = []
        for it in items:
            by_code = self.get_option_by_type_and_code(type_, it)
            if by_code and by_code.get("code") is not None:
                out.append(by_code["code"])
            else:
                code = self.get_code_by_type_and_name(type_, it)
                out.append(code if code is not None else "0")
        return out

    def normalize_city_to_name(self, raw: Optional[str]) -> str:
        items = self.parse_list_string(raw)
        first = items[0] if items else (raw or "").strip()
        if not first:
            return ""
        by_code = self.get_option_by_type_and_code("city", first)
        if by_code and by_code.get("name") is not None:
            return by_code["name"]
        return first

    def _resolve_city_whitelist(self, raw_city: Optional[str], city_codes: List[str]) -> Optional[List[str]]:
        """把配置里的期望城市解析成名称白名单；不限/全国/空返回 None（不做白名单校验）。"""
        if not raw_city or not str(raw_city).strip():
            return None
        if not city_codes or UNLIMITED_CODE in city_codes or NATIONWIDE_CITY_CODE in city_codes:
            return None
        names: List[str] = []
        for token in self.parse_list_string(raw_city):
            t = (token or "").strip()
            if not t:
                continue
            if t in ("不限", "全国") or t in (UNLIMITED_CODE, NATIONWIDE_CITY_CODE):
                return None
            if t.isdigit():
                name = DISTRICT_CODE_TO_NAME.get(t)
                if name is None:
                    opt = self.get_option_by_type_and_code("city", t)
                    name = opt.get("name") if opt else None
            else:
                name = DISTRICT_CODE_TO_NAME.get(t, t)
            if name and name != "不限" and name not in names:
                names.append(name)
        return names or None

    # ==================== 黑名单 ====================

    def get_blacklist_by_type(self, platform: str, type_: str) -> Set[str]:
        return self._blacklist().get_values(platform, type_)

    def get_black_companies(self) -> Set[str]:
        return self.get_blacklist_by_type(PLATFORM, "company")

    def get_black_recruiters(self) -> Set[str]:
        return self.get_blacklist_by_type(PLATFORM, "recruiter")

    def get_black_jobs(self) -> Set[str]:
        return self.get_blacklist_by_type(PLATFORM, "job")

    def add_blacklist(self, platform: str, type_: str, value: str) -> bool:
        return self._blacklist().add(platform, type_, value)

    def add_blacklist_batch(self, type_: str, values: Iterable[str]) -> None:
        for v in values:
            self.add_blacklist(PLATFORM, type_, v)

    def remove_blacklist(self, platform: str, type_: str, value: str) -> bool:
        return self._blacklist().remove(platform, type_, value)

    def get_all_blacklist(self, platform: str = PLATFORM) -> List[Dict[str, Any]]:
        return self._blacklist().list(platform, None)

    # ==================== boss_data ====================

    def ensure_boss_data_indexes(self) -> None:
        try:
            db.execute("CREATE INDEX IF NOT EXISTS idx_boss_data_encrypt_id ON boss_data(encrypt_id)", path=self._path())
            db.execute("CREATE INDEX IF NOT EXISTS idx_boss_data_user_id ON boss_data(encrypt_user_id)", path=self._path())
            db.execute("CREATE INDEX IF NOT EXISTS idx_boss_data_status_updated "
                       "ON boss_data(delivery_status, updated_at)", path=self._path())
            log.info("boss_data 索引已就绪（encrypt_id / encrypt_user_id / status+updated_at）")
        except Exception as exc:
            log.warning("创建 boss_data 索引失败（忽略，不影响投递）：%s", exc)

    def ensure_boss_data_column_order(self) -> None:
        try:
            cols = [c.lower() for c in db.table_columns("boss_data", path=self._path())]
            if not cols:
                return
            need_migrate = True
            if len(cols) >= 3:
                if cols[0] == "id" and cols[1] == "encrypt_id" and cols[2] == "encrypt_user_id":
                    need_migrate = False
                elif cols[0] == "encrypt_id" and cols[1] == "encrypt_user_id":
                    need_migrate = False
            if not need_migrate:
                return
            all_cols = list(db.table_columns("boss_data", path=self._path()))
            has_account_key = "account_key" in cols
            with db.transaction(self._path()) as conn:
                conn.execute(
                    "CREATE TABLE boss_data_new ("
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, encrypt_id TEXT, encrypt_user_id TEXT, "
                    "company_name TEXT, job_name TEXT, salary TEXT, location TEXT, experience TEXT, degree TEXT, "
                    "hr_name TEXT, hr_position TEXT, hr_active_status TEXT, delivery_status TEXT, "
                    "job_description TEXT, job_url TEXT, recruitment_status TEXT, company_address TEXT, "
                    "industry TEXT, introduce TEXT, financing_stage TEXT, company_scale TEXT, "
                    "created_at TEXT, updated_at TEXT, account_key TEXT)")
                account_copy = ", account_key" if has_account_key else ", NULL"
                conn.execute(
                    "INSERT INTO boss_data_new (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, "
                    "location, experience, degree, hr_name, hr_position, hr_active_status, delivery_status, "
                    "job_description, job_url, recruitment_status, company_address, industry, introduce, "
                    "financing_stage, company_scale, created_at, updated_at, account_key) SELECT "
                    "id, encrypt_id, encrypt_user_id, company_name, job_name, salary, location, experience, degree, "
                    "hr_name, hr_position, hr_active_status, delivery_status, job_description, job_url, "
                    "recruitment_status, company_address, industry, introduce, financing_stage, company_scale, "
                    "created_at, updated_at" + account_copy + " FROM boss_data")
                conn.execute("DROP TABLE boss_data")
                conn.execute("ALTER TABLE boss_data_new RENAME TO boss_data")
            log.info("已调整 boss_data 表列顺序：将 encrypt_id、encrypt_user_id 前置")
        except Exception as exc:
            log.warning("调整 boss_data 列顺序失败：%s", exc)

    def exists_boss_job(self, encrypt_id: Optional[str], encrypt_user_id: Optional[str]) -> bool:
        if encrypt_id is None or encrypt_user_id is None:
            return False
        row = db.query_one(
            "SELECT 1 AS x FROM boss_data WHERE encrypt_id=? AND encrypt_user_id=? LIMIT 1",
            (encrypt_id, encrypt_user_id), path=self._path())
        return row is not None

    def exists_boss_job_by_encrypt_id(self, encrypt_id: Optional[str]) -> bool:
        if encrypt_id is None:
            return False
        row = db.query_one("SELECT 1 AS x FROM boss_data WHERE encrypt_id=? LIMIT 1", (encrypt_id,), path=self._path())
        return row is not None

    def insert_boss_job(self, entity: Any) -> None:
        if entity is None:
            return
        now = db.now_iso()
        cols = db.table_columns("boss_data", path=self._path())
        mapping = {
            "encrypt_id": _field(entity, "encryptId", "encrypt_id"),
            "encrypt_user_id": _field(entity, "encryptUserId", "encrypt_user_id"),
            "company_name": _field(entity, "companyName", "company_name"),
            "job_name": _field(entity, "jobName", "job_name"),
            "salary": _field(entity, "salary"),
            "location": _field(entity, "location"),
            "experience": _field(entity, "experience"),
            "degree": _field(entity, "degree"),
            "hr_name": _field(entity, "hrName", "hr_name"),
            "hr_position": _field(entity, "hrPosition", "hr_position"),
            "hr_active_status": _field(entity, "hrActiveStatus", "hr_active_status"),
            "delivery_status": _field(entity, "deliveryStatus", "delivery_status") or "未投递",
            "account_key": _field(entity, "accountKey", "account_key"),
            "job_description": _field(entity, "jobDescription", "job_description"),
            "job_url": _field(entity, "jobUrl", "job_url"),
            "recruitment_status": _field(entity, "recruitmentStatus", "recruitment_status"),
            "company_address": _field(entity, "companyAddress", "company_address"),
            "industry": _field(entity, "industry"),
            "introduce": _field(entity, "introduce"),
            "financing_stage": _field(entity, "financingStage", "financing_stage"),
            "company_scale": _field(entity, "companyScale", "company_scale"),
            "created_at": now,
            "updated_at": now,
        }
        use = {k: v for k, v in mapping.items() if k in cols}
        names = list(use.keys())
        sql = f"INSERT INTO boss_data ({','.join(names)}) VALUES ({','.join('?' for _ in names)})"
        db.execute_insert(sql, [use[n] for n in names], path=self._path())

    def update_delivery_status(self, encrypt_id: Optional[str], encrypt_user_id: Optional[str],
                               status: Optional[str]) -> int:
        if encrypt_id is None or status is None:
            return 0
        now = db.now_iso()
        account_key = self.current_account_key() if self.is_success_status(status) else None

        def do_update(eid: str, euid: Optional[str]) -> int:
            sets = ["delivery_status=?", "updated_at=?"]
            params: list[Any] = [status, now]
            if account_key is not None:
                sets.append("account_key=?")
                params.append(account_key)
            sql = f"UPDATE boss_data SET {','.join(sets)} WHERE encrypt_id=?"
            params.append(eid)
            if euid is not None:
                sql += " AND encrypt_user_id=?"
                params.append(euid)
            if not self.is_success_status(status):
                sql += " AND (delivery_status IS NULL OR delivery_status NOT IN ('已投递','重复沟通'))"
            return db.execute(sql, params, path=self._path())

        affected = do_update(encrypt_id, encrypt_user_id)
        if affected == 0 and encrypt_user_id is not None:
            log.debug("投递状态更新按 encrypt_id+user_id 未命中，退化为按 encrypt_id 重试 | encryptId：%s", encrypt_id)
            affected = do_update(encrypt_id, None)
        return affected

    @staticmethod
    def is_success_status(status: Optional[str]) -> bool:
        return status in ("已投递", "重复沟通")

    def insert_delivered_job_if_absent(self, encrypt_id: Optional[str], encrypt_user_id: Optional[str],
                                       status: Optional[str], company_name: Optional[str],
                                       job_name: Optional[str], salary: Optional[str]) -> None:
        if not encrypt_id or not str(encrypt_id).strip() or status is None:
            return
        try:
            if self.exists_boss_job_by_encrypt_id(encrypt_id):
                log.warning("投递成功但状态未写进库（按 encrypt_id 已存在记录）| encryptId：%s | 公司：%s",
                            encrypt_id, company_name)
                return
            entity = {
                "encryptId": encrypt_id,
                "encryptUserId": encrypt_user_id,
                "companyName": company_name,
                "jobName": job_name,
                "salary": salary,
                "deliveryStatus": status,
                "accountKey": self.current_account_key(),
                "jobUrl": f"https://www.zhipin.com/job_detail/{encrypt_id}.html",
            }
            self.insert_boss_job(entity)
            log.warning("投递成功但库内无记录，已兜底补录并计入统计 | encryptId：%s | 公司：%s | 岗位：%s | 状态：%s",
                        encrypt_id, company_name, job_name, status)
        except Exception as exc:
            log.warning("兜底补录投递记录失败：%s", exc)

    def count_delivered_today(self) -> int:
        try:
            start_of_day = f"{db.today_str()}T00:00:00"
            key = self.current_account_key()
            sql = ("SELECT COUNT(*) FROM boss_data WHERE delivery_status = '已投递' AND updated_at >= ?")
            params: list[Any] = [start_of_day]
            scope = self._scope()
            if scope is None or scope.is_default_scope(PLATFORM):
                sql += " AND (account_key IS NULL OR account_key = ?)"
            else:
                sql += " AND account_key = ?"
            params.append(key)
            return int(db.query_scalar(sql, params, default=0, path=self._path()) or 0)
        except Exception as exc:
            log.warning("统计今日投递数失败（按 0 处理，不阻断投递）：%s", exc)
            return 0

    def current_account_key(self) -> str:
        scope = self._scope()
        if scope is None:
            return PLATFORM
        try:
            return scope.key(PLATFORM)
        except Exception:
            return PLATFORM

    def list_chatted_encrypt_ids(self) -> Set[str]:
        ids: Set[str] = set()
        try:
            rows = db.query_all(
                "SELECT encrypt_id FROM boss_data WHERE delivery_status IN ('已投递','重复沟通')", path=self._path())
            for r in rows:
                eid = r.get("encrypt_id")
                if eid and str(eid).strip():
                    ids.add(eid)
        except Exception as exc:
            log.warning("读取已沟通岗位 encryptId 失败（本次不做去重）：%s", exc)
        return ids
