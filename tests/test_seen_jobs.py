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

    def test_cross_key_normalization(self):
        from app.services.seen_job_service import cross_key, normalize_city, normalize_text

        self.assertEqual("python开发", normalize_text(" Python  开发 "))
        self.assertEqual("python开发", normalize_text("Ｐｙｔｈｏｎ开发"))
        self.assertEqual(normalize_text("岗位A"), normalize_text(" 岗位Ａ "))
        # 城市归一化：去掉区县后缀与“市”
        self.assertEqual("北京", normalize_city("北京·朝阳区"))
        self.assertEqual("北京", normalize_city("北京-朝阳区"))
        self.assertEqual("北京", normalize_city("北京市"))
        self.assertEqual("北京", normalize_city("北京, 3-5年, 本科"))
        # 任一侧为空返回空串
        self.assertEqual("", cross_key("北京", "岗位A", ""))
        self.assertEqual("", cross_key("北京", "", "公司A"))
        self.assertEqual("", cross_key("", "岗位A", "公司A"))
        self.assertEqual("", cross_key(None, "岗位A", "公司A"))
        # 同一城市+岗位+公司不同平台写法（空白/全半角/区县）得到相同 key
        self.assertEqual(
            cross_key("北京·朝阳区", "Python 开发", "某某 科技"),
            cross_key("北京市", "ｐｙｔｈｏｎ开发", "某某科技"),
        )
        # 不同城市不视为同一岗位
        self.assertNotEqual(
            cross_key("北京", "Python 开发", "某某科技"),
            cross_key("上海", "Python 开发", "某某科技"),
        )

    def test_list_cross_platform_keys(self):
        from app.services.seen_job_service import cross_key

        # 1) seen_jobs 最近记录跨平台共享；超期不纳入；缺城市/标题/公司的不纳入
        self.svc.mark_seen("liepin", "3001", "岗位D", "公司D", "已判定", "北京")
        self.svc.mark_seen("zhilian", "3002", "岗位E", "公司E", "已判定", "北京")
        self.svc.mark_seen("boss", "enc-3", "", "公司F", "已判定", "北京")
        self.svc.mark_seen("boss", "enc-4", "岗位F", "公司F", "已判定", "")
        old = (datetime.now() - timedelta(days=10)).isoformat()
        db.execute("UPDATE seen_jobs SET last_seen_at=? WHERE job_key='3002'", (old,))

        keys = self.svc.list_cross_platform_keys(3)
        self.assertIn(cross_key("北京", "岗位D", "公司D"), keys)
        self.assertNotIn(cross_key("北京", "岗位E", "公司E"), keys)
        self.assertNotIn(cross_key("北京", "", "公司F"), keys)
        self.assertNotIn(cross_key("", "岗位F", "公司F"), keys)

    def test_list_cross_platform_keys_includes_delivered_tables(self):
        from app.services.seen_job_service import cross_key

        db.execute(
            "CREATE TABLE zhilian_data (job_title TEXT, company_name TEXT, location TEXT, delivery_status TEXT)"
        )
        db.execute(
            "CREATE TABLE liepin_data (job_title TEXT, comp_name TEXT, job_area TEXT, delivered INTEGER)"
        )
        db.execute(
            "CREATE TABLE boss_data (job_name TEXT, company_name TEXT, location TEXT, delivery_status TEXT)"
        )
        db.execute(
            "INSERT INTO zhilian_data VALUES ('岗位G', '公司G', '北京', '已投递')"
        )
        db.execute(
            "INSERT INTO zhilian_data VALUES ('岗位H', '公司H', '北京', '未投递')"
        )
        db.execute(
            "INSERT INTO liepin_data VALUES ('岗位I', '公司I', '上海·浦东新区', 1)"
        )
        db.execute(
            "INSERT INTO boss_data VALUES ('岗位J', '公司J', '深圳', '重复沟通')"
        )
        db.execute(
            "INSERT INTO boss_data VALUES ('岗位K', '公司K', '深圳', '未投递')"
        )

        keys = self.svc.list_cross_platform_keys(3)
        self.assertIn(cross_key("北京", "岗位G", "公司G"), keys)
        self.assertNotIn(cross_key("北京", "岗位H", "公司H"), keys)
        self.assertIn(cross_key("上海", "岗位I", "公司I"), keys)
        self.assertIn(cross_key("深圳", "岗位J", "公司J"), keys)
        self.assertNotIn(cross_key("深圳", "岗位K", "公司K"), keys)

    def test_old_seen_record_without_city_backfilled_from_platform_table(self):
        from app.services.seen_job_service import cross_key

        db.execute(
            "CREATE TABLE zhilian_data (job_title TEXT, company_name TEXT, location TEXT, delivery_status TEXT)"
        )
        db.execute(
            "CREATE TABLE liepin_data (job_title TEXT, comp_name TEXT, job_area TEXT, delivered INTEGER)"
        )
        db.execute(
            "CREATE TABLE boss_data (job_name TEXT, company_name TEXT, location TEXT, delivery_status TEXT)"
        )
        db.execute("INSERT INTO zhilian_data VALUES ('岗位X', '公司X', '广州', '未投递')")
        # 旧记录：只有标题和公司、没有城市
        self.svc.mark_seen("boss", "enc-x", "岗位X", "公司X", "已判定")
        keys = self.svc.list_cross_platform_keys(3)
        self.assertIn(cross_key("广州", "岗位X", "公司X"), keys)

        # 同一标题+公司在两个城市出现：无法唯一确定，不补齐（避免误杀）
        db.execute("INSERT INTO zhilian_data VALUES ('岗位Y', '公司Y', '北京', '未投递')")
        db.execute("INSERT INTO zhilian_data VALUES ('岗位Y', '公司Y', '上海', '未投递')")
        self.svc.mark_seen("boss", "enc-y", "岗位Y", "公司Y", "已判定")
        keys = self.svc.list_cross_platform_keys(3)
        self.assertNotIn(cross_key("北京", "岗位Y", "公司Y"), keys)
        self.assertNotIn(cross_key("上海", "岗位Y", "公司Y"), keys)

    def test_mark_seen_without_city_keeps_existing_city(self):
        self.svc.mark_seen("boss", "enc-z", "岗位Z", "公司Z", "已判定", "广州")
        self.svc.mark_seen("boss", "enc-z", "岗位Z", "公司Z", "已投递", "")
        row = db.query_one("SELECT city FROM seen_jobs WHERE platform='boss' AND job_key='enc-z'")
        self.assertEqual("广州", row["city"])

    def test_cross_platform_check_methods(self):
        from app.services.seen_job_service import cross_key
        from app.workers.boss.boss import Boss
        from app.workers.liepin.liepin import Liepin
        from app.workers.zhilian.zhilian import ZhiLian

        k = cross_key("北京·朝阳区", "岗位L", "公司L")
        for cls, attr in ((Boss, "_cross_seen_keys"), (Liepin, "cross_seen_keys"), (ZhiLian, "cross_seen_keys")):
            obj = object.__new__(cls)
            setattr(obj, attr, {k})
            if cls is Boss:
                self.assertTrue(obj._is_cross_seen("北京", "岗位L", "公司L"))
                self.assertFalse(obj._is_cross_seen("上海", "岗位L", "公司L"))
                self.assertFalse(obj._is_cross_seen("北京", "岗位M", "公司M"))
            else:
                self.assertTrue(obj.is_cross_seen("北京", "岗位L", "公司L"))
                self.assertFalse(obj.is_cross_seen("上海", "岗位L", "公司L"))
                self.assertFalse(obj.is_cross_seen("北京", "岗位M", "公司M"))
            # 空集合 / 未加载时放行
            setattr(obj, attr, None)
            self.assertFalse(
                obj._is_cross_seen("北京", "岗位L", "公司L")
                if cls is Boss
                else obj.is_cross_seen("北京", "岗位L", "公司L")
            )


if __name__ == "__main__":
    unittest.main()
