"""每个平台最后一条进度消息的内存快照（对应原 LiveActivityStore）。"""
from __future__ import annotations

import threading
import time
from typing import Any, Dict, Optional

MAX_LENGTH = 160


class LiveActivityStore:
    def __init__(self):
        self._latest: Dict[str, Dict[str, Any]] = {}
        self._lock = threading.Lock()

    def record(self, message: Any = None, type_: Optional[str] = None, text: Optional[str] = None) -> None:
        """记录一条进度消息。

        支持两种调用方式：
        - record(JobProgressMessage / dict)
        - record(platform, type, message)
        """
        platform: Optional[str] = None
        if text is None and type_ is None and message is not None and not isinstance(message, str):
            if isinstance(message, dict):
                platform = message.get("platform")
                type_ = message.get("type")
                text = message.get("message")
            else:
                platform = getattr(message, "platform", None)
                type_ = getattr(message, "type", None)
                text = getattr(message, "message", None)
        else:
            platform = message if isinstance(message, str) else getattr(message, "platform", None)
        if platform is None or text is None:
            return
        content = str(text).strip()
        if not content:
            return
        line_break = content.find("\n")
        if line_break > 0:
            content = content[:line_break]
        if len(content) > MAX_LENGTH:
            content = content[:MAX_LENGTH] + "…"
        with self._lock:
            self._latest[platform] = {
                "type": type_ or "info",
                "message": content,
                "at": int(time.time() * 1000),
            }

    def clear(self, platform: Optional[str]) -> None:
        if platform is not None:
            with self._lock:
                self._latest.pop(platform, None)

    def snapshot(self, platform: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            entry = self._latest.get(platform)
            return dict(entry) if entry else None
