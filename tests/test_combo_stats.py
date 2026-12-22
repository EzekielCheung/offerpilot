"""搜索组合历史产出统计测试。"""

from __future__ import annotations

import shutil
import tempfile
import unittest
from pathlib import Path

from app import db
from app.services.combo_stats_service import ComboStatsService
from app.workers.utils import search_combos


class ComboStatsServiceTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.mkdtemp(prefix="offerpilot-combo-")
        self._db = Path(self._tmp) / "combo.db"
        db.set_db_path(self._db)
        self.svc = ComboStatsService(db_path=self._db)
        self.svc.ensure_tables()

    def tearDown(self):
        db.set_db_path(None)
        shutil.rmtree(self._tmp, ignore_errors=True)

    def test_order_high_output_first_zero_output_last(self):
        # A 高产出（2 次跑共投 10 个）；B 长期零产出（2 次跑 0 个）；C 未探索
        self.svc.record("zhilian", "A", "530", 5)
        self.svc.record("zhilian", "A", "530", 5)
        self.svc.record("zhilian", "B", "530", 0)
        self.svc.record("zhilian", "B", "530", 0)
        combos = search_combos.expand(["C", "B", "A"], ["530"], [], [], [], [])
        ordered = self.svc.order_combos("zhilian", combos)
        self.assertEqual(["A", "C", "B"], [c.keyword for c in ordered])
        # 平台隔离：boss 没有统计时保持原顺序
        self.assertEqual(["C", "B", "A"], [c.keyword for c in self.svc.order_combos("boss", combos)])

    def test_scores(self):
        self.svc.record("boss", "k", "", 1)
        self.assertAlmostEqual(1.0, self.svc.load_scores("boss")[("k", "")])
        self.svc.record("boss", "k", "", 0)
        self.assertAlmostEqual(0.5, self.svc.load_scores("boss")[("k", "")])
        self.assertEqual(0.5, ComboStatsService._score(0, 0))
        self.assertEqual(0.0, ComboStatsService._score(2, 0))
        self.assertEqual(0.25, ComboStatsService._score(1, 0))

    def test_order_empty_or_unknown_combos(self):
        self.assertEqual([], self.svc.order_combos("zhilian", []))
        combos = search_combos.expand(["A"], ["530"], [], [], [], [])
        self.assertEqual(["A"], [c.keyword for c in self.svc.order_combos("zhilian", combos)])

    def test_explore_round_prioritizes_zero_output_combos(self):
        # A 高产出；B 长期零产出（2 次）；D 一次零产出；C 未探索
        self.svc.record("zhilian", "A", "530", 5)
        self.svc.record("zhilian", "A", "530", 5)
        self.svc.record("zhilian", "B", "530", 0)
        self.svc.record("zhilian", "B", "530", 0)
        self.svc.record("zhilian", "D", "530", 0)
        combos = search_combos.expand(["C", "D", "B", "A"], ["530"], [], [], [], [])
        normal = ["A", "C", "D", "B"]
        for _ in range(4):
            ordered = self.svc.order_combos("zhilian", combos)
            self.assertEqual(normal, [c.keyword for c in ordered])
        self.assertEqual(4, self.svc.current_round("zhilian"))
        # 第 5 轮触发探索保底：长期零产出 B 优先，其次一次零产出 D
        ordered = self.svc.order_combos("zhilian", combos)
        self.assertEqual(["B", "D", "A", "C"], [c.keyword for c in ordered])
        self.assertEqual(5, self.svc.current_round("zhilian"))
        # 第 6 轮恢复正常排序；平台轮次独立
        ordered = self.svc.order_combos("zhilian", combos)
        self.assertEqual(normal, [c.keyword for c in ordered])
        self.assertEqual(0, self.svc.current_round("boss"))

    def test_explore_every_can_be_disabled(self):
        svc = ComboStatsService(db_path=self._db, explore_every=0)
        svc.ensure_tables()
        svc.record("liepin", "A", "530", 5)
        svc.record("liepin", "B", "530", 0)
        svc.record("liepin", "B", "530", 0)
        combos = search_combos.expand(["B", "A"], ["530"], [], [], [], [])
        for _ in range(8):
            ordered = svc.order_combos("liepin", combos)
            self.assertEqual(["A", "B"], [c.keyword for c in ordered])


if __name__ == "__main__":
    unittest.main()
