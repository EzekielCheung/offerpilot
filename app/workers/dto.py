"""任务进度消息 DTO（对应原 JobProgressMessage）。"""
from __future__ import annotations

import time
from dataclasses import dataclass, asdict
from typing import Any, Optional


@dataclass
class JobProgressMessage:
    platform: str
    type: str
    message: str
    current: Optional[int] = None
    total: Optional[int] = None
    timestamp: Optional[int] = None
    accountId: Optional[int] = None
    accountName: Optional[str] = None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    def get_platform(self) -> str:
        return self.platform

    def get_type(self) -> str:
        return self.type

    def get_message(self) -> str:
        return self.message

    @staticmethod
    def _now() -> int:
        return int(time.time() * 1000)

    @classmethod
    def progress(cls, platform: str, message: str, current: int, total: int) -> "JobProgressMessage":
        return cls(platform=platform, type="progress", message=message, current=current, total=total,
                   timestamp=cls._now())

    @classmethod
    def info(cls, platform: str, message: str) -> "JobProgressMessage":
        return cls(platform=platform, type="info", message=message, timestamp=cls._now())

    @classmethod
    def success(cls, platform: str, message: str) -> "JobProgressMessage":
        return cls(platform=platform, type="success", message=message, timestamp=cls._now())

    @classmethod
    def error(cls, platform: str, message: str) -> "JobProgressMessage":
        return cls(platform=platform, type="error", message=message, timestamp=cls._now())

    @classmethod
    def warning(cls, platform: str, message: str) -> "JobProgressMessage":
        return cls(platform=platform, type="warning", message=message, timestamp=cls._now())
