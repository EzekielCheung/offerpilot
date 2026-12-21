"""多账号管理 API（对应原 AccountController）。"""
from __future__ import annotations

import logging
import time
from typing import Any, Dict, List, Optional

from fastapi import APIRouter, Body, Query
from fastapi.responses import JSONResponse

from app import deps
from app.routers.common import is_platform_running

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/accounts", tags=["accounts"])


def _bad(message: Optional[str] = None):
    return {"success": False, "message": message or "操作失败"}


def _localize_remark(remark: Optional[str]) -> str:
    if remark is None:
        return ""
    mapping = {
        "manual save": "手动保存", "account save": "手动保存",
        "manual logout": "手动退出", "login success": "登录成功",
        "seed": "初始化", "migrated from cookie": "从旧登录态迁移",
    }
    return mapping.get(remark.strip(), remark)


def _to_dto(a: Dict[str, Any]) -> Dict[str, Any]:
    ban_until = int(a.get("banUntil") or 0)
    return {
        "id": a.get("id"),
        "platform": a.get("platform"),
        "name": a.get("name"),
        "remark": _localize_remark(a.get("remark")),
        "active": bool(a.get("active")),
        "status": a.get("status"),
        "hasCookie": bool(a.get("cookieValue") and str(a.get("cookieValue")).strip()),
        "banUntil": ban_until,
        "banRemainingMs": max(0, ban_until - int(time.time() * 1000)),
        "banReason": a.get("banReason"),
        "lastUsedAt": a.get("lastUsedAt"),
        "createdAt": a.get("createdAt"),
        "updatedAt": a.get("updatedAt"),
    }


def _current_active_id(platform: str) -> Optional[int]:
    current = deps.get_account_service().get_active(platform)
    return current.get("id") if current else None


@router.get("")
def list_accounts(platform: Optional[str] = Query(default=None)):
    try:
        svc = deps.get_account_service()
        accounts = svc.list_all() if platform is None or not platform.strip() else svc.list(platform)
        return {"success": True, "data": [_to_dto(a) for a in accounts]}
    except Exception as exc:
        return _bad(str(exc))


@router.get("/active")
def active_account(platform: str = Query(...)):
    try:
        a = deps.get_account_service().get_active(platform)
        return {"success": True, "data": _to_dto(a) if a else {}}
    except Exception as exc:
        return _bad(str(exc))


@router.post("")
def create_account(body: Dict[str, Any] = Body(default_factory=dict)):
    try:
        created = deps.get_account_service().create(
            body.get("platform"), body.get("name"), body.get("cookieValue"), body.get("remark"))
        return {"success": True, "data": _to_dto(created)}
    except Exception as exc:
        return _bad(str(exc))


@router.put("/{account_id}")
def update_account(account_id: int, body: Dict[str, Any] = Body(default_factory=dict)):
    try:
        ok = deps.get_account_service().update(account_id, body.get("name"), body.get("remark"))
        return {"success": ok, "message": "账号信息已更新" if ok else "账号不存在"}
    except Exception as exc:
        return _bad(str(exc))


@router.delete("/{account_id}")
def delete_account(account_id: int):
    try:
        svc = deps.get_account_service()
        a = svc.get(account_id)
        if a is not None and is_platform_running(a.get("platform")):
            return {"success": False, "message": "请先停止该平台的投递任务，再删除账号"}
        ok = svc.delete(account_id)
        return {"success": ok, "message": "账号已删除" if ok else "激活中的账号或最后一个账号不能删除"}
    except Exception as exc:
        return _bad(str(exc))


@router.post("/{account_id}/activate")
def activate_account(account_id: int):
    try:
        svc = deps.get_account_service()
        pm = deps.get_playwright_manager()
        a = svc.get(account_id)
        if a is None:
            return {"success": False, "message": "账号不存在"}
        if a.get("active"):
            return {"success": True, "message": "该账号已是当前账号"}
        if is_platform_running(a.get("platform")):
            return {"success": False, "message": "请先停止该平台的投递任务，再切换账号"}
        previous_id = _current_active_id(a.get("platform"))
        svc.activate(account_id)
        try:
            pm.switch_account(a.get("platform"), account_id)
        except Exception:
            if previous_id is not None:
                svc.activate(previous_id)
            raise
        deps.get_live_activity_store().clear(a.get("platform"))
        return {"success": True, "message": f"已切换到账号「{a.get('name')}」"}
    except Exception as exc:
        log.error("切换账号失败", exc_info=True)
        return _bad(str(exc))


@router.post("/{account_id}/login")
def login_account(account_id: int):
    try:
        svc = deps.get_account_service()
        pm = deps.get_playwright_manager()
        a = svc.get(account_id)
        if a is None:
            return {"success": False, "message": "账号不存在"}
        platform = a.get("platform")
        if is_platform_running(platform):
            return {"success": False, "message": "请先停止该平台的投递任务，再登录其他账号"}
        if not a.get("active"):
            previous_id = _current_active_id(platform)
            svc.activate(account_id)
            try:
                pm.switch_account(platform, account_id)
            except Exception:
                if previous_id is not None:
                    svc.activate(previous_id)
                raise
            deps.get_live_activity_store().clear(platform)
        if platform == "boss":
            pm.trigger_boss_login()
        elif platform == "liepin":
            pm.trigger_liepin_login()
        elif platform == "zhilian":
            pm.trigger_zhilian_login()
        else:
            raise ValueError(f"不支持的平台: {platform}")
        return {"success": True, "message": f"已打开「{a.get('name')}」的登录页，请在浏览器中扫码"}
    except Exception as exc:
        log.error("触发账号登录失败", exc_info=True)
        return _bad(str(exc))


@router.post("/{account_id}/save-cookie")
def save_cookie(account_id: int):
    try:
        svc = deps.get_account_service()
        a = svc.get(account_id)
        if a is None:
            return {"success": False, "message": "账号不存在"}
        if not a.get("active"):
            return {"success": False, "message": "只能保存当前账号的 Cookie"}
        deps.get_playwright_manager().save_cookies_to_db(a.get("platform"), "手动保存")
        return {"success": True, "message": f"登录态已保存到「{a.get('name')}」"}
    except Exception as exc:
        return _bad(str(exc))


@router.post("/{account_id}/logout")
def logout_account(account_id: int):
    try:
        svc = deps.get_account_service()
        pm = deps.get_playwright_manager()
        a = svc.get(account_id)
        if a is None or not a.get("active"):
            return {"success": False, "message": "只能退出当前账号"}
        platform = a.get("platform")
        if is_platform_running(platform):
            return {"success": False, "message": "请先停止投递任务"}
        if platform == "boss":
            pm.clear_boss_cookies()
        elif platform == "liepin":
            pm.clear_liepin_cookies()
        elif platform == "zhilian":
            pm.clear_zhilian_cookies()
        else:
            raise ValueError(f"不支持的平台: {platform}")
        svc.clear_cookie(platform, "手动退出")
        svc.mark_status(account_id, "logged_out")
        return {"success": True, "message": f"已退出「{a.get('name')}」"}
    except Exception as exc:
        return _bad(str(exc))
