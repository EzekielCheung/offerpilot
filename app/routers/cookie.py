"""Cookie 控制器（对应原 CookieController）。"""
from __future__ import annotations

import logging
from typing import Any, Dict

from fastapi import APIRouter, Query
from fastapi.responses import JSONResponse

from app import deps

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/cookie", tags=["cookie"])

ALLOWED_PLATFORMS = {"boss", "liepin", "zhilian"}


@router.get("")
def get_cookie(platform: str = Query(...)):
    response: Dict[str, Any] = {}
    try:
        if platform not in ALLOWED_PLATFORMS:
            return JSONResponse(status_code=400, content={"success": False, "message": f"不支持的平台: {platform}"})
        cookie = deps.get_cookie_service().get_cookie_by_platform(platform)
        if cookie is not None:
            data = {
                "id": cookie.get("id"),
                "platform": cookie.get("platform"),
                "cookie_value": cookie.get("cookieValue"),
                "remark": cookie.get("remark"),
                "created_at": cookie.get("createdAt"),
                "updated_at": cookie.get("updatedAt"),
            }
        else:
            data = {"platform": platform, "cookie_value": None, "message": "未找到Cookie记录"}
        response.update(success=True, data=data)
        return response
    except Exception as exc:
        log.error("读取Cookie记录失败", exc_info=True)
        response.update(success=False, message=f"读取Cookie记录失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.post("/save")
def save_cookie(platform: str = Query(...), remark: str = Query(default="手动保存")):
    try:
        if platform not in ALLOWED_PLATFORMS:
            return JSONResponse(status_code=400, content={"success": False, "message": f"不支持的平台: {platform}"})
        deps.get_playwright_manager().save_cookies_to_db(platform, remark)
        return {"success": True, "message": f"已主动保存 {platform} Cookie 到数据库"}
    except ValueError as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})
    except Exception as exc:
        log.error("保存Cookie失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"保存Cookie失败: {exc}"})
