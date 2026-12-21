"""智联招聘配置数据类（对应原 worker/zhilian/ZhilianConfig）。"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import List, Optional


@dataclass
class ZhilianConfig:
    keywords: List[str] = field(default_factory=list)
    city_code: str = "0"
    area_filter: Optional[List[str]] = None
    area_filter_scope: Optional[List[str]] = None
    salary: str = "0"
    experience: Optional[str] = None
    degree: Optional[str] = None
    company_size: Optional[str] = None
    activity: Optional[str] = None
    blacklist: List[str] = field(default_factory=list)
