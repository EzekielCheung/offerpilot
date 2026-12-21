"""账号级封禁（403 / 访问受限）的统一识别（对应原 AccountBlockGuard）。"""
from __future__ import annotations

import logging
import re
import time
from datetime import datetime, timedelta, timezone
from typing import Optional

log = logging.getLogger(__name__)

_BLOCK_URL_MARKS = {
    "boss": ["/web/passport/zp/403", "/web/passport/zp/deny", "403.html", "code=32"],
    "liepin": ["403.html", "/403", "access-denied", "access_denied", "no-permission", "forbidden"],
    "zhilian": ["403.html", "/403", "access-denied", "access_denied", "no-permission", "forbidden"],
}

_VERIFY_URL_MARKS = ["verify", "captcha", "safe.liepin.com", "security-check"]

_BLOCK_TEXTS = [
    "账号存在异常行为", "账户存在异常行为",
    "账号存在风险", "账户存在风险", "您的账号存在风险",
    "已被限制访问", "被限制访问", "暂时无法访问",
    "账号存在异常", "账户存在异常",
    "账号已被封禁", "账户已被封禁",
    "账号已被限制", "账户已被限制",
    "已被限制登录", "限制登录",
    "系统检测到异常", "系统检测到您的账号",
    "访问受限", "禁止访问",
]

_BLOCK_PAGE_MAX_TEXT = 3000

_RESTORE_TIME = re.compile(
    r"将于\s*(\d{4})\s*[-/年]\s*(\d{1,2})\s*[-/月]\s*(\d{1,2})\s*日?\s*"
    r"(\d{1,2})\s*[:：]\s*(\d{2})\s*(?:恢复|解除|解封)"
)
_RESTORE_RELATIVE = re.compile(
    r"(\d+)\s*(分钟|小时|天)\s*(?:后|以后|之后)\s*(?:恢复|解除|解封)"
)
_RELATIVE_UNIT_MS = {"分钟": 60_000, "小时": 3_600_000, "天": 86_400_000}


def is_blocked_url(platform: str, url: Optional[str]) -> bool:
    if not url or not url.strip():
        return False
    marks = _BLOCK_URL_MARKS.get(platform)
    if not marks:
        return False
    lower = url.lower()
    return any(m.lower() in lower for m in marks)


def is_verify_url(url: Optional[str]) -> bool:
    if not url:
        return False
    lower = url.lower()
    return any(m in lower for m in _VERIFY_URL_MARKS)


def is_blocked_page(platform: str, page) -> bool:
    if page is None:
        return False
    try:
        if page.is_closed():
            return False
    except Exception:
        return False

    url = safe_url(page)
    if is_verify_url(url):
        return False
    if is_blocked_url(platform, url):
        return True

    try:
        text = page.locator("body").inner_text(timeout=1500)
        if not text or len(text) > _BLOCK_PAGE_MAX_TEXT:
            return False
        for keyword in _BLOCK_TEXTS:
            if keyword in text:
                return True
    except Exception:
        pass
    return False


def parse_restore_time(page) -> int:
    if page is None:
        return 0
    try:
        if page.is_closed():
            return 0
        text = page.locator("body").inner_text(timeout=1500)
        return parse_restore_time_from_text(text)
    except Exception as exc:
        log.debug("解析拦截页解封时间失败（回落默认冷却）：%s", exc)
        return 0


def parse_restore_time_from_text(text: Optional[str]) -> int:
    if not text:
        return 0
    try:
        m = _RESTORE_TIME.search(text)
        if not m:
            rel = _RESTORE_RELATIVE.search(text)
            if rel:
                unit_ms = _RELATIVE_UNIT_MS.get(rel.group(2), 0)
                if unit_ms > 0:
                    return int(time.time() * 1000) + int(rel.group(1)) * unit_ms
            return 0
        shanghai = timezone(timedelta(hours=8))  # 中国无夏令时，固定 UTC+8 即可，避免依赖 tzdata
        until = datetime(
            int(m.group(1)), int(m.group(2)), int(m.group(3)),
            int(m.group(4)), int(m.group(5)),
            tzinfo=shanghai,
        )
        epoch_ms = int(until.timestamp() * 1000)
        return epoch_ms if epoch_ms > int(time.time() * 1000) else 0
    except Exception as exc:
        log.debug("解析解封时间文本失败（回落默认冷却）：%s", exc)
        return 0


def safe_url(page) -> str:
    try:
        url = page.url if page is not None else None
        return url or ""
    except Exception:
        return ""


def short_url(url: Optional[str]) -> str:
    if not url:
        return "?"
    q = url.find("?")
    return url if q < 0 else url[:q]
