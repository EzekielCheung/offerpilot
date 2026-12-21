"""岗位工具函数（对应原 JobUtils）。"""
from __future__ import annotations

import random
from datetime import datetime
from typing import List, Optional

from app.workers.utils.constant import UNLIMITED_CODE


def append_param(name: str, value: Optional[str]) -> str:
    if not value or value == UNLIMITED_CODE:
        return ""
    return f"&{name}={value}"


def append_list_param(name: str, values: Optional[List[str]]) -> str:
    if not values:
        return ""
    if any(v == UNLIMITED_CODE for v in values):
        return ""
    return f"&{name}=" + ",".join(values)


def format_duration(start: datetime | float, end: datetime | float | None = None) -> str:
    """格式化时长。支持两个 datetime（或 epoch 秒），也支持单个秒数。"""
    if end is None and not isinstance(start, datetime):
        duration_seconds = float(start)
    else:
        start_ts = start.timestamp() if isinstance(start, datetime) else float(start)
        end_ts = (end.timestamp() if isinstance(end, datetime) else float(end)) if end is not None else start_ts
        duration_seconds = max(0.0, end_ts - start_ts)
    seconds = int(duration_seconds) % 60
    minutes = (int(duration_seconds) // 60) % 60
    hours = int(duration_seconds) // 3600
    return f"{hours}时{minutes}分{seconds}秒"


def get_random_number_in_range(min_value: int, max_value: int) -> int:
    if min_value > max_value:
        raise ValueError("max must be greater than or equal to min")
    return random.randint(min_value, max_value)
