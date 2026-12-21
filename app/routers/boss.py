"""Boss 平台控制器（对应原 BossController）：进度 SSE 与任务接口。"""
from __future__ import annotations

import json
import logging
import threading
import time
from typing import Any, Dict

from fastapi import APIRouter, Query, Request
from fastapi.responses import JSONResponse

from app import deps
from app.routers.common import json_dumps, sse_stream_response
from app.workers.dto import JobProgressMessage

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/boss", tags=["boss"])


def send_boss_progress(message: JobProgressMessage) -> None:
    try:
        active = deps.get_account_service().get_active(message.platform)
        if active is not None:
            message.accountId = active.get("id")
            message.accountName = active.get("name")
    except Exception as exc:
        log.debug("读取进度消息账号信息失败: %s", exc)
    try:
        deps.get_live_activity_store().record(message)
    except Exception as exc:
        log.debug("记录实时进度失败: %s", exc)
    try:
        deps.get_boss_progress_registry().broadcast_sync(
            "progress", json.dumps(message.to_dict(), ensure_ascii=False, default=str))
    except Exception:
        log.error("序列化Boss进度消息失败", exc_info=True)


@router.get("/stream")
async def stream_boss_progress(request: Request):
    registry = deps.get_boss_progress_registry()

    def on_connect(conn):
        conn.queue.put_nowait(("connected", json_dumps({"message": "已连接到Boss投递进度推送"})))

    return sse_stream_response(request, registry, on_connect)


@router.post("/execute")
def execute_boss():
    svc = deps.get_boss_job_service()
    if svc.is_running():
        return {"status": "already_running", "message": "Boss投递任务已在运行中"}
    threading.Thread(target=lambda: svc.execute_delivery(send_boss_progress),
                     name="boss-execute", daemon=True).start()
    return {"status": "started", "message": "Boss投递任务已启动"}


@router.post("/start")
def start_boss():
    response: Dict[str, Any] = {}
    pm = deps.get_playwright_manager()
    svc = deps.get_boss_job_service()
    try:
        if not pm.is_logged_in("boss"):
            response.update(success=False, message="请先登录Boss直聘", status="not_logged_in")
            return JSONResponse(status_code=400, content=response)
        if svc.is_running():
            seconds = svc.running_for_millis() // 1000
            response.update(
                success=False,
                message=f"Boss任务已在运行中（已运行 {seconds // 60} 分 {seconds % 60} 秒）。"
                        f"如果长时间没有进展，先点\"停止投递\"再重新开始",
                status="running", runningSeconds=seconds,
            )
            return JSONResponse(status_code=400, content=response)

        def callback(pm_msg: JobProgressMessage):
            send_boss_progress(pm_msg)
            log.info("[%s] %s", pm_msg.platform, pm_msg.message)

        threading.Thread(target=lambda: svc.execute_delivery(callback), name="boss-start", daemon=True).start()
        response.update(success=True, message="Boss任务启动成功", status="started")
        log.info("通过API启动Boss任务成功")
        return response
    except Exception as exc:
        log.error("启动Boss任务失败", exc_info=True)
        response.update(success=False, message=f"启动Boss任务失败: {exc}", error=type(exc).__name__)
        return JSONResponse(status_code=500, content=response)


@router.post("/stop")
def stop_boss():
    response: Dict[str, Any] = {}
    svc = deps.get_boss_job_service()
    try:
        if not svc.is_running():
            return JSONResponse(status_code=400, content={"success": False, "message": "没有正在运行的Boss任务"})
        svc.stop_delivery()
        log.info("通过API停止Boss任务")
        return {"success": True, "message": "Boss任务停止请求已发送"}
    except Exception as exc:
        log.error("停止Boss任务失败", exc_info=True)
        response.update(success=False, message=f"停止Boss任务失败: {exc}")
        return JSONResponse(status_code=500, content=response)


@router.post("/pause")
def pause_boss():
    ok = deps.get_boss_job_service().pause_delivery()
    return {"success": ok, "paused": True,
            "message": "投递已暂停，回消息后点「继续投递」从断点接着跑" if ok else "没有正在运行的Boss任务，无需暂停"}


@router.post("/resume")
def resume_boss():
    ok = deps.get_boss_job_service().resume_delivery()
    return {"success": ok, "paused": not ok,
            "message": "投递已恢复，从断点继续" if ok else "任务当前不在暂停状态"}


@router.post("/auto-continue")
def set_auto_continue(enabled: bool = Query(...)):
    try:
        deps.get_boss_job_service().set_auto_continue(enabled)
        return {"success": True, "autoContinue": enabled,
                "message": "已开启自动续跑：一轮结束后自动开始下一轮" if enabled
                else "已关闭自动续跑：本轮结束后不再自动开始"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"设置自动续跑失败: {exc}"})


@router.post("/login")
def login_boss():
    pm = deps.get_playwright_manager()

    def run():
        try:
            pm.trigger_boss_login()
        except Exception as exc:
            log.warning("后台触发Boss登录失败: %s", exc)

    try:
        threading.Thread(target=run, name="boss-login-trigger", daemon=True).start()
        return {"success": True, "message": "已打开Boss登录页，请在浏览器窗口扫码登录"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"触发Boss登录失败: {exc}"})


@router.post("/logout")
def logout_boss():
    try:
        pm = deps.get_playwright_manager()
        pm.set_login_status("boss", False)
        deps.get_cookie_service().clear_cookie_by_platform("boss", "手动退出")
        try:
            pm.clear_boss_cookies()
        except Exception as exc:
            log.warning("清理Boss上下文Cookie异常: %s", exc)
        return {"success": True, "message": "Boss已退出登录，数据库Cookie和上下文Cookie均已清理"}
    except Exception as exc:
        log.error("退出登录失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"退出登录失败: {exc}"})


@router.get("/status")
def get_boss_status():
    return deps.get_boss_job_service().get_status()


@router.post("/clear-ban")
def clear_ban_cooldown():
    try:
        deps.get_boss_job_service().clear_ban_cooldown()
        return {"success": True, "message": "已解除封禁冷却，可以重新开始投递"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"解除失败: {exc}"})


@router.get("/health")
def boss_health():
    return {"success": True, "service": "BossController", "status": "healthy",
            "timestamp": int(time.time() * 1000)}
