"""黑名单接口（多平台统一入口，对应原 BlacklistController）。"""
from __future__ import annotations

import logging
from typing import Any, Dict, Optional

from fastapi import APIRouter, Body, Query
from fastapi.responses import JSONResponse

from app import deps
from app.services.blacklist_service import TYPE_COMPANY

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/blacklist", tags=["blacklist"])


@router.get("/{platform}")
def list_blacklist(platform: str, type: Optional[str] = Query(default=None)):
    response: Dict[str, Any] = {}
    try:
        svc = deps.get_blacklist_service()
        items = svc.list_all(platform) if (type is None or not type.strip()) else svc.list(platform, type)
        response["success"] = True
        response["data"] = items
        return response
    except Exception as exc:
        log.error("获取黑名单失败: platform=%s, type=%s", platform, type, exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"获取黑名单失败: {exc}"})


@router.post("/{platform}")
def add_blacklist(platform: str, body: Dict[str, Any] = Body(default_factory=dict)):
    response: Dict[str, Any] = {}
    try:
        type_ = body.get("type")
        if type_ is None or not str(type_).strip():
            type_ = TYPE_COMPANY
        value = body.get("value")
        if value is None or not str(value).strip():
            return JSONResponse(status_code=400, content={"success": False, "message": "黑名单内容不能为空"})
        added = deps.get_blacklist_service().add(platform, type_, str(value))
        response["success"] = added
        response["message"] = "已加入黑名单" if added else "该内容已在黑名单中"
        return response
    except Exception as exc:
        log.error("添加黑名单失败: platform=%s", platform, exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"添加失败: {exc}"})


@router.delete("/{platform}/{row_id}")
def delete_blacklist(platform: str, row_id: int):
    try:
        removed = deps.get_blacklist_service().remove_by_id(platform, row_id)
        return {"success": removed, "message": "已移出黑名单" if removed else "未找到该记录"}
    except Exception as exc:
        log.error("删除黑名单失败: platform=%s, id=%s", platform, row_id, exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"删除失败: {exc}"})
