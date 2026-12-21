"""搜索维度组合展开（对应原 SearchCombos）。"""
from __future__ import annotations

import re
from typing import List, Optional


class Combo:
    """一个搜索组合。"""

    def __init__(self, index: int, keyword: Optional[str], city: Optional[str],
                 experience: Optional[str], degree: Optional[str],
                 activity: Optional[str], salary: Optional[str]):
        self.index = index
        self.keyword = keyword
        self.city = city
        self.experience = experience
        self.degree = degree
        self.activity = activity
        self.salary = salary

    def __str__(self) -> str:
        return (
            f"{self.keyword}@{self.city or '不限城市'}"
            f" | 经验:{self.experience or '不限'}"
            f" | 学历:{self.degree or '不限'}"
            f" | 活跃:{self.activity or '不限'}"
            f" | 薪资:{self.salary or '不限'}"
        )


def _or_unlimited(src: Optional[List[str]]) -> List[Optional[str]]:
    out = [s.strip() for s in (src or []) if s is not None and s.strip()]
    return out if out else [None]


def expand(keywords: Optional[List[str]], cities: Optional[List[str]],
           experiences: Optional[List[str]], degrees: Optional[List[str]],
           activities: Optional[List[str]], salaries: Optional[List[str]]) -> List[Combo]:
    kws = _or_unlimited(keywords)
    cts = _or_unlimited(cities)
    exps = _or_unlimited(experiences)
    degs = _or_unlimited(degrees)
    acts = _or_unlimited(activities)
    sals = _or_unlimited(salaries)

    out: List[Combo] = []
    for city in cts:
        for kw in kws:
            for exp in exps:
                for deg in degs:
                    for act in acts:
                        for sal in sals:
                            out.append(Combo(len(out), kw, city, exp, deg, act, sal))
    return out


def split_salary_values(raw: Optional[str]) -> List[str]:
    out: List[str] = []
    if raw is None:
        return out
    for part in re.split(r"[;；\r\n]+", raw):
        v = part.strip()
        if not v:
            continue
        if v == "不限":
            return []
        out.append(v)
    return out
