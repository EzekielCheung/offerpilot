"""招聘方活跃文案的新鲜度解析（对应原 ActivityFreshness）。"""
from __future__ import annotations

import re
from typing import Optional

ONLINE = 0
TODAY = 1
THREE_DAYS = 2
WEEK = 3
STALE = 4
UNKNOWN = -1

_TODAY_WORDS = [
    "今日", "今天", "分钟前", "小时前", "刚刚",
    "一日内", "一天以内", "1日内", "1天内", "1日以内",
]
_THREE_DAY_WORDS = [
    "两日内", "二日内", "2日内", "2天内", "2日以内",
    "三日内", "三天以内", "3日内", "3天内", "3日以内",
]
_WEEK_WORDS = ["周", "7日", "7天", "高回复率"]
_STALE_WORDS = ["月", "年"]

_ONLINE_WITH_TIME = re.compile(r"[0-9一二三四五六七八九十]+\s*(?:分钟|小时|秒|分)\s*前.{0,4}在线")
_ONLINE_BARE = re.compile(r"(?:^|\s)在线(?=$|\s|[，,。；;、])")


def _contains_any(text: str, words: list[str]) -> bool:
    return any(w in text for w in words)


def level(text: Optional[str]) -> int:
    if not text or not text.strip():
        return UNKNOWN
    t = text.lower()
    if _ONLINE_WITH_TIME.search(t) or _ONLINE_BARE.search(t):
        return ONLINE
    if "刚刚" in t:
        return ONLINE
    if "活跃" not in t and "回复" not in t:
        return UNKNOWN
    if _contains_any(t, _TODAY_WORDS):
        return TODAY
    if _contains_any(t, _THREE_DAY_WORDS):
        return THREE_DAYS
    if _contains_any(t, _WEEK_WORDS):
        return WEEK
    if _contains_any(t, _STALE_WORDS):
        return STALE
    return UNKNOWN


def within(text: Optional[str], max_level: int) -> bool:
    lv = level(text)
    return lv == UNKNOWN or lv <= max_level
