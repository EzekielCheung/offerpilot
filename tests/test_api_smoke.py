"""FastAPI 接口冒烟测试（使用临时数据库与模板库）。"""
from __future__ import annotations

import os
import shutil
import tempfile
import unittest
from pathlib import Path

from fastapi.testclient import TestClient

from app import bootstrap, config, db, deps


class ApiSmokeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmp = tempfile.mkdtemp(prefix="offerpilot-api-")
        cls._db = Path(cls._tmp) / "offerpilot.db"
        shutil.copy2(config.DB_TEMPLATE_RESOURCE, cls._db)
        db.set_db_path(cls._db)
        deps.reset()
        bootstrap.initialize_services()
        # 简历文件存到临时目录，避免污染项目 data/ 目录
        from app.services.boss_resume_image_service import BossResumeImageService
        deps._singletons["boss_resume_image_service"] = BossResumeImageService(Path(cls._tmp) / "resume")
        os.environ["OFFERPILOT_SKIP_BOOTSTRAP"] = "1"
        os.environ["OFFERPILOT_INIT_BROWSERS"] = "false"
        os.environ["OFFERPILOT_OPEN_BROWSER"] = "false"
        from app.main import app
        cls.app = app

    @classmethod
    def tearDownClass(cls):
        os.environ.pop("OFFERPILOT_SKIP_BOOTSTRAP", None)
        deps.reset()
        db.set_db_path(None)
        shutil.rmtree(cls._tmp, ignore_errors=True)

    def test_health_and_static(self):
        with TestClient(self.app) as client:
            r = client.get("/api/health")
            self.assertEqual(200, r.status_code)
            self.assertEqual("UP", r.json()["status"])
            r = client.get("/boss")
            self.assertEqual(200, r.status_code)
            self.assertIn("<html", r.text.lower())
            r = client.get("/")
            self.assertEqual(200, r.status_code)
            self.assertEqual(404, client.get("/api/not-exist").status_code)

    def test_boss_config_roundtrip(self):
        with TestClient(self.app) as client:
            body = client.get("/api/boss/config").json()
            self.assertIn("config", body)
            self.assertTrue(len(body["options"]["city"]) > 0)
            self.assertTrue(len(body["blacklist"]) > 0)
            saved = client.put("/api/boss/config", json={
                "keywords": "大模型, RAG",
                "cityCode": "[上海,北京]",
                "experience": "[3-5年]",
                "degree": "[本科]",
                "salary": "[20-50K]",
                "jobType": "不限",
                "sayHi": "你好",
                "allowRepeatChat": 1,
                "repeatChatMessages": "第一条\n第二条",
            }).json()
            self.assertEqual('["大模型","RAG"]', saved["keywords"])
            self.assertEqual("[上海,北京]", saved["cityCode"])
            self.assertEqual("[本科]", saved["degree"])
            self.assertEqual(1, saved["allowRepeatChat"])
            self.assertEqual("第一条\n第二条", saved["repeatChatMessages"])

    def test_platform_configs_and_local_filter(self):
        with TestClient(self.app) as client:
            lc = client.put("/api/liepin/config", json={
                "keywords": '["Agent"]', "city": "上海,北京", "salaryCode": "15$30"}).json()
            self.assertEqual("上海,北京", lc["city"])
            zc = client.put("/api/zhilian/config", json={
                "keywords": "Agent,大模型", "cityCode": "538", "salary": "35000,50000"}).json()
            self.assertEqual("538", zc["cityCode"])
            self.assertTrue(len(client.get("/api/zhilian/config").json()["options"]["city"]) > 0)
            lf = client.post("/api/local-filter", json={
                "degree": "本科,大专", "experience": "3-5年", "companySize": "100-499人",
                "salaryMin": 15, "salaryMax": 30, "activity": "一天以内", "relevance": 1,
                "relevanceInclude": "Agent,大模型"}).json()
            self.assertTrue(lf["success"])
            got = client.get("/api/local-filter").json()
            self.assertEqual("本科,大专", got["data"]["degree"])
            self.assertIn("1年以内", got["options"]["experience"])
            self.assertEqual(["猎聘"], got["optionPlatforms"]["experience"]["1年以内"])

    def test_blacklist_and_accounts(self):
        with TestClient(self.app) as client:
            data = client.get("/api/blacklist/all").json()["data"]
            self.assertTrue(len(data) > 0)
            added = client.post("/api/blacklist/boss", json={"type": "company", "value": "测试公司"}).json()
            self.assertTrue(added["success"])
            unified = client.get("/api/blacklist/all").json()["data"]
            row = next(x for x in unified if x["value"] == "测试公司")
            self.assertEqual("all", row["platform"])
            self.assertTrue(client.delete(f"/api/blacklist/all/{row['id']}").json()["success"])

            accounts = client.get("/api/accounts").json()
            self.assertTrue(accounts["success"])
            self.assertGreaterEqual(len(accounts["data"]), 3)
            created = client.post("/api/accounts", json={
                "platform": "boss", "name": "接口测试副号", "remark": "测试"}).json()
            self.assertTrue(created["success"])
            acc_id = created["data"]["id"]
            self.assertFalse(created["data"]["active"])
            # 激活会触发浏览器切换，这里只验证更新与删除保护逻辑
            self.assertTrue(client.put(f"/api/accounts/{acc_id}", json={"remark": "已更新"}).json()["success"])
            self.assertTrue(client.delete(f"/api/accounts/{acc_id}").json()["success"])
            default_boss = next(a for a in accounts["data"] if a["platform"] == "boss" and a["active"])
            self.assertFalse(client.delete(f"/api/accounts/{default_boss['id']}").json()["success"])

    def test_config_risk_and_stats(self):
        with TestClient(self.app) as client:
            self.assertTrue(client.get("/api/config").json()["success"])
            self.assertTrue(client.put("/api/config/RISK_BATCH_SIZE", json={"value": "5"}).json()["success"])
            self.assertEqual("5", client.get("/api/config/risk").json()["data"]["RISK_BATCH_SIZE"])
            self.assertEqual("5", client.get("/api/config/RISK_BATCH_SIZE").json()["data"]["configValue"])
            ov = client.get("/api/stats/overview").json()
            self.assertEqual({"boss", "liepin", "zhilian"}, set(ov["platforms"].keys()))
            for platform in ("boss", "liepin", "zhilian"):
                st = client.get(f"/api/{platform}/status").json()
                self.assertFalse(st.get("isRunning"))
                r = client.post(f"/api/{platform}/start")
                self.assertEqual(400, r.status_code)
                self.assertEqual("not_logged_in", r.json()["status"])
            self.assertTrue(client.get("/api/cookie?platform=boss").json()["success"])
            self.assertIn("initialized", client.get("/api/playwright/status").json())

    def test_sse_format_and_registry(self):
        import asyncio
        from app.routers.common import sse_format
        from app.services.sse_registry import SseEmitterRegistry

        self.assertEqual("event: connected\ndata: {\"a\": 1}\n\n", sse_format("connected", '{"a": 1}'))

        async def scenario():
            registry = SseEmitterRegistry("test")
            conn = registry.create()
            await registry.broadcast("progress", "hello")
            await registry.heartbeat()
            first = await asyncio.wait_for(conn.queue.get(), timeout=1)
            second = await asyncio.wait_for(conn.queue.get(), timeout=1)
            registry.remove(conn)
            return first, second, registry.is_empty()

        first, second, empty = asyncio.run(scenario())
        self.assertEqual(("progress", "hello"), first)
        self.assertEqual(("ping", "keep-alive"), second)
        self.assertTrue(empty)


    def test_resume_image_and_misc_endpoints(self):
        with TestClient(self.app) as client:
            import base64
            payload = base64.b64decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
            )
            r = client.post("/api/boss/config/resume-image",
                            files={"file": ("resume.png", payload, "image/png")})
            self.assertEqual(200, r.status_code, r.text)
            body = r.json()
            self.assertTrue(body["success"])
            self.assertTrue(body["resumeImage"]["exists"])
            r = client.get("/api/boss/config/resume-image/content")
            self.assertEqual(200, r.status_code)
            self.assertEqual(payload, r.content)

            r = client.post("/api/config", json={"TEST_KEY_A": "1", "TEST_KEY_B": "2"})
            self.assertEqual(2, r.json()["updateCount"])
            self.assertEqual("1", client.get("/api/config/TEST_KEY_A").json()["data"]["configValue"])
            self.assertTrue(client.get("/api/config/health").json()["success"])
            self.assertTrue(client.get("/api/boss/health").json()["success"])
            self.assertTrue(client.get("/api/liepin/health").json()["success"])
            self.assertTrue(client.get("/api/zhilian/health").json()["success"])
            self.assertTrue(client.get("/api/liepin/cookie").json()["success"])
            self.assertTrue(client.get("/api/zhilian/cookie").json()["success"])
            # 未运行时暂停/停止接口的拒绝行为
            self.assertEqual(400, client.post("/api/boss/stop").status_code)
            self.assertFalse(client.post("/api/boss/pause").json()["success"])
            self.assertFalse(client.post("/api/zhilian/resume").json()["success"])


if __name__ == "__main__":
    unittest.main()
