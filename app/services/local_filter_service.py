"""本地判定配置服务（对应原 LocalFilterService，三个平台共用一套配置）。"""
from __future__ import annotations

import logging
import threading
from typing import Any, Dict, List, Optional

from app import db
from app.schemas import row_to_local_filter

log = logging.getLogger(__name__)

SINGLETON_ID = 1
DEFAULT_DIRECTIONS = ""
# 三平台筛选字段选项并集（BOSS / 猎聘 / 智联的学历、经验、规模、活跃度档位）
DEGREE_OPTIONS = ["不限", "博士", "硕士", "本科", "大专", "中专/中技", "高中", "初中及以下"]
EXPERIENCE_OPTIONS = [
    "不限", "经验不限", "在校生", "应届生", "应届毕业生",
    "1年以内", "1年以下", "1-3年", "3-5年", "5-10年", "10年以上",
]
COMPANY_SIZE_OPTIONS = [
    "不限", "0-20人", "20人以下", "1-49人", "50-99人", "20-99人",
    "100-299人", "300-499人", "100-499人", "500-999人",
    "1000-2000人", "2000-5000人", "5000-10000人", "5000-9999人",
    "1000-9999人", "10000人以上",
]
ACTIVITY_OPTIONS = [
    "不限", "在线", "今日活跃", "一日内活跃", "三日内活跃",
    "一天以内", "三天以内", "一周以内", "一个月以内",
]

PLATFORM_BOSS = "BOSS"
PLATFORM_LIEPIN = "猎聘"
PLATFORM_ZHILIAN = "智联"
ALL_PLATFORMS = [PLATFORM_BOSS, PLATFORM_LIEPIN, PLATFORM_ZHILIAN]

# 每个筛选档位来自哪些平台（用于本地判定页在选项后展示平台来源）
OPTION_PLATFORMS: Dict[str, Dict[str, List[str]]] = {
    "degree": {
        "不限": ALL_PLATFORMS,
        "博士": [PLATFORM_BOSS, PLATFORM_LIEPIN],
        "硕士": ALL_PLATFORMS,
        "本科": ALL_PLATFORMS,
        "大专": ALL_PLATFORMS,
        "中专/中技": ALL_PLATFORMS,
        "高中": ALL_PLATFORMS,
        "初中及以下": ALL_PLATFORMS,
    },
    "experience": {
        "不限": ALL_PLATFORMS,
        "经验不限": [PLATFORM_BOSS, PLATFORM_ZHILIAN],
        "在校生": [PLATFORM_BOSS],
        "应届生": [PLATFORM_LIEPIN],
        "应届毕业生": [PLATFORM_BOSS],
        "1年以内": [PLATFORM_LIEPIN],
        "1年以下": [PLATFORM_BOSS, PLATFORM_ZHILIAN],
        "1-3年": ALL_PLATFORMS,
        "3-5年": ALL_PLATFORMS,
        "5-10年": ALL_PLATFORMS,
        "10年以上": ALL_PLATFORMS,
    },
    "companySize": {
        "不限": ALL_PLATFORMS,
        "0-20人": [PLATFORM_BOSS],
        "20人以下": [PLATFORM_ZHILIAN],
        "1-49人": [PLATFORM_LIEPIN],
        "50-99人": [PLATFORM_LIEPIN],
        "20-99人": [PLATFORM_BOSS, PLATFORM_ZHILIAN],
        "100-299人": [PLATFORM_ZHILIAN],
        "300-499人": [PLATFORM_ZHILIAN],
        "100-499人": [PLATFORM_BOSS, PLATFORM_LIEPIN],
        "500-999人": ALL_PLATFORMS,
        "1000-2000人": [PLATFORM_LIEPIN],
        "2000-5000人": [PLATFORM_LIEPIN],
        "5000-10000人": [PLATFORM_LIEPIN],
        # 本地判定旧档位，语义等同猎聘的 5000-10000人（split 会做归一化）
        "5000-9999人": [PLATFORM_LIEPIN],
        "1000-9999人": [PLATFORM_BOSS, PLATFORM_ZHILIAN],
        "10000人以上": ALL_PLATFORMS,
    },
    "activity": {
        "不限": ALL_PLATFORMS,
        "在线": [PLATFORM_ZHILIAN],
        "今日活跃": [PLATFORM_BOSS, PLATFORM_ZHILIAN],
        "一日内活跃": [PLATFORM_BOSS],
        "三日内活跃": [PLATFORM_BOSS],
        "一天以内": [PLATFORM_LIEPIN],
        "三天以内": [PLATFORM_LIEPIN],
        "一周以内": [PLATFORM_LIEPIN],
        "一个月以内": [PLATFORM_LIEPIN],
    },
}

# 旧版本内置的默认方向词：启动时若库里仍是这套原样默认值，则清空为不限方向
LEGACY_DEFAULT_DIRECTIONS = "Agent,智能体,大模型,LLM,RAG,AI应用"


class LocalFilterService:
    def __init__(self, db_path=None):
        self._db_path = db_path
        self._migration_tried = False
        self._lock = threading.Lock()

    def _path(self):
        return self._db_path

    def ensure_table_exists(self) -> None:
        try:
            db.execute(
                "CREATE TABLE IF NOT EXISTS local_filter_config ("
                " id            INTEGER PRIMARY KEY,"
                " degree        TEXT,"
                " experience    TEXT,"
                " company_size  TEXT,"
                " salary_min    INTEGER,"
                " salary_max    INTEGER,"
                " activity      TEXT,"
                " relevance     INTEGER DEFAULT 1,"
                " relevance_include TEXT,"
                " updated_at    DATETIME"
                ")", path=self._path())
            log.info("[本地判定] 配置表检查完成")
        except Exception as exc:
            log.warning("[本地判定] 建表失败（可能表已存在）: %s", exc)
        try:
            db.ensure_columns("local_filter_config", {"relevance_include": "TEXT"}, path=self._path())
        except Exception:
            pass
        # 旧版默认方向词（AI 岗位方向）迁移为不限方向；用户自定义的方向词保持不动
        try:
            changed = db.execute(
                "UPDATE local_filter_config SET relevance=0, relevance_include='', updated_at=? "
                "WHERE id=? AND relevance=1 AND relevance_include=?",
                (db.now_iso(), SINGLETON_ID, LEGACY_DEFAULT_DIRECTIONS), path=self._path())
            if changed:
                log.info("[本地判定] 已清除旧版内置默认投递方向词，改为不限方向（用户自定义方向不受影响）")
        except Exception:
            pass
        try:
            if not db.query_one("SELECT * FROM local_filter_config WHERE id=?", (SINGLETON_ID,), path=self._path()):
                db.execute(
                    "INSERT INTO local_filter_config(id, relevance, relevance_include, updated_at) "
                    "VALUES(?,?,?,?)",
                    (SINGLETON_ID, 0, DEFAULT_DIRECTIONS, db.now_iso()), path=self._path())
                log.info("[本地判定] 已写入默认配置行（全部不限，未限定投递方向）")
        except Exception as exc:
            log.warning("[本地判定] 初始化默认配置失败: %s", exc)

    def get(self) -> Dict[str, Any]:
        c = None
        try:
            c = row_to_local_filter(
                db.query_one("SELECT * FROM local_filter_config WHERE id=?", (SINGLETON_ID,), path=self._path()))
        except Exception as exc:
            log.warning("[本地判定] 读取配置失败，使用默认值: %s", exc)
        if c is not None and self._is_empty_filter(c) and not self._migration_tried:
            self._migration_tried = True
            migrated = self._migrate_from_liepin()
            if migrated is not None:
                log.info("[本地判定] 统一配置为空，已从猎聘配置继承：学历=%s, 经验=%s, 规模=%s, 活跃=%s",
                         migrated.get("degree"), migrated.get("experience"),
                         migrated.get("companySize"), migrated.get("activity"))
                return migrated
        if c is not None:
            return c
        return row_to_local_filter(None)

    @staticmethod
    def _is_empty_filter(c: Dict[str, Any]) -> bool:
        def blank(v):
            return v is None or not str(v).strip()
        return (blank(c.get("degree")) and blank(c.get("experience")) and blank(c.get("companySize"))
                and blank(c.get("activity")) and c.get("salaryMin") is None and c.get("salaryMax") is None)

    def _migrate_from_liepin(self) -> Optional[Dict[str, Any]]:
        try:
            row = db.query_one(
                "SELECT degree, experience, company_size, activity FROM liepin_config LIMIT 1", path=self._path())
            if not row:
                return None
            return {
                "id": SINGLETON_ID,
                "degree": row.get("degree"),
                "experience": row.get("experience"),
                "companySize": row.get("company_size"),
                "salaryMin": None,
                "salaryMax": None,
                "activity": row.get("activity"),
                "relevance": 0,
                "relevanceInclude": "",
                "updatedAt": None,
            }
        except Exception as exc:
            log.debug("[本地判定] 从猎聘配置继承失败（表可能尚未创建）: %s", exc)
            return None

    def save(self, entity: Dict[str, Any]) -> Dict[str, Any]:
        if entity is None:
            raise ValueError("配置不能为空")
        data = dict(entity)
        data["id"] = SINGLETON_ID
        data.setdefault("relevance", None)
        if data.get("relevance") is None:
            data["relevance"] = 0
        updated_at = db.now_iso()
        existing = None
        try:
            existing = db.query_one("SELECT * FROM local_filter_config WHERE id=?", (SINGLETON_ID,), path=self._path())
        except Exception:
            pass
        if existing is None:
            db.execute(
                "INSERT INTO local_filter_config(id, degree, experience, company_size, salary_min, salary_max, "
                "activity, relevance, relevance_include, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                (SINGLETON_ID, data.get("degree"), data.get("experience"), data.get("companySize"),
                 data.get("salaryMin"), data.get("salaryMax"), data.get("activity"),
                 data.get("relevance"), data.get("relevanceInclude"), updated_at), path=self._path())
        else:
            db.execute(
                "UPDATE local_filter_config SET degree=?, experience=?, company_size=?, salary_min=?, "
                "salary_max=?, activity=?, relevance=?, relevance_include=?, updated_at=? WHERE id=?",
                (data.get("degree"), data.get("experience"), data.get("companySize"),
                 data.get("salaryMin"), data.get("salaryMax"), data.get("activity"),
                 data.get("relevance"), data.get("relevanceInclude"), updated_at, SINGLETON_ID),
                path=self._path())
        data["updatedAt"] = updated_at
        log.info("[本地判定] 配置已保存: 学历=%s, 经验=%s, 规模=%s, 薪资=%s-%s, 活跃=%s, 方向闸门=%s",
                 data.get("degree"), data.get("experience"), data.get("companySize"),
                 data.get("salaryMin"), data.get("salaryMax"), data.get("activity"), data.get("relevance"))
        return data

    def _boss_extra_names(self) -> Dict[str, List[str]]:
        """读取 BOSS 选项表里额外的学历/经验/规模档位（统一归到 BOSS 平台）。"""
        extra: Dict[str, List[str]] = {"degree": [], "experience": [], "companySize": []}
        try:
            from app import deps
            boss = deps.get_boss_service()
            for key, opt_type in (("degree", "degree"), ("experience", "experience"),
                                  ("companySize", "scale")):
                for opt in boss.get_options_by_type(opt_type) or []:
                    name = str((opt or {}).get("name") or "").strip()
                    if name and name not in extra[key]:
                        extra[key].append(name)
        except Exception as exc:
            log.debug("[本地判定] 读取平台选项并集失败（使用内置并集）: %s", exc)
        return extra

    def options(self) -> Dict[str, List[str]]:
        """本地判定页筛选项：三平台筛选字段的并集（并补充 BOSS 选项表里额外的档位）。"""
        out: Dict[str, List[str]] = {
            "degree": list(DEGREE_OPTIONS),
            "experience": list(EXPERIENCE_OPTIONS),
            "companySize": list(COMPANY_SIZE_OPTIONS),
            "activity": list(ACTIVITY_OPTIONS),
        }
        for key, names in self._boss_extra_names().items():
            for name in names:
                if name not in out[key]:
                    out[key].append(name)
        return out

    def option_platforms(self) -> Dict[str, Dict[str, List[str]]]:
        """每个筛选档位对应的平台来源（如 1年以内 -> [猎聘]）。"""
        extras = self._boss_extra_names()
        out: Dict[str, Dict[str, List[str]]] = {}
        for key in ("degree", "experience", "companySize", "activity"):
            mapping: Dict[str, List[str]] = {}
            names = list(OPTION_PLATFORMS.get(key, {}).keys())
            for name in extras.get(key, []):
                if name not in names:
                    names.append(name)
            for name in names:
                plats = list(OPTION_PLATFORMS.get(key, {}).get(name) or [])
                if not plats and name in extras.get(key, []):
                    plats = [PLATFORM_BOSS]
                mapping[name] = plats
            out[key] = mapping
        return out

    @staticmethod
    def split(value: Optional[str]) -> List[str]:
        out: List[str] = []
        if value is None or not value.strip():
            return out
        import re
        for part in re.split(r"[,，\r\n]+", value):
            v = part.strip()
            if not v:
                continue
            if v == "5000-10000人":
                v = "5000-9999人"
            out.append(v)
        return out
