"""线程休眠与拟人动作工具（对应原 PlaywrightUtil）。"""
from __future__ import annotations

import logging
import random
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


def human_mouse_move(page, area: tuple = (200, 1000, 150, 650)) -> None:
    """在视口内随机移动鼠标（不带点击），供等待期间调用，模拟真人自然动作。

    只移动鼠标、不做滚动：避免滚动触发列表懒加载导致卡片下标错位。
    任何异常都吞掉：拟人动作失败绝不影响主流程。
    """
    if page is None:
        return
    try:
        if page.is_closed():
            return
    except Exception:
        pass
    try:
        x0, x1, y0, y1 = area
        x = random.randint(int(x0), int(x1))
        y = random.randint(int(y0), int(y1))
        try:
            page.mouse.move(x, y, steps=random.randint(2, 6))
        except TypeError:
            page.mouse.move(x, y)
    except Exception as exc:
        log.debug("拟人鼠标移动失败（忽略）: %s", exc)
