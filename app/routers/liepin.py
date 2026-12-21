"""猎聘控制器（对应原 LiepinController）。"""
from __future__ import annotations

import logging
import threading
import time
from typing import Any, Dict

from fastapi import APIRouter, Body, Query, Request
from fastapi.responses import JSONResponse

from app import deps
from app.workers.dto import JobProgressMessage

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/liepin", tags=["liepin"])


@router.post("/pause")
def pause_liepin_job():
    ok = deps.get_liepin_job_service().pause_delivery()
    return {"success": ok, "paused": True,
            "message": "投递已暂停，回消息后点「继续投递」从断点接着跑" if ok else "没有正在运行的猎聘任务，无需暂停"}


@router.post("/resume")
def resume_liepin_job():
    ok = deps.get_liepin_job_service().resume_delivery()
    return {"success": ok, "paused": not ok,
            "message": "投递已恢复，从断点继续" if ok else "任务当前不在暂停状态"}


@router.post("/login")
def trigger_liepin_login():
    pm = deps.get_playwright_manager()

    def run():
        try:
            pm.trigger_liepin_login()
        except Exception as exc:
            log.warning("后台触发猎聘登录失败: %s", exc)

    try:
        threading.Thread(target=run, name="liepin-login-trigger", daemon=True).start()
        return {"success": True, "message": "已打开猎聘登录入口，请在浏览器弹窗里扫码"}
    except Exception as exc:
        log.error("触发猎聘登录失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"触发猎聘登录失败: {exc}"})


@router.get("/login-status")
def check_login_status():
    try:
        is_logged_in = deps.get_playwright_manager().is_logged_in("liepin")
        return {"success": True, "isLoggedIn": is_logged_in, "message": "已登录" if is_logged_in else "未登录"}
    except Exception as exc:
        log.error("检查猎聘登录状态失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"检查登录状态失败: {exc}"})


@router.post("/start")
def start_liepin_job():
    response: Dict[str, Any] = {}
    pm = deps.get_playwright_manager()
    svc = deps.get_liepin_job_service()
    try:
        if not pm.is_logged_in("liepin"):
            response.update(success=False, message="请先登录猎聘", status="not_logged_in")
            return JSONResponse(status_code=400, content=response)
        if svc.is_running():
            response.update(success=False, message="猎聘任务已在运行中，请等待当前任务完成", status="running")
            return JSONResponse(status_code=400, content=response)

        def callback(pm_msg: JobProgressMessage):
            deps.get_live_activity_store().record(pm_msg)
            log.info("[%s] %s", pm_msg.platform, pm_msg.message)

        threading.Thread(target=lambda: svc.execute_delivery(callback), name="liepin-start", daemon=True).start()
        response.update(success=True, message="猎聘任务启动成功", status="started")
        log.info("通过API启动猎聘任务成功")
        return response
    except Exception as exc:
        log.error("启动猎聘任务失败", exc_info=True)
        response.update(success=False, message=f"启动猎聘任务失败: {exc}", error=type(exc).__name__)
        return JSONResponse(status_code=500, content=response)


@router.post("/stop")
def stop_liepin_job():
    response: Dict[str, Any] = {}
    svc = deps.get_liepin_job_service()
    try:
        if not svc.is_running():
            return JSONResponse(status_code=400, content={"success": False, "message": "没有正在运行的猎聘任务"})
        if svc.is_within_startup_guard():
            log.warning("忽略启动 3 秒内的停止请求（疑似误触）")
            return {"success": False, "message": "任务刚启动，稍等一下再停止"}
        svc.stop_delivery()
        log.info("通过API停止猎聘任务")
        return {"success": True, "message": "猎聘任务停止请求已发送"}
    except Exception as exc:
        log.error("停止猎聘任务失败", exc_info=True)
        response.update(success=False, message=f"停止猎聘任务失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.get("/status")
def get_current_status():
    response: Dict[str, Any] = {}
    try:
        status = deps.get_liepin_job_service().get_status()
        response["success"] = True
        response.update(status)
        response["timestamp"] = int(time.time() * 1000)
        return response
    except Exception as exc:
        log.error("获取猎聘当前状态失败", exc_info=True)
        response.update(success=False, message=f"获取状态失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.post("/auto-continue")
def set_auto_continue(enabled: bool = Query(...)):
    try:
        deps.get_liepin_job_service().set_auto_continue(enabled)
        return {"success": True, "autoContinue": enabled,
                "message": "已开启自动续跑：一轮结束后自动开始下一轮" if enabled
                else "已关闭自动续跑：本轮结束后不再自动开始"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"设置自动续跑失败: {exc}"})


@router.get("/health")
def health_check():
    return {"success": True, "service": "LiepinController", "status": "healthy",
            "timestamp": int(time.time() * 1000)}


# ==================== 配置管理 ====================

@router.get("/config")
def get_all_liepin_config():
    svc = deps.get_liepin_service()
    config = svc.get_first_config()
    if config is None:
        config = {"id": None, "keywords": None, "city": None, "salaryCode": None, "experience": None,
                  "degree": None, "companySize": None, "activity": None, "blacklist": None,
                  "sendResume": None, "createdAt": None, "updatedAt": None}
    return {"config": config, "options": {"city": svc.get_options_by_type("city")}}


@router.put("/config")
def update_liepin_config(config: Dict[str, Any] = Body(default_factory=dict)):
    svc = deps.get_liepin_service()
    config = dict(config or {})
    if config.get("city") is not None and str(config.get("city")) != "":
        config["city"] = svc.normalize_cities_to_names(str(config.get("city")))
    if config.get("id") is not None:
        return svc.update_config(config)
    return svc.save_or_update_first_selective(config)


@router.get("/config/options/{type}")
def get_options_by_type(type: str):
    return deps.get_liepin_service().get_options_by_type(type)


@router.get("/cookie")
def get_liepin_cookie_record():
    response: Dict[str, Any] = {}
    try:
        cookie = deps.get_cookie_service().get_cookie_by_platform("liepin")
        if cookie is not None:
            data = {
                "platform": cookie.get("platform"),
                "cookie_value": cookie.get("cookieValue"),
                "remark": cookie.get("remark"),
                "created_at": cookie.get("createdAt"),
                "updated_at": cookie.get("updatedAt"),
            }
        else:
            data = {"platform": "liepin", "cookie_value": None, "message": "未找到猎聘Cookie记录"}
        response.update(success=True, data=data)
        return response
    except Exception as exc:
        response.update(success=False, message=f"读取Cookie记录失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.post("/logout")
def logout_liepin():
    try:
        pm = deps.get_playwright_manager()
        pm.set_login_status("liepin", False)
        deps.get_cookie_service().clear_cookie_by_platform("liepin", "手动退出")
        try:
            pm.clear_liepin_cookies()
        except Exception as exc:
            log.warning("清理猎聘上下文Cookie时发生异常，但不影响退出流程: %s", exc)
        return {"success": True, "message": "猎聘已退出登录，数据库Cookie和上下文Cookie均已清理"}
    except Exception as exc:
        log.error("猎聘退出登录失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"退出登录失败: {exc}"})


@router.post("/save-cookie")
def save_liepin_cookie():
    try:
        deps.get_playwright_manager().save_liepin_cookies_to_db("手动保存")
        return {"success": True, "message": "已主动保存猎聘Cookie到数据库"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"保存猎聘Cookie失败: {exc}"})
