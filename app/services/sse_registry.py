"""SSE 连接池公共组件（对应原 SseEmitterRegistry）。

基于 asyncio.Queue 实现：每个客户端连接对应一个 Queue，广播时把 (event, data)
投递给所有存活连接；心跳由后台任务定时调用 heartbeat() 写入。
"""
from __future__ import annotations

import asyncio
import logging
from typing import Dict, List, Optional, Tuple

log = logging.getLogger(__name__)


class SseConnection:
    def __init__(self, queue: asyncio.Queue, loop: Optional[asyncio.AbstractEventLoop] = None):
        self.queue = queue
        self.loop = loop
        self.closed = False

    async def send(self, event: str, data: str) -> None:
        await self.queue.put((event, data))

    def send_sync(self, event: str, data: str) -> None:
        """线程安全投递：从非事件循环线程唤醒事件循环并写入队列。"""
        item = (event, data)
        loop = self.loop
        if loop is not None and loop.is_running() and not loop.is_closed():
            loop.call_soon_threadsafe(self.queue.put_nowait, item)
        else:
            self.queue.put_nowait(item)

    def close(self) -> None:
        self.closed = True


class SseEmitterRegistry:
    def __init__(self, channel: str = "default"):
        self.channel = channel
        self._connections: List[SseConnection] = []
        self._lock = asyncio.Lock()

    def create(self, loop: Optional[asyncio.AbstractEventLoop] = None) -> SseConnection:
        if loop is None:
            try:
                loop = asyncio.get_running_loop()
            except RuntimeError:
                loop = None
        queue: asyncio.Queue = asyncio.Queue()
        conn = SseConnection(queue, loop)
        self._connections.append(conn)
        log.debug("[%s] SSE 连接已创建，当前连接数 %d", self.channel, len(self._connections))
        return conn

    def remove(self, conn: SseConnection) -> None:
        conn.close()
        if conn in self._connections:
            self._connections.remove(conn)
            log.debug("[%s] SSE 连接已移除，当前连接数 %d", self.channel, len(self._connections))

    def is_empty(self) -> bool:
        return not self._connections

    def connection_count(self) -> int:
        return len(self._connections)

    async def broadcast(self, event_name: str, data: str) -> None:
        dead: List[SseConnection] = []
        for conn in list(self._connections):
            if conn.closed:
                dead.append(conn)
                continue
            try:
                await conn.send(event_name, "" if data is None else data)
            except Exception as exc:
                log.debug("[%s] SSE 推送失败（移除连接）: %s", self.channel, exc)
                dead.append(conn)
        for conn in dead:
            self.remove(conn)

    def broadcast_sync(self, event_name: str, data: str) -> None:
        """供非事件循环线程调用的广播入口：线程安全地投递到各连接队列。"""
        dead: List[SseConnection] = []
        for conn in list(self._connections):
            if conn.closed:
                dead.append(conn)
                continue
            try:
                conn.send_sync(event_name, "" if data is None else data)
            except Exception as exc:
                log.debug("[%s] SSE 同步推送失败（移除连接）: %s", self.channel, exc)
                dead.append(conn)
        for conn in dead:
            self.remove(conn)

    async def heartbeat(self) -> None:
        await self.broadcast("ping", "keep-alive")
