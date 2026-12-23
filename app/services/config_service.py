"""配置服务（对应原 ConfigService）：通用 config 表 + 各平台配置构建入口。"""
from __future__ import annotations

import logging
from typing import Any, Dict, List, Optional

from app import db
from app.workers.boss.boss_config import BossConfig
from app.workers.liepin.liepin_config import LiepinConfig
from app.workers.zhilian.zhilian_config import ZhilianConfig

log = logging.getLogger(__name__)


class ConfigService:
    def __init__(self, db_path=None, liepin_service=None, boss_service=None,
                 zhilian_service=None, blacklist_service=None):
        self._db_path = db_path
        self._liepin_service = liepin_service
        self._boss_service = boss_service
        self._zhilian_service = zhilian_service
        self._blacklist_service = blacklist_service

    def _path(self):
        return self._db_path

    def _deps(self):
        from app import deps
        return deps

    # ==================== config 表 ====================

    def get_all_configs_as_map(self) -> Dict[str, str]:
        rows = db.query_all("SELECT config_key, config_value FROM config", path=self._path())
        return {r["config_key"]: r["config_value"] for r in rows if r.get("config_key") is not None}

    def get_all_configs(self) -> List[Dict[str, Any]]:
        return db.query_all("SELECT * FROM config", path=self._path())

    def get_config_by_key(self, config_key: str) -> Optional[Dict[str, Any]]:
        return db.query_one("SELECT * FROM config WHERE config_key=?", (config_key,), path=self._path())

    def get_configs_by_category(self, category: str) -> List[Dict[str, Any]]:
        return db.query_all("SELECT * FROM config WHERE category=?", (category,), path=self._path())

    def get_config_value(self, config_key: str) -> Optional[str]:
        row = self.get_config_by_key(config_key)
        return row.get("config_value") if row else None

    def require_config_value(self, config_key: str) -> str:
        value = self.get_config_value(config_key)
        if value is None or not str(value).strip():
            raise RuntimeError(f"缺少必要配置: {config_key}")
        return value

    def batch_update_configs(self, config_map: Dict[str, str]) -> int:
        count = 0
        for key, value in config_map.items():
            if self._upsert_config(key, value):
                count += 1
        return count

    def update_config(self, config_key: str, config_value: str) -> bool:
        return self._upsert_config(config_key, config_value)

    def _upsert_config(self, config_key: Optional[str], config_value: Optional[str]) -> bool:
        if not config_key or not str(config_key).strip():
            log.warning("配置键为空，跳过写入")
            return False
        existing = self.get_config_by_key(config_key)
        now = db.now_iso()
        if existing is not None:
            affected = db.execute(
                "UPDATE config SET config_value=?, updated_at=? WHERE id=?",
                (config_value, now, existing["id"]), path=self._path())
            if affected > 0:
                log.info("更新配置: %s", config_key)
                return True
            log.warning("更新配置失败: %s", config_key)
            return False
        db.execute_insert(
            "INSERT INTO config(config_key, config_value, config_type, category, description, created_at, updated_at) "
            "VALUES(?,?,?,?,?,?,?)",
            (config_key, config_value, "string", "custom", "由配置接口自动创建", now, now), path=self._path())
        log.info("配置键不存在，已自动创建: %s", config_key)
        return True

    def create_config(self, config: Dict[str, Any]) -> bool:
        now = db.now_iso()
        db.execute_insert(
            "INSERT INTO config(config_key, config_value, config_type, category, description, created_at, updated_at) "
            "VALUES(?,?,?,?,?,?,?)",
            (config.get("configKey"), config.get("configValue"), config.get("configType"),
             config.get("category"), config.get("description"), now, now), path=self._path())
        log.info("创建配置成功: %s = %s", config.get("configKey"), config.get("configValue"))
        return True

    # ==================== 平台配置入口 ====================

    def _liepin(self):
        if self._liepin_service is not None:
            return self._liepin_service
        return self._deps().get_liepin_service()

    def _boss(self):
        if self._boss_service is not None:
            return self._boss_service
        return self._deps().get_boss_service()

    def _zhilian(self):
        if self._zhilian_service is not None:
            return self._zhilian_service
        return self._deps().get_zhilian_service()

    def _blacklist(self):
        if self._blacklist_service is not None:
            return self._blacklist_service
        return self._deps().get_blacklist_service()

    def get_liepin_config(self) -> LiepinConfig:
        liepin_service = self._liepin()
        entity = liepin_service.get_first_config()
        config = LiepinConfig()

        # 关键词解析
        keywords: List[str] = []
        if entity and entity.get("keywords") is not None:
            raw = str(entity.get("keywords")).strip().replace("，", ",")
            if raw.startswith("[") and raw.endswith("]"):
                raw = raw[1:-1]
            for s in raw.split(","):
                t = s.strip()
                # 兼容 JSON 数组形式（["Agent","大模型"]）：去掉外层引号
                if len(t) >= 2 and ((t[0] == '"' and t[-1] == '"') or (t[0] == "'" and t[-1] == "'")):
                    t = t[1:-1].strip()
                if t:
                    keywords.append(t)
        config.keywords = keywords

        # 城市编码
        city_codes: List[str] = []
        raw_city = entity.get("city") if entity else None
        if raw_city is not None and str(raw_city).strip():
            raw = str(raw_city).strip().replace("，", ",")
            if raw.startswith("[") and raw.endswith("]"):
                raw = raw[1:-1]
            for part in raw.split(","):
                token = re_sub_quotes(part.strip())
                if not token:
                    continue
                if token in ("不限", "全国"):
                    city_codes.clear()
                    city_codes.append("410")
                    break
                code = liepin_service.get_code_by_type_and_name("city", token)
                if code:
                    city_codes.append(code)
                elif liepin_service.get_option_by_type_and_code("city", token) is not None:
                    city_codes.append(token)
                else:
                    log.warning("猎聘配置中的城市 %s 未在 liepin_option 表中找到，按城市码原值使用", token)
                    city_codes.append(token)
        config.city_code = city_codes

        # 区县级城市（容城县）→ 搜索用保定(140030) + 地域过滤
        lp_area_filter: List[str] = []
        if raw_city is not None and str(raw_city).strip():
            for part in str(raw_city).strip().replace("，", ",").split(","):
                token = re_sub_wrapper(part.strip())
                if token in ("容城县", "容城", "130629"):
                    lp_area_filter.append("容城县")
                    if "130629" in city_codes:
                        city_codes.remove("130629")
                    if "140030" not in city_codes:
                        city_codes.append("140030")
                    config.city_code = city_codes
        if lp_area_filter:
            config.area_filter = lp_area_filter
            config.area_filter_scope = ["140030"]
            log.info("猎聘城市含容城县，搜索改用保定 140030，并启用地域过滤 %s", lp_area_filter)

        # 期望城市白名单（2026-12-23）：按配置原值解析成名称，不限/全国 → None
        city_names: List[str] = []
        if raw_city is not None and str(raw_city).strip():
            raw = str(raw_city).strip().replace("，", ",")
            if raw.startswith("[") and raw.endswith("]"):
                raw = raw[1:-1]
            for part in raw.split(","):
                token = re_sub_quotes(part.strip())
                if not token:
                    continue
                if token in ("不限", "全国", "0", "410"):
                    city_names = []
                    break
                name = liepin_service.normalize_city_to_name(token)
                if name and name not in ("不限", "全国") and name not in city_names:
                    city_names.append(name)
        config.city_names = city_names or None

        # 薪资代码
        salary_code = entity.get("salaryCode") if entity else None
        if salary_code is None or not str(salary_code).strip():
            config.salary = ""
        else:
            code_by_name = liepin_service.get_code_by_type_and_name("salary", str(salary_code).strip())
            config.salary = code_by_name if code_by_name else str(salary_code).strip()

        # 筛选（单选，"不限"/空 → None）
        config.experience = _blank_to_null(entity.get("experience") if entity else None)
        config.degree = _blank_to_null(entity.get("degree") if entity else None)
        config.company_size = _blank_to_null(entity.get("companySize") if entity else None)
        config.activity = _blank_to_null(entity.get("activity") if entity else None)

        # 黑名单：统一表（本平台 + 全局）+ 旧 config.blacklist 字段
        blacklist: List[str] = []
        try:
            for v in sorted(self._blacklist().get_values("liepin", None)):
                if v not in blacklist:
                    blacklist.append(v)
        except Exception as exc:
            log.debug("读取猎聘统一黑名单失败: %s", exc)
        if entity and entity.get("blacklist") is not None:
            raw = str(entity.get("blacklist")).strip()
            if raw:
                raw = raw.replace("，", ",").replace("\r", "\n")
                for line in raw.replace("\n", ",").split(","):
                    t = line.strip()
                    if t and t not in blacklist:
                        blacklist.append(t)
        config.blacklist = blacklist
        config.send_resume = bool(entity and entity.get("sendResume") == 1)
        return config

    def get_boss_config(self) -> BossConfig:
        return self._boss().load_boss_config()

    def get_zhilian_config(self) -> ZhilianConfig:
        return self._zhilian().load_zhilian_config()


def _blank_to_null(v: Optional[str]) -> Optional[str]:
    if v is None:
        return None
    t = str(v).strip()
    if not t or t == "不限" or t == "-":
        return None
    return t


def re_sub_quotes(s: str) -> str:
    import re
    return re.sub(r'^"|"$', "", s)


def re_sub_wrapper(s: str) -> str:
    import re
    return re.sub(r'^["\[]|["\]]$', "", s)
