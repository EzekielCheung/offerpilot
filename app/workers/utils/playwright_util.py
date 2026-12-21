"""线程休眠工具（对应原 PlaywrightUtil）。"""
from __future__ import annotations

import logging
import time

log = logging.getLogger(__name__)


def sleep(seconds: int | float) -> None:
    """等待指定秒数。"""
    try:
        time.sleep(seconds)
    except Exception as exc:  # pragma: no cover
        log.error("Sleep 被中断: %s", exc)


def sleep_ms(millis: int | float) -> None:
    """等待指定毫秒数（<=0 直接返回）。"""
    if millis is None or millis <= 0:
        return
    try:
        time.sleep(millis / 1000.0)
    except Exception as exc:  # pragma: no cover
        log.error("SleepMs 被中断: %s", exc)
