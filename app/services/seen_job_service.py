"""已见岗位缓存：站点没有"最新发布"排序时，用本地已见集合实现增量扫描。

默认排序下搜索首页常年是同一批岗位；记录最近 N 天已经处理过的岗位，
后续轮次/组合再次遇到时直接跳过，只处理新出现的岗位。
"""

from __future__ import annotations

import logging
import re
import unicodedata
from datetime import datetime, timedelta
from typing import Any, Iterable, Optional, Set

from app import db

log = logging.getLogger(__name__)


def normalize_text(value: Any) -> str:
    """归一化公司名 / 岗位名：NFKC 全半角统一 + 去掉所有空白 + 小写。"""
    s = unicodedata.normalize("NFKC", str(value or ""))
    return re.sub(r"\s+", "", s).lower()


def normalize_city(value: Any) -> str:
    """归一化城市：全半角/空白统一后取城市主体（去掉区县后缀与末尾“市”）。"""
    s = normalize_text(value)
    if not s:
        return ""
    # "北京·朝阳区" / "北京-朝阳区" / "北京,3-5年" 只取第一部分城市名
    s = re.split(r"[·•\-—/|,，、]+", s, maxsplit=1)[0]
    if len(s) > 2 and s.endswith("市"):
        s = s[:-1]
    return s


def cross_key(city: Optional[str], job_title: Optional[str], company_name: Optional[str]) -> str:
    """跨平台统一去重键：归一化的「城市\\u0001标题\\u0001公司」；任一侧为空返回空串。"""
    ci = normalize_city(city)
    t = normalize_text(job_title)
    c = normalize_text(company_name)
    if not ci or not t or not c:
        return ""
    return ci + "\u0001" + t + "\u0001" + c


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
                " city TEXT,"
                " first_seen_at TEXT,"
                " last_seen_at TEXT,"
                " skip_reason TEXT,"
                " PRIMARY KEY(platform, job_key)"
                ")",
                path=self._path(),
            )
            # 旧库兼容：补 city 列
            db.ensure_columns("seen_jobs", {"city": "TEXT"}, path=self._path())
            db.execute(
                "CREATE INDEX IF NOT EXISTS idx_seen_jobs_platform_seen ON seen_jobs(platform, last_seen_at)",
                path=self._path(),
            )
        except Exception as exc:
            log.warning("[已见岗位] 建表失败：%s", exc)

    def list_recent_keys(self, platform: str, days: float = 3.0) -> Set[str]:
        """返回最近 days 天内见过的岗位 key 集合。"""
        p = str(platform or "").strip().lower()
        keys: Set[str] = set()
        try:
            since = (datetime.now() - timedelta(days=max(0.0, float(days)))).isoformat()
            rows = db.query_all(
                "SELECT job_key FROM seen_jobs WHERE platform=? AND last_seen_at >= ?", (p, since), path=self._path()
            )
            for r in rows or []:
                k = str(r.get("job_key") or "").strip()
                if k:
                    keys.add(k)
        except Exception as exc:
            log.debug("[已见岗位] 读取最近已见集合失败（忽略）: %s", exc)
        return keys

    def mark_seen(
        self,
        platform: str,
        job_key: str,
        job_title: str = "",
        company_name: str = "",
        skip_reason: str = "",
        city: str = "",
    ) -> None:
        """记录/刷新一个岗位的最近可见时间（已存在则更新 last_seen_at，不重置 first_seen_at）。"""
        p = str(platform or "").strip().lower()
        k = str(job_key or "").strip()
        if not p or not k:
            return
        now = db.now_iso()
        try:
            db.execute(
                "INSERT INTO seen_jobs(platform, job_key, job_title, company_name, city, "
                "first_seen_at, last_seen_at, skip_reason) VALUES(?,?,?,?,?,?,?,?) "
                "ON CONFLICT(platform, job_key) DO UPDATE SET "
                "last_seen_at=excluded.last_seen_at, skip_reason=excluded.skip_reason, "
                "job_title=excluded.job_title, company_name=excluded.company_name, "
                "city=CASE WHEN excluded.city <> '' THEN excluded.city ELSE seen_jobs.city END",
                (
                    p,
                    k,
                    str(job_title or ""),
                    str(company_name or ""),
                    str(city or ""),
                    now,
                    now,
                    str(skip_reason or ""),
                ),
                path=self._path(),
            )
        except Exception as exc:
            log.debug("[已见岗位] 写入失败（忽略）: %s", exc)

    def mark_seen_many(self, platform: str, keys: Iterable[str], skip_reason: str = "") -> None:
        for k in keys or []:
            self.mark_seen(platform, k, skip_reason=skip_reason)

    def list_cross_platform_keys(self, days: float = 3.0) -> Set[str]:
        """跨平台统一去重键集合（归一化的「城市\\u0001标题\\u0001公司」）。

        来源：
        1) 最近 days 天内所有平台已见 / 已判定的岗位（seen_jobs）；
        2) 三平台已投递记录（历史已投递可能没有写入 seen_jobs，直接查各平台数据表）。

        旧 seen_jobs 记录没有 city 时，用三平台数据表里同「标题+公司」的唯一城市补齐；
        只有城市、标题、公司都齐全才生成键，表不存在或查询失败时静默忽略。
        """
        keys: Set[str] = set()
        # 标题+公司 -> 城市集合（来自三平台数据表全量记录，含未投递，用于补旧 seen 记录）
        title_company_cities: dict = {}

        def remember_city(job_title: Any, company_name: Any, city: Any) -> None:
            t = normalize_text(job_title)
            c = normalize_text(company_name)
            ci = normalize_city(city)
            if t and c and ci:
                title_company_cities.setdefault((t, c), set()).add(ci)

        # 1) 三平台已投递记录（不设时间窗口：已投递过就不再重复投）
        delivered_sources = (
            (
                "zhilian_data",
                "SELECT job_title, company_name, location AS city, delivery_status AS status FROM zhilian_data",
                ("已投递",),
            ),
            (
                "liepin_data",
                "SELECT job_title, comp_name AS company_name, job_area AS city, delivered AS status FROM liepin_data",
                (1,),
            ),
            (
                "boss_data",
                "SELECT job_name AS job_title, company_name, location AS city, delivery_status AS status FROM boss_data",
                ("已投递", "重复沟通"),
            ),
        )
        for _table, sql, ok_status in delivered_sources:
            try:
                rows = db.query_all(sql, path=self._path())
                for r in rows or []:
                    remember_city(r.get("job_title"), r.get("company_name"), r.get("city"))
                    if r.get("status") in ok_status:
                        k = cross_key(r.get("city"), r.get("job_title"), r.get("company_name"))
                        if k:
                            keys.add(k)
            except Exception as exc:
                log.debug("[已见岗位] 读取平台数据失败（忽略）: %s", exc)

        # 2) 最近已见（所有平台，不区分 platform）；旧记录缺城市时按标题+公司唯一城市补齐
        try:
            since = (datetime.now() - timedelta(days=max(0.0, float(days)))).isoformat()
            rows = db.query_all(
                "SELECT city, job_title, company_name FROM seen_jobs WHERE last_seen_at >= ?",
                (since,), path=self._path())
            for r in rows or []:
                city = r.get("city")
                if not normalize_city(city):
                    t = normalize_text(r.get("job_title"))
                    c = normalize_text(r.get("company_name"))
                    cities = title_company_cities.get((t, c)) if t and c else None
                    # 仅当能唯一确定城市时补齐；多城市同名岗位不猜，避免误杀
                    if cities and len(cities) == 1:
                        city = next(iter(cities))
                k = cross_key(city, r.get("job_title"), r.get("company_name"))
                if k:
                    keys.add(k)
        except Exception as exc:
            log.debug("[已见岗位] 读取跨平台已见集合失败（忽略）: %s", exc)
        return keys
