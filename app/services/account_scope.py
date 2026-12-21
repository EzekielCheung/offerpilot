"""把平台解析成当前账号的作用域 key（对应原 AccountScope）。"""
from __future__ import annotations

import logging
from typing import Optional

log = logging.getLogger(__name__)


class AccountScope:
    def __init__(self, account_service=None):
        self._account_service = account_service

    def _svc(self):
        if self._account_service is not None:
            return self._account_service
        from app import deps
        return deps.get_account_service()

    def key(self, platform: Optional[str]) -> Optional[str]:
        if platform is None:
            return platform
        try:
            from app.services.account_service import AccountService
            svc = self._svc()
            if svc is None:
                return platform
            active = svc.get_active(platform)
            if AccountService.is_default_profile(active):
                return platform
            return f"{platform}#{active['id']}"
        except Exception as exc:
            log.debug("[%s] 解析账号作用域失败，按平台处理: %s", platform, exc)
            return platform

    def is_default_scope(self, platform: Optional[str]) -> bool:
        if platform is None:
            return True
        try:
            from app.services.account_service import AccountService
            svc = self._svc()
            if svc is None:
                return True
            return AccountService.is_default_profile(svc.get_active(platform))
        except Exception as exc:
            log.debug("[%s] 判断默认账号失败，按默认账号处理: %s", platform, exc)
            return True
