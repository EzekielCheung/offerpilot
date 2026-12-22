"""搜索组合历史产出统计：用于按历史产出排序组合、对长期零产出组合降权。

统计维度为 (platform, keyword, city)：每次跑完一个组合记录本次投递产出，
下一轮按"高产出优先、未探索居中、长期零产出最低"的顺序安排组合。
"""
from __future__ import annotations

import logging
from typing import Any, Dict, List, Optional, Tuple

from app import db

log = logging.getLogger(__name__)


def combo_key(keyword: Optional[str], city: Optional[str]) -> Tuple[str, str]:
    return (str(keyword or "").strip(), str(city or "").strip())


class ComboStatsService:
    # 每 N 轮强制探索一次零产出组合（避免长期零产出组合永远排不到前 N 个）
    EXPLORE_EVERY_ROUNDS = 5

    def __init__(self, db_path=None, explore_every: Optional[int] = None):
        self._db_path = db_path
        self._explore_every = explore_every

    def _path(self):
        return self._db_path

    def ensure_tables(self) -> None:
        try:
            db.execute(
                "CREATE TABLE IF NOT EXISTS combo_stats ("
                " platform TEXT NOT NULL,"
                " keyword TEXT NOT NULL,"
                " city TEXT NOT NULL DEFAULT '',"
                " runs INTEGER DEFAULT 0,"
                " delivered INTEGER DEFAULT 0,"
                " last_delivered_at TEXT,"
                " last_used_at TEXT,"
                " PRIMARY KEY(platform, keyword, city)"
                ")", path=self._path())
            db.execute(
                "CREATE INDEX IF NOT EXISTS idx_combo_stats_platform ON combo_stats(platform)",
                path=self._path())
            # 每平台已执行轮次（用于按轮触发零产出组合探索保底）
            db.execute(
                "CREATE TABLE IF NOT EXISTS combo_rounds ("
                " platform TEXT PRIMARY KEY,"
                " rounds INTEGER NOT NULL DEFAULT 0"
                ")", path=self._path())
        except Exception as exc:
            log.warning("[组合统计] 建表失败：%s", exc)

    def record(self, platform: str, keyword: Optional[str], city: Optional[str],
               delivered: int = 0) -> None:
        """记录一次组合执行结果（runs+1、delivered 累加、刷新最近使用时间）。"""
        p = str(platform or "").strip().lower()
        kw, ct = combo_key(keyword, city)
        if not p:
            return
        now = db.now_iso()
        delivered = max(0, int(delivered or 0))
        try:
            db.execute(
                "INSERT INTO combo_stats(platform, keyword, city, runs, delivered, "
                "last_delivered_at, last_used_at) VALUES(?,?,?,1,?,?,?) "
                "ON CONFLICT(platform, keyword, city) DO UPDATE SET "
                "runs=combo_stats.runs+1, delivered=combo_stats.delivered+excluded.delivered, "
                "last_delivered_at=CASE WHEN excluded.delivered>0 THEN excluded.last_delivered_at "
                "ELSE combo_stats.last_delivered_at END, "
                "last_used_at=excluded.last_used_at",
                (p, kw, ct, delivered, now if delivered > 0 else None, now),
                path=self._path())
        except Exception as exc:
            log.debug("[组合统计] 写入失败（忽略）：%s", exc)

    @staticmethod
    def _score(runs: int, delivered: int) -> float:
        """组合历史产出评分：高产出率高优先，未探索居中，长期零产出最低。"""
        if runs <= 0:
            return 0.5
        if delivered <= 0:
            return 0.25 if runs < 2 else 0.0
        return float(delivered) / float(runs)

    def load_scores(self, platform: str) -> Dict[Tuple[str, str], float]:
        p = str(platform or "").strip().lower()
        out: Dict[Tuple[str, str], float] = {}
        try:
            rows = db.query_all(
                "SELECT keyword, city, runs, delivered FROM combo_stats WHERE platform=?",
                (p,), path=self._path())
            for r in rows or []:
                key = combo_key(r.get("keyword"), r.get("city"))
                out[key] = self._score(int(r.get("runs") or 0), int(r.get("delivered") or 0))
        except Exception as exc:
            log.debug("[组合统计] 读取失败（忽略）：%s", exc)
        return out

    def _next_round(self, platform: str) -> int:
        """记录并返回该平台累计执行轮次（用于探索保底触发）。"""
        p = str(platform or "").strip().lower()
        if not p:
            return 0
        try:
            db.execute(
                "INSERT INTO combo_rounds(platform, rounds) VALUES(?, 1) "
                "ON CONFLICT(platform) DO UPDATE SET rounds = combo_rounds.rounds + 1",
                (p,), path=self._path())
            n = db.query_scalar(
                "SELECT rounds FROM combo_rounds WHERE platform=?", (p,), default=0, path=self._path())
            return int(n or 0)
        except Exception as exc:
            log.debug("[组合统计] 更新轮次失败（忽略）：%s", exc)
            return 0

    def current_round(self, platform: str) -> int:
        try:
            n = db.query_scalar(
                "SELECT rounds FROM combo_rounds WHERE platform=?",
                (str(platform or "").strip().lower(),), default=0, path=self._path())
            return int(n or 0)
        except Exception:
            return 0

    def _zero_output_ranks(self, platform: str) -> Dict[Tuple[str, str], int]:
        """零产出组合的探索优先级：长期零产出优先，其次最久未跑过的优先。"""
        p = str(platform or "").strip().lower()
        rows: List[dict] = []
        try:
            rows = db.query_all(
                "SELECT keyword, city, runs, delivered, last_used_at FROM combo_stats "
                "WHERE platform=? AND runs > 0 AND delivered <= 0",
                (p,), path=self._path())
        except Exception as exc:
            log.debug("[组合统计] 读取零产出组合失败（忽略）：%s", exc)
            return {}
        ranked = sorted(
            rows or [],
            key=lambda r: (
                0 if int(r.get("runs") or 0) >= 2 else 1,
                str(r.get("last_used_at") or ""),
                -int(r.get("runs") or 0),
                combo_key(r.get("keyword"), r.get("city")),
            ),
        )
        return {combo_key(r.get("keyword"), r.get("city")): idx for idx, r in enumerate(ranked)}

    def order_combos(self, platform: str, combos: List[Any]) -> List[Any]:
        """按历史产出评分对组合排序（稳定排序：同分保持原顺序）。

        每 EXPLORE_EVERY_ROUNDS 轮触发一次探索保底：把零产出组合排到前面，
        让长期零产出组合也有机会重新跑一轮，避免永远排不进本轮前 N 个。
        """
        items = list(combos or [])
        if not items:
            return items
        scores = self.load_scores(platform)
        if not scores:
            return items
        round_no = self._next_round(platform)
        explore_every = (
            self.EXPLORE_EVERY_ROUNDS if self._explore_every is None else int(self._explore_every)
        )
        explore = bool(explore_every > 0 and round_no > 0 and round_no % explore_every == 0)
        zero_ranks: Dict[Tuple[str, str], int] = {}
        if explore:
            zero_ranks = self._zero_output_ranks(platform)
            if zero_ranks:
                log.info(
                    "[组合统计] %s 第 %d 轮触发探索保底：优先重试 %d 个零产出组合",
                    platform, round_no, len(zero_ranks),
                )

        def key_fn(combo):
            k = combo_key(getattr(combo, "keyword", None), getattr(combo, "city", None))
            if explore and k in zero_ranks:
                return (0, zero_ranks[k], 0.0)
            return (1, 0, -scores.get(k, 0.5))

        return sorted(items, key=key_fn)
