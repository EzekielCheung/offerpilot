"""AI 简历解析、BGE/LangGraph 匹配与待投递区测试（全部使用假模型，不下载模型）。"""

from __future__ import annotations

import json
import math
import os
import shutil
import tempfile
import time
import unittest
from pathlib import Path

from app import bootstrap, config, db, deps
from app.ai import embedding_service, job_match_graph, match_config, vector_store
from app.ai import llm_client as llm_module
from app.ai.job_match_graph import run_match
from app.services.job_match_service import JobMatchService
from app.services.resume_service import ResumeService, chunk_text
from fastapi.testclient import TestClient


class FakeEmbedder:
    def __init__(self, mapping=None):
        self.mapping = mapping or {}

    def is_available(self) -> bool:
        return True

    def model_name(self) -> str:
        return "fake-bge"

    def encode(self, texts):
        out = []
        for text in texts:
            s = str(text or "")
            vec = None
            for key, value in self.mapping.items():
                if key in s:
                    vec = value
                    break
            if vec is None:
                if "JD_TEST" in s:
                    vec = [0.55, math.sqrt(1 - 0.55 * 0.55)]
                elif "AUTO_TEST" in s:
                    vec = [1.0, 0.0]
                elif "SKIP_TEST" in s:
                    vec = [0.1, math.sqrt(1 - 0.1 * 0.1)]
                elif "FALLBACK_TEST" in s:
                    raise RuntimeError("fake embed failed")
                else:
                    vec = [1.0, 0.0]
            out.append(list(vec))
        return out


class FakeLlm:
    def __init__(self, score=80.0, raise_error=False):
        self.score = score
        self.raise_error = raise_error
        self.calls = 0

    def judge(self, jd_text, resume_text, matched_chunks, cfg):
        self.calls += 1
        if self.raise_error:
            raise RuntimeError("fake llm down")
        return {
            "score": self.score,
            "matchedSkills": ["Python", "RAG"],
            "missingSkills": ["Kubernetes"],
            "reasons": ["技能与项目经历匹配"],
            "suggestedGreeting": "您好，我有 Python 与大模型项目经验，希望进一步沟通。",
        }


def _resume_state(embedder=None, llm=None, cfg=None, jd="JD_TEST 岗位描述"):
    resume = {"id": 1, "raw_text": "候选人熟悉 Python、FastAPI 与大模型 RAG 项目"}
    chunks = [
        {
            "chunk_index": 0,
            "section": "项目经历",
            "content": "使用 Python 和 FastAPI 开发 RAG 检索增强项目，负责大模型应用落地。",
            "embedding_vec": [1.0, 0.0],
        }
    ]
    c = dict(match_config.DEFAULT_CONFIG)
    c.update({"llmEnabled": False, "autoApplyScore": 75.0, "skipScore": 45.0})
    if cfg:
        c.update(cfg)
    return {
        "jd_text": jd,
        "resume": resume,
        "chunks": chunks,
        "config": c,
        "embedder": embedder or FakeEmbedder(),
        "llm_client": llm,
    }


class ChunkAndVectorTest(unittest.TestCase):
    def test_chunk_text_keeps_sections(self):
        text = (
            "个人优势\n熟悉 Python 与大模型应用开发。\n\n"
            "项目经历\n负责 RAG 知识库检索项目，使用 FastAPI 与向量数据库。\n" + "详细内容" * 100 + "\n\n"
            "教育经历\n本科 计算机科学与技术"
        )
        chunks = chunk_text(text, chunk_size=200, overlap=40)
        self.assertTrue(len(chunks) >= 2)
        sections = {c["section"] for c in chunks}
        self.assertIn("个人优势", sections)
        self.assertIn("项目经历", sections)
        self.assertIn("教育经历", sections)
        self.assertTrue(all(c["content"].strip() for c in chunks))

    def test_vector_roundtrip_and_calibration(self):
        blob = vector_store.serialize_vector([1.0, 0.5, -0.25])
        self.assertEqual(3, len(vector_store.deserialize_vector(blob)))
        self.assertAlmostEqual(1.0, vector_store.cosine_similarity([1.0, 0.0], [1.0, 0.0]), places=5)
        self.assertAlmostEqual(0.0, vector_store.calibrate_bge_percent(0.25), places=5)
        self.assertAlmostEqual(100.0, vector_store.calibrate_bge_percent(0.80), places=5)


class MatchGraphTest(unittest.TestCase):
    def tearDown(self):
        llm_module.set_default_client(None)
        match_config.DEFAULT_CONFIG["llmEnabled"] = False

    def test_bge_auto_apply(self):
        result = run_match(_resume_state(jd="AUTO_TEST 岗位"))
        self.assertEqual("auto_apply", result["decision"])
        self.assertEqual(100.0, result["final_score"])
        self.assertFalse(result["llm_used"])

    def test_bge_pending(self):
        result = run_match(_resume_state(jd="JD_TEST 岗位描述"))
        self.assertEqual("pending", result["decision"])
        self.assertTrue(45 <= result["final_score"] < 75)

    def test_bge_skip(self):
        result = run_match(_resume_state(jd="SKIP_TEST 岗位描述"))
        self.assertEqual("skip", result["decision"])
        self.assertLess(result["final_score"], 45)

    def test_missing_jd_goes_pending(self):
        result = run_match(_resume_state(jd=""))
        self.assertEqual("pending", result["decision"])
        self.assertIn("JD", " ".join(result["reasons"]))

    def test_no_resume_fallback(self):
        state = _resume_state()
        state["resume"] = None
        state["chunks"] = []
        result = run_match(state)
        self.assertEqual("fallback", result["decision"])

    def test_embedding_failure_fallback(self):
        result = run_match(_resume_state(jd="FALLBACK_TEST 岗位"))
        self.assertEqual("fallback", result["decision"])
        self.assertIn("BGE", result["fallback_reason"])

    def test_llm_weighted_route(self):
        cfg = {"llmEnabled": True, "autoApplyScore": 80.0, "skipScore": 45.0, "bgeWeight": 0.4, "llmWeight": 0.6}
        # BGE 100 分 * 0.4 + LLM 80 分 * 0.6 = 88 -> auto_apply
        result = run_match(_resume_state(llm=FakeLlm(80.0), cfg=cfg, jd="AUTO_TEST 岗位"))
        self.assertTrue(result["llm_used"])
        self.assertEqual("auto_apply", result["decision"])
        self.assertAlmostEqual(88.0, result["final_score"], places=1)
        self.assertEqual("Python", result["matched_skills"][0])
        self.assertTrue(result["suggested_greeting"])

    def test_llm_error_falls_back(self):
        cfg = {"llmEnabled": True}
        result = run_match(_resume_state(llm=FakeLlm(raise_error=True), cfg=cfg, jd="AUTO_TEST 岗位"))
        self.assertEqual("fallback", result["decision"])
        self.assertIn("LLM", result["fallback_reason"])
        llm_module.set_default_client(None)

    def test_llm_pruned_when_upper_bound_below_skip(self):
        # BGE 0 分、权重 bge=0.1 / llm=0.9 -> LLM 满分理论上限 90 分；跳过阈值 95 -> 无需调 LLM
        cfg = {"llmEnabled": True, "autoApplyScore": 99.0, "skipScore": 95.0,
               "bgeWeight": 0.1, "llmWeight": 0.9}
        fake = FakeLlm(100.0)
        result = run_match(_resume_state(llm=fake, cfg=cfg, jd="SKIP_TEST 岗位"))
        self.assertEqual(0, fake.calls)
        self.assertFalse(result["llm_used"])
        self.assertEqual("skip", result["decision"])
        self.assertLess(result["final_score"], 95.0)
        self.assertTrue(any("跳过 LLM 精排" in r for r in result["reasons"]), result["reasons"])

    def test_parse_llm_output_code_fence(self):
        parsed = llm_module.parse_llm_output(
            '```json\n{"score": 88, "matchedSkills": ["Python"], "reasons": ["ok"]}\n```'
        )
        self.assertEqual(88.0, parsed["score"])
        self.assertEqual(["Python"], parsed["matchedSkills"])
        with self.assertRaises(Exception):
            llm_module.parse_llm_output("not json")


class ResumeAndPendingApiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmp = tempfile.mkdtemp(prefix="offerpilot-ai-")
        cls._db = Path(cls._tmp) / "offerpilot.db"
        shutil.copy2(config.DB_TEMPLATE_RESOURCE, cls._db)
        cls._upload = Path(cls._tmp) / "resumes"
        db.set_db_path(cls._db)
        deps.reset()
        bootstrap.initialize_services()
        cls.embedder = FakeEmbedder()
        embedding_service.set_embedding_service(cls.embedder)
        cls.resume_svc = ResumeService(db_path=cls._db, upload_dir=cls._upload, embedder=cls.embedder)
        cls.resume_svc.ensure_tables()
        cls.match_svc = JobMatchService(db_path=cls._db, resume_service=cls.resume_svc)
        cls.match_svc.ensure_tables()
        deps._singletons["resume_service"] = cls.resume_svc
        deps._singletons["job_match_service"] = cls.match_svc
        os.environ["OFFERPILOT_SKIP_BOOTSTRAP"] = "1"
        os.environ["OFFERPILOT_INIT_BROWSERS"] = "false"
        os.environ["OFFERPILOT_OPEN_BROWSER"] = "false"
        from app.main import app

        cls.app = app
        cls.client = TestClient(app)
        cls.client.__enter__()

    @classmethod
    def tearDownClass(cls):
        try:
            cls.client.__exit__(None, None, None)
        except Exception:
            pass
        os.environ.pop("OFFERPILOT_SKIP_BOOTSTRAP", None)
        embedding_service.set_embedding_service(None)
        deps.reset()
        db.set_db_path(None)
        shutil.rmtree(cls._tmp, ignore_errors=True)

    def _upload_txt(self, text: str) -> dict:
        res = self.client.post(
            "/api/resume/upload", files={"file": ("我的简历.txt", text.encode("utf-8"), "text/plain")}
        )
        self.assertEqual(200, res.status_code, res.text)
        body = res.json()
        self.assertTrue(body["success"])
        rid = body["resume"]["id"]
        deadline = time.time() + 5
        item = None
        while time.time() < deadline:
            r = self.client.get(f"/api/resume/{rid}").json()["resume"]
            if r["status"] in ("ready", "failed"):
                item = r
                break
            time.sleep(0.1)
        self.assertIsNotNone(item)
        return item

    def test_01_upload_activate_and_edit(self):
        item = self._upload_txt(
            "个人优势\n熟悉 Python、FastAPI 与大模型 RAG 应用。\n\n"
            "项目经历\n负责知识库检索增强项目，使用 BGE 向量检索与 LangGraph 编排。"
        )
        self.assertEqual("ready", item["status"], item.get("errorMessage"))
        self.assertTrue(item["isActive"])
        self.assertGreaterEqual(item["chunkCount"], 1)
        self.assertGreaterEqual(item["embeddedChunkCount"], 1)
        rid = item["id"]
        # 修改文本并等待重新向量化
        res = self.client.put(f"/api/resume/{rid}/text", json={"text": "技能\nPython FastAPI RAG 大模型开发经验"})
        self.assertEqual(200, res.status_code, res.text)
        deadline = time.time() + 5
        while time.time() < deadline:
            r = self.client.get(f"/api/resume/{rid}").json()["resume"]
            if r["status"] == "ready" and "Python" in r.get("rawText", ""):
                break
            time.sleep(0.1)
        self.assertEqual("ready", self.client.get(f"/api/resume/{rid}").json()["resume"]["status"])
        self.assertIn("Python", self.client.get(f"/api/resume/{rid}").json()["resume"]["rawText"])

    def test_01b_bundle_cache(self):
        # 激活简历 bundle 缓存：连续两次取到同一对象，主动失效后重新加载
        b1 = self.resume_svc.get_active_bundle()
        b2 = self.resume_svc.get_active_bundle()
        self.assertIsNotNone(b1)
        self.assertIs(b1, b2)
        self.resume_svc.invalidate_bundle_cache()
        b3 = self.resume_svc.get_active_bundle()
        self.assertIsNotNone(b3)
        self.assertIsNot(b1, b3)

    def test_02_ai_config_and_status(self):
        res = self.client.get("/api/ai/config")
        self.assertEqual(200, res.status_code)
        cfg = res.json()
        self.assertIn("autoApplyScore", cfg)
        res = self.client.put("/api/ai/config", json={"autoApplyScore": 76, "skipScore": 44, "llmEnabled": False})
        self.assertEqual(200, res.status_code, res.text)
        cfg = res.json()["config"]
        self.assertEqual(76, cfg["autoApplyScore"])
        self.assertEqual(44, cfg["skipScore"])
        status = self.client.get("/api/ai/status").json()
        self.assertTrue(status["embeddingAvailable"])
        self.assertIsNotNone(status["activeResume"])

    def test_02b_ai_options_lists_models_and_ocr(self):
        res = self.client.get("/api/ai/options")
        self.assertEqual(200, res.status_code, res.text)
        data = res.json()
        self.assertIn("embeddingModels", data)
        self.assertIn("ocrEngines", data)
        model_ids = [o["id"] for o in data["embeddingModels"]]
        self.assertIn("BAAI/bge-small-zh-v1.5", model_ids)
        self.assertTrue(any("label" in o for o in data["embeddingModels"]))
        ocr_ids = [o["id"] for o in data["ocrEngines"]]
        self.assertIn("auto", ocr_ids)
        self.assertIn("paddleocr", ocr_ids)
        self.assertIn("rapidocr", ocr_ids)
        auto = next(o for o in data["ocrEngines"] if o["id"] == "auto")
        self.assertTrue(auto["available"])
        # 选择其它 OCR 引擎与模型名可以正常保存
        res = self.client.put(
            "/api/ai/config", json={"embeddingModel": "BAAI/bge-small-zh-v1.5", "ocrEngine": "rapidocr"}
        )
        self.assertEqual(200, res.status_code, res.text)
        cfg = res.json()["config"]
        self.assertEqual("rapidocr", cfg["ocrEngine"])
        self.assertEqual("BAAI/bge-small-zh-v1.5", cfg["embeddingModel"])

    def test_02c_decision_mode_switch(self):
        res = self.client.put("/api/ai/config", json={"decisionMode": "local"})
        self.assertEqual(200, res.status_code, res.text)
        cfg = res.json()["config"]
        self.assertEqual("local", cfg["decisionMode"])
        self.assertFalse(cfg["enabled"])
        self.assertFalse(self.match_svc.is_ready())

        # decisionMode 为权威字段：同请求里的旧 enabled 不应把模式改回去
        res = self.client.put("/api/ai/config", json={"decisionMode": "ai", "enabled": False})
        self.assertEqual(200, res.status_code, res.text)
        cfg = res.json()["config"]
        self.assertEqual("ai", cfg["decisionMode"])
        self.assertTrue(cfg["enabled"])
        self.assertTrue(self.match_svc.is_ready())
        self.assertEqual("ai", self.client.get("/api/ai/config").json()["decisionMode"])

    def test_03_evaluate_pending_and_approve_reject(self):
        # 激活简历已有向量：JD_TEST 相似度 0.55 -> ~54.5 分 -> 待投递
        self.match_svc.evaluate(
            "boss",
            {
                "jobKey": "boss-pending-1",
                "jobTitle": "大模型应用工程师",
                "companyName": "测试科技",
                "salary": "20-30K",
                "location": "上海",
                "jobUrl": "https://www.zhipin.com/job_detail/test1.html",
                "jdText": "JD_TEST 负责大模型 RAG 应用开发，要求 Python 与 LangGraph 经验",
            },
        )
        # 自动投递与跳过的记录不应出现在待投递列表
        auto = self.match_svc.evaluate(
            "boss",
            {
                "jobKey": "boss-auto-1",
                "jobTitle": "自动投递岗位",
                "companyName": "A公司",
                "jobUrl": "https://example.com/auto",
                "jdText": "AUTO_TEST 岗位",
            },
        )
        self.assertEqual("auto_apply", auto["decision"])
        skip = self.match_svc.evaluate(
            "zhilian",
            {
                "jobKey": "z-skip-1",
                "jobTitle": "不匹配岗位",
                "companyName": "B公司",
                "jobUrl": "https://example.com/skip",
                "jdText": "SKIP_TEST 岗位",
            },
        )
        # 2026-12-22：LLM/BGE 判定低分不自动投递的岗位统一进入待投递区，不再直接丢弃
        self.assertEqual("pending", skip["decision"])

        listing = self.client.get("/api/pending?pageSize=20").json()
        titles = [it["jobTitle"] for it in listing["items"]]
        self.assertIn("大模型应用工程师", titles)
        self.assertNotIn("自动投递岗位", titles)
        self.assertIn("不匹配岗位", titles)
        item = next(it for it in listing["items"] if it["jobTitle"] == "大模型应用工程师")
        self.assertEqual("pending", item["status"])
        self.assertGreater(item["finalScore"], 45)
        self.assertLess(item["finalScore"], 76)
        self.assertTrue(item["reasons"])

        summary = self.client.get("/api/pending/summary").json()
        self.assertGreaterEqual(summary["pendingTotal"], 1)

        detail = self.client.get(f"/api/pending/{item['id']}").json()["item"]
        self.assertEqual("boss", detail["platform"])

        res = self.client.post(f"/api/pending/{item['id']}/approve")
        self.assertEqual(200, res.status_code, res.text)
        body = res.json()
        self.assertTrue(body["success"])
        self.assertEqual("queued", body["item"]["status"])
        queue = db.query_one("SELECT * FROM manual_delivery_queue WHERE evaluation_id=?", (item["id"],))
        self.assertIsNotNone(queue)
        self.assertEqual("queued", queue["status"])
        # 重复确认应被拒绝
        res = self.client.post(f"/api/pending/{item['id']}/approve")
        self.assertEqual(400, res.status_code)

        # 再插入一条用于拒绝
        self.match_svc.evaluate(
            "liepin",
            {
                "jobKey": "liepin-pending-1",
                "jobTitle": "RAG 工程师",
                "companyName": "测试猎聘",
                "jobUrl": "https://www.liepin.com/job/1.shtml",
                "jdText": "JD_TEST 向量检索与知识库",
            },
        )
        listing2 = self.client.get("/api/pending?platform=liepin").json()
        target = listing2["items"][0]
        res = self.client.post(f"/api/pending/{target['id']}/reject")
        self.assertEqual(200, res.status_code, res.text)
        self.assertEqual("rejected", res.json()["item"]["status"])

    def test_03_pending_from_local_filter(self):
        # 本地判定过滤掉的岗位也写入待投递区（decision/status=pending），并带过滤原因
        eid = self.match_svc.record_pending(
            "boss",
            {
                "jobKey": "local-skip-1",
                "jobTitle": "Java开发工程师",
                "companyName": "测试本地过滤公司",
                "salary": "15-20K",
                "location": "上海",
                "jobUrl": "https://www.zhipin.com/job_detail/local-skip-1.html",
                "jdText": "负责 Java 后端开发",
            },
            "工作年限【3-5年】不在所选范围",
        )
        self.assertIsNotNone(eid)
        listing = self.client.get("/api/pending?platform=boss&pageSize=50").json()
        item = next((it for it in listing["items"] if it["jobKey"] == "local-skip-1"), None)
        self.assertIsNotNone(item)
        self.assertEqual("pending", item["decision"])
        self.assertEqual("pending", item["status"])
        self.assertTrue(any("工作年限" in r for r in item["reasons"]))
        self.assertEqual("负责 Java 后端开发", item["jdText"])

    def test_03a_ai_respects_unified_blacklist(self):
        company_value = "黑名单测试科技"
        hr_value = "黑名单HR"
        for type_, value in (("company", company_value), ("recruiter", hr_value)):
            added = self.client.post("/api/blacklist/all", json={"type": type_, "value": value}).json()
            self.assertTrue(added["success"], added)
        try:
            # 公司黑名单命中：即使 JD 是高分 AUTO_TEST，也必须在 AI 判定前直接跳过
            res = self.match_svc.evaluate("boss", {
                "jobKey": "blacklist-company-1",
                "jobTitle": "大模型工程师",
                "companyName": company_value + "有限公司",
                "jobUrl": "https://example.com/black",
                "jdText": "AUTO_TEST 岗位",
            })
            self.assertEqual("skip", res["decision"])
            self.assertEqual(0.0, res["finalScore"])
            self.assertTrue(any("本地判定黑名单" in r for r in res["reasons"]), res["reasons"])
            self.assertFalse(res["llmUsed"])

            # HR 黑名单命中：猎聘传入的招聘者信息同样生效
            res_hr = self.match_svc.evaluate("liepin", {
                "jobKey": "blacklist-hr-1",
                "jobTitle": "大模型工程师",
                "companyName": "正常科技有限公司",
                "recruiter": hr_value + "小王",
                "jobUrl": "https://example.com/black-hr",
                "jdText": "AUTO_TEST 岗位",
            })
            self.assertEqual("skip", res_hr["decision"])
            self.assertTrue(any("HR黑名单命中" in r for r in res_hr["reasons"]), res_hr["reasons"])
        finally:
            rows = self.client.get("/api/blacklist/all").json()["data"]
            for row in rows:
                if row["value"] in (company_value, hr_value):
                    self.client.delete(f"/api/blacklist/all/{row['id']}")

    def test_03b_skipped_keys_from_evaluation(self):
        # 低分岗位现在进入待投递区（decision=pending），不再作为 skip 复用
        self.assertNotIn("z-skip-1", self.match_svc.list_skipped_keys("zhilian"))
        self.assertNotIn("不匹配岗位\u0001B公司", self.match_svc.list_skipped_title_company_keys("zhilian"))
        # 黑名单命中的 skip 也不进入复用集合（黑名单移除后还能重新评估）
        self.assertNotIn("blacklist-company-1", self.match_svc.list_skipped_keys("boss"))

    def test_04_chunk_and_batch_endpoints(self):
        self.match_svc.evaluate(
            "zhilian",
            {
                "jobKey": "zhilian-pending-2",
                "jobTitle": "知识库工程师",
                "companyName": "测试智联",
                "jobUrl": "https://www.zhaopin.com/job/2",
                "jdText": "JD_TEST RAG 知识库开发",
            },
        )
        listing = self.client.get("/api/pending?platform=zhilian").json()
        self.assertTrue(listing["items"])
        ids = [listing["items"][0]["id"]]
        res = self.client.post("/api/pending/batch", json={"action": "reject", "ids": ids})
        self.assertEqual(200, res.status_code, res.text)
        body = res.json()
        self.assertEqual(1, body["success"])

    def test_05_manual_delivery_marks_failed_when_not_logged_in(self):
        from app.services.manual_delivery_service import ManualDeliveryService

        class FakePw:
            def is_platform_busy(self, platform):
                return False

            def is_initialized(self, platform=None):
                return True

            def is_logged_in(self, platform):
                return False

            def call_on_playwright(self, *args, **kwargs):
                raise AssertionError("未登录时不应操作页面")

        svc = ManualDeliveryService(db_path=self._db, playwright_manager=FakePw())
        handled = svc.process_once()
        self.assertTrue(handled)
        item = self.client.get("/api/pending/1").json()["item"]
        self.assertEqual("failed", item["status"])
        self.assertIn("登录", item["errorMessage"])
        queue = db.query_one("SELECT * FROM manual_delivery_queue WHERE evaluation_id=1 ORDER BY id DESC LIMIT 1")
        self.assertEqual("failed", queue["status"])

    def test_06_worker_ai_ready_helpers(self):
        from app.workers.boss.boss import Boss
        from app.workers.liepin.liepin import Liepin
        from app.workers.zhilian.zhilian import ZhiLian

        class FakeMatch:
            def is_ready(self):
                return True

        for cls in (Boss, Liepin, ZhiLian):
            obj = object.__new__(cls)
            obj.match_service = FakeMatch()
            obj._ai_ready_cache = None
            self.assertTrue(obj._ai_match_ready())
            obj.match_service = None
            obj._ai_ready_cache = None
            self.assertFalse(obj._ai_match_ready())


if __name__ == "__main__":
    unittest.main()
