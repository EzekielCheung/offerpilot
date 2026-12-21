"""登录状态 SSE 推送（对应原 JobController）。"""
from __future__ import annotations

import json
import logging
import threading

from fastapi import APIRouter, Request

from app import deps
from app.routers.common import json_dumps, sse_stream_response

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api", tags=["jobs"])

_listener_lock = threading.Lock()
_listener_registered = False


def _on_login_status_change(change) -> None:
    try:
        data = json.dumps({
            "platform": change.platform,
            "isLoggedIn": change.isLoggedIn,
            "timestamp": change.timestamp,
        }, ensure_ascii=False)
        deps.get_login_status_registry().broadcast_sync("login-status", data)
    except Exception:
        log.error("序列化登录状态消息失败", exc_info=True)


def _ensure_listener() -> None:
    global _listener_registered
    if _listener_registered:
        return
    with _listener_lock:
        if _listener_registered:
            return
        deps.get_playwright_manager().add_login_status_listener(_on_login_status_change)
        _listener_registered = True


@router.get("/jobs/login-status/stream")
async def stream_login_status(request: Request):
    _ensure_listener()
    registry = deps.get_login_status_registry()
    pm = deps.get_playwright_manager()

    def on_connect(conn):
        payload = {
            "message": "已连接到登录状态推送",
            "bossLoggedIn": pm.is_logged_in("boss"),
            "liepinLoggedIn": pm.is_logged_in("liepin"),
            "zhilianLoggedIn": pm.is_logged_in("zhilian"),
        }
        conn.queue.put_nowait(("connected", json_dumps(payload)))

    return sse_stream_response(request, registry, on_connect)
