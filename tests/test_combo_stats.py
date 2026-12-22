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


if __name__ == "__main__":
    unittest.main()
