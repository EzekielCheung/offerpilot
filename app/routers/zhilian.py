"""智联招聘控制器（对应原 ZhilianController）。"""
from __future__ import annotations

import logging
import threading
import time
from typing import Any, Dict, List

from fastapi import APIRouter, Body, Query
from fastapi.responses import JSONResponse

from app import deps
from app.workers.dto import JobProgressMessage

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/zhilian", tags=["zhilian"])


# ==================== 配置管理 ====================

def _city_options():
    return [{"name": e.get("name"), "code": e.get("code")}
            for e in deps.get_zhilian_service().get_options_by_type("city")]


@router.get("/config")
def get_all_zhilian_config():
    svc = deps.get_zhilian_service()
    config = svc.get_first_config()
    if config is None:
        config = {"id": None, "keywords": None, "cityCode": None, "salary": None, "experience": None,
                  "degree": None, "companySize": None, "activity": None, "blacklist": None,
                  "createdAt": None, "updatedAt": None}
    return {"config": config, "options": {"city": _city_options()}}


@router.put("/config")
def update_config(config: Dict[str, Any] = Body(default_factory=dict)):
    return deps.get_zhilian_service().update_config(config)


@router.get("/config/options/city")
def get_city_options():
    return _city_options()


# ==================== 登录和认证 ====================

@router.get("/login-status")
def check_login_status():
    try:
        is_logged_in = deps.get_playwright_manager().is_logged_in("zhilian")
        return {"success": True, "isLoggedIn": is_logged_in, "message": "已登录" if is_logged_in else "未登录"}
    except Exception as exc:
        log.error("检查登录状态失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"检查登录状态失败: {exc}"})


@router.post("/login")
def trigger_zhilian_login():
    pm = deps.get_playwright_manager()

    def run():
        try:
            pm.trigger_zhilian_login()
        except Exception as exc:
            log.warning("后台触发智联登录失败: %s", exc)

    try:
        threading.Thread(target=run, name="zhilian-login-trigger", daemon=True).start()
        return {"success": True, "message": "已打开智联登录页，请在浏览器窗口里扫码"}
    except Exception as exc:
        log.error("触发智联登录失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"触发登录失败: {exc}"})


@router.post("/logout")
def logout_zhilian():
    try:
        pm = deps.get_playwright_manager()
        pm.set_login_status("zhilian", False)
        deps.get_cookie_service().clear_cookie_by_platform("zhilian", "手动退出")
        try:
            pm.clear_zhilian_cookies()
        except Exception as exc:
            log.warning("清理智联招聘上下文Cookie时发生异常，但不影响退出流程: %s", exc)
        return {"success": True, "message": "智联招聘已退出登录，数据库Cookie和上下文Cookie均已清理"}
    except Exception as exc:
        log.error("退出登录失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"退出登录失败: {exc}"})


# ==================== Cookie 管理 ====================

@router.get("/cookie")
def get_zhilian_cookie_record():
    response: Dict[str, Any] = {}
    try:
        cookie = deps.get_cookie_service().get_cookie_by_platform("zhilian")
        if cookie is not None:
            data = {
                "platform": cookie.get("platform"),
                "cookie_value": cookie.get("cookieValue"),
                "remark": cookie.get("remark"),
                "created_at": cookie.get("createdAt"),
                "updated_at": cookie.get("updatedAt"),
            }
        else:
            data = {"platform": "zhilian", "cookie_value": None, "message": "未找到智联招聘Cookie记录"}
        response.update(success=True, data=data)
        return response
    except Exception as exc:
        response.update(success=False, message=f"读取Cookie记录失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.post("/save-cookie")
def save_zhilian_cookie():
    try:
        deps.get_playwright_manager().save_zhilian_cookies_to_db("手动保存")
        return {"success": True, "message": "已主动保存智联招聘Cookie到数据库"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"保存智联招聘Cookie失败: {exc}"})


# ==================== 任务管理 ====================

@router.post("/start")
def start_zhilian_job():
    response: Dict[str, Any] = {}
    pm = deps.get_playwright_manager()
    svc = deps.get_zhilian_job_service()
    try:
        if not pm.is_logged_in("zhilian"):
            response.update(success=False, message="请先登录智联招聘", status="not_logged_in")
            return JSONResponse(status_code=400, content=response)
        if svc.is_running():
            response.update(success=False, message="智联招聘任务已在运行中，请等待当前任务完成", status="running")
            return JSONResponse(status_code=400, content=response)

        def callback(pm_msg: JobProgressMessage):
            deps.get_live_activity_store().record(pm_msg)
            log.info("[%s] %s", pm_msg.platform, pm_msg.message)

        threading.Thread(target=lambda: svc.execute_delivery(callback), name="zhilian-start", daemon=True).start()
        response.update(success=True, message="智联招聘任务启动成功", status="started")
        log.info("通过API启动智联招聘任务成功")
        return response
    except Exception as exc:
        log.error("启动智联招聘任务失败", exc_info=True)
        response.update(success=False, message=f"启动智联招聘任务失败: {exc}", error=type(exc).__name__)
        return JSONResponse(status_code=500, content=response)


@router.post("/pause")
def pause_zhilian_job():
    ok = deps.get_zhilian_job_service().pause_delivery()
    return {"success": ok, "paused": True,
            "message": "投递已暂停，回消息后点「继续投递」从断点接着跑" if ok else "没有正在运行的智联任务，无需暂停"}


@router.post("/resume")
def resume_zhilian_job():
    ok = deps.get_zhilian_job_service().resume_delivery()
    return {"success": ok, "paused": not ok,
            "message": "投递已恢复，从断点继续" if ok else "任务当前不在暂停状态"}


@router.post("/stop")
def stop_zhilian_job():
    response: Dict[str, Any] = {}
    svc = deps.get_zhilian_job_service()
    try:
        if not svc.is_running():
            return JSONResponse(status_code=400, content={"success": False, "message": "没有正在运行的智联招聘任务"})
        if svc.is_within_startup_guard():
            log.warning("忽略启动 3 秒内的停止请求（疑似双击误触）")
            return {"success": False, "message": "任务刚启动，稍等一下再停止"}
        svc.stop_delivery()
        log.info("通过API停止智联招聘任务")
        return {"success": True, "message": "智联招聘任务停止请求已发送"}
    except Exception as exc:
        log.error("停止智联招聘任务失败", exc_info=True)
        response.update(success=False, message=f"停止智联招聘任务失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.post("/auto-continue")
def set_auto_continue(enabled: bool = Query(...)):
    try:
        deps.get_zhilian_job_service().set_auto_continue(enabled)
        return {"success": True, "autoContinue": enabled,
                "message": "已开启自动续跑：一轮结束后自动开始下一轮" if enabled
                else "已关闭自动续跑：本轮结束后不再自动开始"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"设置自动续跑失败: {exc}"})


@router.get("/status")
def get_current_status():
    response: Dict[str, Any] = {}
    try:
        status = deps.get_zhilian_job_service().get_status()
        response["success"] = True
        response.update(status)
        response["timestamp"] = int(time.time() * 1000)
        return response
    except Exception as exc:
        log.error("获取当前状态失败", exc_info=True)
        response.update(success=False, message=f"获取状态失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.get("/health")
def health_check():
    return {"success": True, "service": "ZhilianController", "status": "healthy",
            "timestamp": int(time.time() * 1000)}
