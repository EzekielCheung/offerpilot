"""本地判定配置接口（对应原 LocalFilterController）。"""
from __future__ import annotations

import logging
from typing import Any, Dict

from fastapi import APIRouter, Body
from fastapi.responses import JSONResponse

from app import deps

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/local-filter", tags=["local-filter"])


@router.get("")
def get_local_filter():
    try:
        svc = deps.get_local_filter_service()
        return {
            "success": True,
            "data": svc.get(),
            "options": svc.options(),
            "optionPlatforms": svc.option_platforms(),
        }
    except Exception as exc:
        log.error("读取本地判定配置失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"读取本地判定配置失败: {exc}"})


@router.post("")
def save_local_filter(entity: Dict[str, Any] = Body(default_factory=dict)):
    try:
        saved = deps.get_local_filter_service().save(entity)
        return {"success": True, "data": saved, "message": "本地判定配置已保存"}
    except Exception as exc:
        log.error("保存本地判定配置失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"保存失败: {exc}"})
