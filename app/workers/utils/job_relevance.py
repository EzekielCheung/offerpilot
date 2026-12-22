"""岗位相关性闸门（对应原 JobRelevance）。

投递方向完全由「本地判定」配置的方向词决定；程序不再内置具体岗位方向、
技术语言或「AI 信号」等硬编码规则。
"""
from __future__ import annotations

from typing import List, Optional


def direction_skip_reason(job_title: Optional[str], directions: Optional[List[str]]) -> Optional[str]:
    """岗位标题必须包含配置的方向词之一；未配置方向词表示不限方向。"""
    if not directions:
        return None
    if not job_title or not job_title.strip():
        return None
    t = job_title.lower()
    for d in directions:
        if d and d.strip() and d.strip().lower() in t:
            return None
    return "岗位标题未命中投递方向"
