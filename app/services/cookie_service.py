"""Cookie 读写兼容层（对应原 CookieService），内部全部委托给 AccountService。"""
from __future__ import annotations

import logging
from typing import Any, Dict, List, Optional

log = logging.getLogger(__name__)


class CookieService:
    def __init__(self, account_service=None):
        self._account_service = account_service

    def _svc(self):
        if self._account_service is not None:
            return self._account_service
        from app import deps
        return deps.get_account_service()

    def ensure_cookie_table(self) -> None:
        # account 表由 AccountService 建；保留方法签名兼容旧调用
        pass

    def get_cookie_by_platform(self, platform: str) -> Optional[Dict[str, Any]]:
        account = self._svc().get_active(platform)
        if account is None:
            return None
        return {
            "id": account.get("id"),
            "platform": account.get("platform"),
            "cookieValue": account.get("cookieValue"),
            "remark": account.get("remark"),
            "createdAt": account.get("createdAt"),
            "updatedAt": account.get("updatedAt"),
        }

    def save_or_update_cookie(self, platform: str, cookie_value: str, remark: str) -> bool:
        return self._svc().save_cookie(platform, cookie_value, remark)

    def clear_cookie_by_platform(self, platform: str, remark: str) -> bool:
        return self._svc().clear_cookie(platform, remark)

    def delete_cookie(self, platform: str) -> bool:
        return self._svc().clear_cookie(platform, "deleted")

    def get_all_cookies(self) -> List[Dict[str, Any]]:
        result = []
        for account in self._svc().list_all():
            result.append({
                "id": account.get("id"),
                "platform": account.get("platform"),
                "cookieValue": account.get("cookieValue"),
                "remark": f"{account.get('remark') or ''} / {account.get('name') or ''}",
                "createdAt": account.get("createdAt"),
                "updatedAt": account.get("updatedAt"),
            })
        return result
