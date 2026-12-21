"""待投递区服务：查询、确认入队、拒绝、重算与统计。"""
from __future__ import annotations

import json
import logging
from typing import Any, Dict, List, Optional

from app import db

log = logging.getLogger(__name__)

ACTIVE_STATUSES = ("pending", "queued", "delivering", "failed")
ALL_STATUSES = ("pending", "queued", "delivering", "delivered", "rejected", "failed")


def _loads(value: Any) -> List[Any]:
    if value is None:
        return []
    if isinstance(value, (list, tuple)):
        return list(value)
    text = str(value).strip()
    if not text:
        return []
    try:
        data = json.loads(text)
        return data if isinstance(data, list) else [data]
    except Exception:
        return [text]


class PendingJobService:
    def __init__(self, db_path=None, match_service=None):
        self._db_path = db_path
        self._match_service = match_service

    def _path(self):
        return self._db_path

    def _match(self):
        if self._match_service is not None:
            return self._match_service
        from app import deps
        return deps.get_job_match_service()

    def _to_dict(self, row: Dict[str, Any]) -> Dict[str, Any]:
        return {
            "id": row.get("id"),
            "platform": row.get("platform"),
            "jobKey": row.get("job_key"),
            "jobTitle": row.get("job_title") or "",
            "companyName": row.get("company_name") or "",
            "salary": row.get("salary") or "",
            "location": row.get("location") or "",
            "experience": row.get("experience") or "",
            "degree": row.get("degree") or "",
            "jobUrl": row.get("job_url") or "",
            "jdText": row.get("jd_text") or "",
            "resumeId": row.get("resume_id"),
            "bgeScore": row.get("bge_score"),
            "llmScore": row.get("llm_score"),
            "finalScore": row.get("final_score"),
            "decision": row.get("decision"),
            "status": row.get("status"),
            "reasons": _loads(row.get("reasons")),
            "matchedSkills": _loads(row.get("matched_skills")),
            "missingSkills": _loads(row.get("missing_skills")),
            "matchedChunks": _loads(row.get("matched_chunks")),
            "suggestedGreeting": row.get("suggested_greeting") or "",
            "llmUsed": bool(row.get("llm_used")),
            "fallbackReason": row.get("fallback_reason") or "",
            "errorMessage": row.get("error_message") or "",
            "createdAt": row.get("created_at"),
            "updatedAt": row.get("updated_at"),
        }

    def list_pending(self, platform: Optional[str] = None, status: Optional[str] = None,
                     keyword: Optional[str] = None, page: int = 1, page_size: int = 20) -> Dict[str, Any]:
        page = max(1, int(page or 1))
        page_size = max(1, min(100, int(page_size or 20)))
        where = ["decision='pending'"]
        params: List[Any] = []
        if platform and platform != "all":
            where.append("platform=?")
            params.append(platform)
        if status and status != "all":
            where.append("status=?")
            params.append(status)
        else:
            placeholders = ",".join("?" for _ in ACTIVE_STATUSES)
            where.append(f"status IN ({placeholders})")
            params.extend(ACTIVE_STATUSES)
        if keyword and keyword.strip():
            where.append("(job_title LIKE ? OR company_name LIKE ?)")
            like = f"%{keyword.strip()}%"
            params.extend([like, like])
        clause = " AND ".join(where)
        total = int(db.query_scalar(
            f"SELECT COUNT(*) FROM job_evaluation WHERE {clause}", params, default=0, path=self._path()) or 0)
        rows = db.query_all(
            f"SELECT * FROM job_evaluation WHERE {clause} ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?",
            params + [page_size, (page - 1) * page_size], path=self._path())
        return {
            "items": [self._to_dict(r) for r in rows],
            "total": total,
            "page": page,
            "pageSize": page_size,
        }

    def get_detail(self, evaluation_id: int) -> Optional[Dict[str, Any]]:
        row = db.query_one("SELECT * FROM job_evaluation WHERE id=?", (evaluation_id,), path=self._path())
        return self._to_dict(row) if row else None

    def summary(self) -> Dict[str, Any]:
        rows = db.query_all(
            "SELECT platform, status, COUNT(*) AS cnt FROM job_evaluation WHERE decision='pending' "
            "GROUP BY platform, status", path=self._path())
        by_platform: Dict[str, Dict[str, int]] = {}
        by_status: Dict[str, int] = {}
        for r in rows:
            p = r.get("platform") or ""
            s = r.get("status") or ""
            cnt = int(r.get("cnt") or 0)
            by_platform.setdefault(p, {})
            by_platform[p][s] = cnt
            by_status[s] = by_status.get(s, 0) + cnt
        pending_total = sum(by_status.get(s, 0) for s in ("pending", "queued", "delivering", "failed"))
        return {
            "pendingTotal": pending_total,
            "byStatus": by_status,
            "byPlatform": by_platform,
        }

    def _enqueue(self, row: Dict[str, Any]) -> int:
        now = db.now_iso()
        existing = db.query_one(
            "SELECT id FROM manual_delivery_queue WHERE evaluation_id=? AND status IN ('queued','running') "
            "ORDER BY id DESC LIMIT 1", (row["id"],), path=self._path())
        if existing:
            return int(existing["id"])
        return db.execute_insert(
            "INSERT INTO manual_delivery_queue(evaluation_id, platform, job_key, job_url, account_key, "
            "status, error_message, created_at) VALUES(?,?,?,?,?,?,?,?)",
            (row["id"], row.get("platform"), row.get("job_key"), row.get("job_url"),
             row.get("account_key") or "", "queued", "", now), path=self._path())

    def approve(self, evaluation_id: int) -> Dict[str, Any]:
        row = db.query_one("SELECT * FROM job_evaluation WHERE id=?", (evaluation_id,), path=self._path())
        if not row:
            raise ValueError("待投递记录不存在")
        if row.get("status") == "delivered":
            raise ValueError("该岗位已投递完成，无需重复确认")
        if row.get("status") in ("queued", "delivering"):
            raise ValueError("该岗位已在投递队列中")
        if not (row.get("job_url") or "").strip():
            raise ValueError("该岗位缺少链接，无法自动投递，请打开原链接手动投递")
        now = db.now_iso()
        db.execute("UPDATE job_evaluation SET status='queued', error_message='', updated_at=? WHERE id=?",
                   (now, evaluation_id), path=self._path())
        self._enqueue(row)
        log.info("[待投递] 用户确认投递：id=%s 平台=%s 岗位=%s", evaluation_id, row.get("platform"), row.get("job_title"))
        return self.get_detail(evaluation_id) or {}

    def reject(self, evaluation_id: int) -> Dict[str, Any]:
        row = db.query_one("SELECT * FROM job_evaluation WHERE id=?", (evaluation_id,), path=self._path())
        if not row:
            raise ValueError("待投递记录不存在")
        now = db.now_iso()
        db.execute("UPDATE job_evaluation SET status='rejected', updated_at=? WHERE id=?",
                   (now, evaluation_id), path=self._path())
        db.execute("UPDATE manual_delivery_queue SET status='cancelled', finished_at=? "
                   "WHERE evaluation_id=? AND status='queued'", (now, evaluation_id), path=self._path())
        return self.get_detail(evaluation_id) or {}

    def retry(self, evaluation_id: int) -> Dict[str, Any]:
        row = db.query_one("SELECT * FROM job_evaluation WHERE id=?", (evaluation_id,), path=self._path())
        if not row:
            raise ValueError("待投递记录不存在")
        if row.get("status") not in ("failed", "rejected", "pending"):
            raise ValueError("当前状态不支持重试")
        return self.approve(evaluation_id)

    def batch(self, action: str, ids: List[int]) -> Dict[str, Any]:
        results: List[Dict[str, Any]] = []
        errors: List[Dict[str, Any]] = []
        for raw_id in ids or []:
            try:
                eid = int(raw_id)
            except (TypeError, ValueError):
                errors.append({"id": raw_id, "error": "无效的 ID"})
                continue
            try:
                if action == "approve":
                    item = self.approve(eid)
                elif action == "reject":
                    item = self.reject(eid)
                else:
                    raise ValueError(f"不支持的操作：{action}")
                results.append({"id": eid, "status": item.get("status")})
            except Exception as exc:
                errors.append({"id": eid, "error": str(exc)})
        return {"success": len(results), "failed": len(errors), "results": results, "errors": errors}

    def recompute(self, evaluation_id: int) -> Dict[str, Any]:
        row = db.query_one("SELECT * FROM job_evaluation WHERE id=?", (evaluation_id,), path=self._path())
        if not row:
            raise ValueError("待投递记录不存在")
        result = self._match().recompute(evaluation_id)
        if not result:
            raise ValueError("重算失败")
        return self.get_detail(evaluation_id) or {}
