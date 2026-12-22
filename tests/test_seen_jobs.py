"""岗位新鲜度解析与已见岗位缓存测试。"""

from __future__ import annotations

import shutil
import tempfile
import time
import unittest
from datetime import datetime, timedelta
from pathlib import Path

from app import db
from app.services.seen_job_service import SeenJobService
from app.workers.utils import job_freshness


class JobFreshnessTest(unittest.TestCase):
    def test_parse_variants(self):
        self.assertIsNotNone(job_freshness.parse_publish_time("今日更新"))
        self.assertIsNotNone(job_freshness.parse_publish_time("刚刚更新"))
        self.assertIsNotNone(job_freshness.parse_publish_time("昨天更新"))
        self.assertIsNotNone(job_freshness.parse_publish_time("3小时前"))
        self.assertIsNotNone(job_freshness.parse_publish_time("2天前"))
        self.assertIsNotNone(job_freshness.parse_publish_time("12月3日更新"))
        self.assertIsNotNone(job_freshness.parse_publish_time("2026-12-01"))
        self.assertIsNotNone(job_freshness.parse_publish_time("2026年12月1日"))
        self.assertIsNotNone(job_freshness.parse_publish_time(int(time.time())))
        self.assertIsNone(job_freshness.parse_publish_time(""))
        self.assertIsNone(job_freshness.parse_publish_time(None))
        self.assertIsNone(job_freshness.parse_publish_time("面议"))
        dt = job_freshness.parse_publish_time("12月3日更新")
        self.assertEqual((12, 3), (dt.month, dt.day))

    def test_is_stale(self):
        base = datetime(2026, 12, 22, 12, 0, 0)
        self.assertTrue(job_freshness.is_stale("2026-11-01", 30, now=base))
        self.assertFalse(job_freshness.is_stale("2026-12-20", 30, now=base))
        # 解析失败 / 空值放行
        self.assertFalse(job_freshness.is_stale("", 30, now=base))
        self.assertFalse(job_freshness.is_stale(None, 30, now=base))
        self.assertFalse(job_freshness.is_stale("面议", 30, now=base))
        # 阈值为 0 表示不限制
        self.assertFalse(job_freshness.is_stale("2020-01-01", 0, now=base))

    def test_liepin_is_stale_job(self):
        from app.workers.liepin.liepin import Liepin

        obj = object.__new__(Liepin)
        self.assertTrue(obj.is_stale_job({"jobPublishTime": "2020年1月1日更新"}))
        self.assertFalse(obj.is_stale_job({"jobPublishTime": "今日更新"}))
        self.assertFalse(obj.is_stale_job({"jobPublishTime": ""}))
        self.assertFalse(obj.is_stale_job({}))


class SeenJobServiceTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.mkdtemp(prefix="offerpilot-seen-")
        self._db = Path(self._tmp) / "seen.db"
        db.set_db_path(self._db)
        self.svc = SeenJobService(db_path=self._db)
        self.svc.ensure_tables()

    def tearDown(self):
        db.set_db_path(None)
        shutil.rmtree(self._tmp, ignore_errors=True)

    def test_mark_and_list_recent(self):
        self.svc.mark_seen("zhilian", "岗位A\u0001公司A", "岗位A", "公司A", "已判定")
        self.svc.mark_seen("boss", "enc-1", "岗位B", "公司B", "已投递")
        self.assertIn("岗位A\u0001公司A", self.svc.list_recent_keys("zhilian", 3))
        self.assertNotIn("岗位A\u0001公司A", self.svc.list_recent_keys("boss", 3))
        self.assertIn("enc-1", self.svc.list_recent_keys("boss", 3))

    def test_upsert_keeps_first_seen_and_updates_reason(self):
        self.svc.mark_seen("liepin", "1001", "岗位A", "公司A", "已判定")
        first = db.query_one(
            "SELECT first_seen_at, skip_reason FROM seen_jobs WHERE platform='liepin' AND job_key='1001'"
        )
        self.svc.mark_seen("liepin", "1001", "岗位A", "公司A", "已投递")
        row = db.query_one(
            "SELECT first_seen_at, skip_reason FROM seen_jobs WHERE platform='liepin' AND job_key='1001'"
        )
        self.assertEqual(first["first_seen_at"], row["first_seen_at"])
        self.assertEqual("已投递", row["skip_reason"])

    def test_expired_keys_are_not_returned(self):
        self.svc.mark_seen("liepin", "2002", "岗位C", "公司C", "已判定")
        old = (datetime.now() - timedelta(days=10)).isoformat()
        db.execute("UPDATE seen_jobs SET last_seen_at=? WHERE platform='liepin' AND job_key='2002'", (old,))
        self.assertNotIn("2002", self.svc.list_recent_keys("liepin", 3))


if __name__ == "__main__":
    unittest.main()
