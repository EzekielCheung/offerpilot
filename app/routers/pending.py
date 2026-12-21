"""待投递区接口。"""
from __future__ import annotations

import logging
from typing import Any, Dict, Optional

from fastapi import APIRouter, Body, Query
from fastapi.responses import JSONResponse

from app import deps

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/pending", tags=["pending"])


@router.get("")
def list_pending(
    platform: Optional[str] = Query(default=None),
    status: Optional[str] = Query(default=None),
    keyword: Optional[str] = Query(default=None),
    page: int = Query(default=1),
    pageSize: int = Query(default=20),
):
    return deps.get_pending_job_service().list_pending(
        platform=platform, status=status, keyword=keyword, page=page, page_size=pageSize)


@router.get("/summary")
def pending_summary():
    return deps.get_pending_job_service().summary()


@router.post("/batch")
def pending_batch(body: Dict[str, Any] = Body(default_factory=dict)):
    action = str((body or {}).get("action") or "").strip()
    ids = (body or {}).get("ids") or []
    result = deps.get_pending_job_service().batch(action, ids)
    return {"success": result.get("failed", 0) == 0, "message": f"成功 {result.get('success', 0)} 条，失败 {result.get('failed', 0)} 条", **result}


@router.get("/{evaluation_id}")
def pending_detail(evaluation_id: int):
    item = deps.get_pending_job_service().get_detail(evaluation_id)
    if item is None:
        return JSONResponse(status_code=404, content={"success": False, "message": "待投递记录不存在"})
    return {"item": item}


@router.post("/{evaluation_id}/approve")
def approve_pending(evaluation_id: int):
    try:
        item = deps.get_pending_job_service().approve(evaluation_id)
        return {"success": True, "message": "已确认投递，正在排队执行", "item": item}
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})


@router.post("/{evaluation_id}/reject")
def reject_pending(evaluation_id: int):
    try:
        item = deps.get_pending_job_service().reject(evaluation_id)
        return {"success": True, "message": "已忽略该岗位", "item": item}
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})


@router.post("/{evaluation_id}/retry")
def retry_pending(evaluation_id: int):
    try:
        item = deps.get_pending_job_service().retry(evaluation_id)
        return {"success": True, "message": "已重新加入投递队列", "item": item}
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})


@router.post("/{evaluation_id}/recompute")
def recompute_pending(evaluation_id: int):
    try:
        item = deps.get_pending_job_service().recompute(evaluation_id)
        return {"success": True, "message": "已重新计算匹配分", "item": item}
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})
