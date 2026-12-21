"""账号级封禁（403 / 访问受限）中断信号（对应原 AccountBlockedException）。"""
from __future__ import annotations

from app.workers.utils.account_block_guard import short_url


class AccountBlockedException(RuntimeError):
    def __init__(self, platform: str, blocked_url: str | None):
        super().__init__(f"{platform} 账号级封禁（403），立即停止：{short_url(blocked_url)}")
        self.platform = platform
        self.blocked_url = blocked_url or ""

    def get_platform(self) -> str:
        return self.platform

    def get_blocked_url(self) -> str:
        return self.blocked_url
