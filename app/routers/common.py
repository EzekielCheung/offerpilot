"""路由公共辅助：SSE 流式响应、时间戳、账号运行状态判断。"""
from __future__ import annotations

import asyncio
import json
import logging
import time
from typing import Any, Callable, Dict

from fastapi import Request
from fastapi.responses import StreamingResponse

from app import deps
from app.services.sse_registry import SseConnection, SseEmitterRegistry

log = logging.getLogger(__name__)


def now_ms() -> int:
    return int(time.time() * 1000)


def sse_format(event: str, data: str) -> str:
    lines = []
    for line in str(data).splitlines() or [""]:
        lines.append(f"data: {line}")
    return f"event: {event}\n" + "\n".join(lines) + "\n\n"


def sse_stream_response(request: Request, registry: SseEmitterRegistry,
                        on_connect: Callable[[SseConnection], None] | None = None) -> StreamingResponse:
    """构造 text/event-stream 响应；on_connect 在连接建立时同步执行（用于推送 connected 事件）。"""

    async def event_generator():
        conn = registry.create()
        try:
            if on_connect is not None:
                on_connect(conn)
            while True:
                # 客户端断开时 ASGI 会取消生成器（CancelledError/GeneratorExit），在 finally 清理连接；
                # 这里不做主动 is_disconnected() 轮询，避免在 TestClient 等场景阻塞接收通道。
                try:
                    event, data = await asyncio.wait_for(conn.queue.get(), timeout=15.0)
                except asyncio.TimeoutError:
                    continue
                yield sse_format(event, data)
        except asyncio.CancelledError:
            pass
        except GeneratorExit:
            pass
        except Exception as exc:
            log.debug("[%s] SSE 连接结束: %s", registry.channel, exc)
        finally:
            registry.remove(conn)

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


def is_platform_running(platform: str) -> bool:
    try:
        if platform == "boss":
            return bool(deps.get_boss_job_service().is_running())
        if platform == "liepin":
            return bool(deps.get_liepin_job_service().is_running())
        if platform == "zhilian":
            return bool(deps.get_zhilian_job_service().is_running())
    except Exception:
        return False
    return False


def job_service(platform: str):
    if platform == "boss":
        return deps.get_boss_job_service()
    if platform == "liepin":
        return deps.get_liepin_job_service()
    if platform == "zhilian":
        return deps.get_zhilian_job_service()
    raise ValueError(f"不支持的平台: {platform}")


def json_dumps(data: Any) -> str:
    return json.dumps(data, ensure_ascii=False, default=str)
