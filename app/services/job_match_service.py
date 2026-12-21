"""岗位匹配评估服务：调用 LangGraph 匹配图并落库 job_evaluation。"""
from __future__ import annotations

import json
import logging
from typing import Any, Dict, List, Optional

from app import db
from app.ai import embedding_service, job_match_graph, llm_client as llm_module, match_config

log = logging.getLogger(__name__)


def _pick(obj: Any, *names: str, default: Any = None) -> Any:
    if obj is None:
        return default
    if isinstance(obj, dict):
        for name in names:
            if name in obj and obj[name] is not None:
                return obj[name]
        return default
    for name in names:
        if hasattr(obj, name):
            val = getattr(obj, name)
            if val is not None:
                return val
    return default


def _json_list(value: Any) -> List[str]:
    if value is None:
        return []
    if isinstance(value, list):
        return [str(x) for x in value if str(x).strip()]
    text = str(value).strip()
    if not text:
        return []
    try:
        data = json.loads(text)
        if isinstance(data, list):
            return [str(x) for x in data if str(x).strip()]
    except Exception:
        pass
    return [text]


class JobMatchService:
    def __init__(self, db_path=None, resume_service=None):
        self._db_path = db_path
        self._resume_service = resume_service

    def _path(self):
        return self._db_path

    def _resumes(self):
        if self._resume_service is not None:
            return self._resume_service
        from app import deps
        return deps.get_resume_service()

    def ensure_tables(self) -> None:
        try:
            db.execute(
                "CREATE TABLE IF NOT EXISTS job_evaluation ("
                " id INTEGER PRIMARY KEY AUTOINCREMENT,"
                " platform TEXT,"
                " job_key TEXT,"
                " job_title TEXT,"
                " company_name TEXT,"
                " salary TEXT,"
                " location TEXT,"
                " experience TEXT,"
                " degree TEXT,"
                " job_url TEXT,"
                " jd_text TEXT,"
                " resume_id INTEGER,"
                " account_key TEXT,"
                " bge_score REAL,"
                " llm_score REAL,"
                " final_score REAL,"
                " decision TEXT,"
                " status TEXT,"
                " reasons TEXT,"
                " matched_skills TEXT,"
                " missing_skills TEXT,"
                " matched_chunks TEXT,"
                " suggested_greeting TEXT,"
                " llm_used INTEGER DEFAULT 0,"
                " fallback_reason TEXT,"
                " error_message TEXT,"
                " created_at TEXT,"
                " updated_at TEXT"
                ")", path=self._path())
            db.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_job_evaluation_platform_key "
                "ON job_evaluation(platform, job_key)", path=self._path())
            db.execute(
                "CREATE INDEX IF NOT EXISTS idx_job_evaluation_decision_status "
                "ON job_evaluation(decision, status)", path=self._path())
            db.execute(
                "CREATE TABLE IF NOT EXISTS manual_delivery_queue ("
                " id INTEGER PRIMARY KEY AUTOINCREMENT,"
                " evaluation_id INTEGER,"
                " platform TEXT,"
                " job_key TEXT,"
                " job_url TEXT,"
                " account_key TEXT,"
                " status TEXT DEFAULT 'queued',"
                " error_message TEXT,"
                " created_at TEXT,"
                " started_at TEXT,"
                " finished_at TEXT"
                ")", path=self._path())
            db.execute(
                "CREATE INDEX IF NOT EXISTS idx_manual_queue_status ON manual_delivery_queue(status, id)",
                path=self._path())
            log.info("[AI匹配] 数据表已就绪（job_evaluation / manual_delivery_queue）")
        except Exception as exc:
            log.warning("[AI匹配] 建表失败：%s", exc)

    # ==================== 就绪判断 ====================

    def is_ready(self) -> bool:
        """当前是否具备语义匹配能力（AI 开启、有激活简历、BGE 可用且简历已有向量）。"""
        cfg = match_config.load_raw_config()
        if not cfg.get("enabled", True):
            return False
        try:
            bundle = self._resumes().get_active_bundle()
        except Exception:
            bundle = None
        if not bundle or not bundle.get("chunks"):
            return False
        if not any(c.get("embedding_vec") for c in bundle["chunks"]):
            return False
        try:
            return embedding_service.get_embedding_service().is_available()
        except Exception:
            return False

    # ==================== 评估入口 ====================

    def _normalize_job(self, platform: str, job: Any) -> Dict[str, Any]:
        p = str(platform or _pick(job, "platform", default="boss")).strip().lower()
        job_key = _pick(job, "jobKey", "job_key", "encryptId", "jobId", "job_id")
        title = str(_pick(job, "jobTitle", "job_title", "jobName", "job_name", default="") or "")
        company = str(_pick(job, "companyName", "company_name", default="") or "")
        if job_key is None or str(job_key).strip() == "":
            job_key = f"{company.strip()}|{title.strip()}"
        return {
            "platform": p,
            "job_key": str(job_key).strip(),
            "job_title": title.strip(),
            "company_name": company.strip(),
            "salary": str(_pick(job, "salary", "salaryText", "salary_text", default="") or ""),
            "location": str(_pick(job, "location", "jobArea", "job_area", default="") or ""),
            "experience": str(_pick(job, "experience", "jobExpReq", "job_exp_req", default="") or ""),
            "degree": str(_pick(job, "degree", "jobEduReq", "job_edu_req", default="") or ""),
            "job_url": str(_pick(job, "jobUrl", "job_url", "jobLink", "job_link", default="") or ""),
            "jd_text": str(_pick(job, "jdText", "jd_text", "jobDescription", "job_description",
                                "jobInfo", "job_info", "postDescription", default="") or ""),
            "recruiter": str(_pick(job, "recruiter", "hrName", "hr_name", default="") or ""),
            "recruiter_title": str(_pick(job, "recruiterTitle", "recruiter_title", "hrPosition", "hr_position",
                                        "hrTitle", "hr_title", default="") or ""),
            "account_key": str(_pick(job, "accountKey", "account_key", default="") or ""),
        }

    def _unified_blacklist_reason(self, job: Dict[str, Any]) -> str:
        """AI 决定投递时同样遵守「本地判定」页维护的统一黑名单（platform=all 视图）。"""
        try:
            from app import deps
            rows = deps.get_blacklist_service().list_all("all")
        except Exception as exc:
            log.debug("[AI匹配] 读取统一黑名单失败（忽略）: %s", exc)
            return ""
        company = str(job.get("company_name") or "").strip().lower()
        title = str(job.get("job_title") or "").strip().lower()
        recruiter = str(job.get("recruiter") or "").strip().lower()
        recruiter_title = str(job.get("recruiter_title") or "").strip().lower()
        for row in rows or []:
            value = str(row.get("value") or "").strip()
            if not value:
                continue
            v = value.lower()
            kind = row.get("type")
            if kind == "company" and company and v in company:
                return f"公司黑名单命中【{value}】"
            if kind == "job" and title and v in title:
                return f"岗位黑名单命中【{value}】"
            if kind == "recruiter" and (
                (recruiter and v in recruiter) or (recruiter_title and v in recruiter_title)
            ):
                return f"HR黑名单命中【{value}】"
        return ""

    def evaluate(self, platform: str, job: Any) -> Dict[str, Any]:
        """同步评估一个岗位，落库并返回决策结果。"""
        normalized = self._normalize_job(platform, job)
        cfg = match_config.load_raw_config()
        bundle = None
        try:
            bundle = self._resumes().get_active_bundle()
        except Exception as exc:
            log.debug("[AI匹配] 读取激活简历失败：%s", exc)
        resume = bundle.get("profile") if bundle else None
        chunks = bundle.get("chunks") if bundle else None
        blacklist_reason = self._unified_blacklist_reason(normalized)
        if blacklist_reason:
            state = {
                "decision": "skip",
                "fallback_reason": "",
                "reasons": [f"本地判定黑名单：{blacklist_reason}"],
                "matched_skills": [],
                "missing_skills": [],
                "matched_chunks": [],
                "suggested_greeting": "",
                "llm_used": False,
                "bge_score": 0.0,
                "bge_percent": 0.0,
                "llm_score": None,
                "final_score": 0.0,
            }
        else:
            embedder = embedding_service.get_embedding_service()
            llm_client = llm_module.get_default_client() if cfg.get("llmEnabled") else None
            state = job_match_graph.run_match({
                "job": normalized,
                "jd_text": normalized["jd_text"],
                "config": cfg,
                "resume": resume,
                "chunks": chunks or [],
                "embedder": embedder,
                "llm_client": llm_client,
            })
        decision = state.get("decision") or "fallback"
        status_map = {
            "auto_apply": "auto_apply",
            "pending": "pending",
            "skip": "skipped",
            "fallback": "fallback",
        }
        status = status_map.get(decision, "fallback")
        evaluation_id = self._upsert_evaluation(
            normalized,
            resume_id=(resume or {}).get("id"),
            state=state,
            decision=decision,
            status=status,
        )
        reasons = state.get("reasons") or []
        if state.get("fallback_reason") and decision == "fallback":
            reasons = list(reasons) + [str(state.get("fallback_reason"))]
        return {
            "evaluationId": evaluation_id,
            "platform": normalized["platform"],
            "jobKey": normalized["job_key"],
            "decision": decision,
            "status": status,
            "finalScore": round(float(state.get("final_score") or 0.0), 2),
            "bgeScore": round(float(state.get("bge_score") or 0.0), 4),
            "bgePercent": round(float(state.get("bge_percent") or 0.0), 2),
            "llmScore": state.get("llm_score"),
            "llmUsed": bool(state.get("llm_used")),
            "reasons": reasons,
            "matchedSkills": state.get("matched_skills") or [],
            "missingSkills": state.get("missing_skills") or [],
            "matchedChunks": state.get("matched_chunks") or [],
            "suggestedGreeting": state.get("suggested_greeting") or "",
            "fallbackReason": state.get("fallback_reason") or "",
            "resumeId": (resume or {}).get("id"),
        }

    def _upsert_evaluation(self, job: Dict[str, Any], resume_id: Optional[int],
                           state: Dict[str, Any], decision: str, status: str) -> int:
        now = db.now_iso()
        existing = db.query_one(
            "SELECT id, status FROM job_evaluation WHERE platform=? AND job_key=?",
            (job["platform"], job["job_key"]), path=self._path())
        preserve_status = False
        if existing and existing.get("status") in ("queued", "delivering", "delivered", "rejected"):
            if decision in ("auto_apply", "pending"):
                preserve_status = True
        values = {
            "job_title": job["job_title"],
            "company_name": job["company_name"],
            "salary": job["salary"],
            "location": job["location"],
            "experience": job["experience"],
            "degree": job["degree"],
            "job_url": job["job_url"],
            "jd_text": job["jd_text"],
            "resume_id": resume_id,
            "account_key": job["account_key"],
            "bge_score": float(state.get("bge_score") or 0.0),
            "llm_score": state.get("llm_score"),
            "final_score": float(state.get("final_score") or 0.0),
            "decision": decision,
            "status": existing["status"] if preserve_status and existing else status,
            "reasons": json.dumps(state.get("reasons") or [], ensure_ascii=False),
            "matched_skills": json.dumps(state.get("matched_skills") or [], ensure_ascii=False),
            "missing_skills": json.dumps(state.get("missing_skills") or [], ensure_ascii=False),
            "matched_chunks": json.dumps(state.get("matched_chunks") or [], ensure_ascii=False),
            "suggested_greeting": state.get("suggested_greeting") or "",
            "llm_used": 1 if state.get("llm_used") else 0,
            "fallback_reason": state.get("fallback_reason") or "",
            "updated_at": now,
        }
        if existing:
            sets = ",".join(f"{k}=?" for k in values)
            db.execute(f"UPDATE job_evaluation SET {sets} WHERE id=?",
                       list(values.values()) + [existing["id"]], path=self._path())
            return int(existing["id"])
        values.update({"platform": job["platform"], "job_key": job["job_key"], "created_at": now})
        cols = list(values.keys())
        return db.execute_insert(
            f"INSERT INTO job_evaluation({','.join(cols)}) VALUES ({','.join('?' for _ in cols)})",
            [values[c] for c in cols], path=self._path())

    def recompute(self, evaluation_id: int) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM job_evaluation WHERE id=?", (evaluation_id,), path=self._path())
        if not row:
            return None
        job = {
            "platform": row.get("platform"),
            "jobKey": row.get("job_key"),
            "jobTitle": row.get("job_title"),
            "companyName": row.get("company_name"),
            "salary": row.get("salary"),
            "location": row.get("location"),
            "experience": row.get("experience"),
            "degree": row.get("degree"),
            "jobUrl": row.get("job_url"),
            "jdText": row.get("jd_text"),
            "accountKey": row.get("account_key"),
        }
        return self.evaluate(row.get("platform") or "boss", job)
