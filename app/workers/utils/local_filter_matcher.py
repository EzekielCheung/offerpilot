"""本地判定匹配器（对应原 LocalFilterMatcher，三平台共用）。"""
from __future__ import annotations

import re
from typing import List, Optional


# ==================== 学历 ====================

def degree_level(text: Optional[str]) -> float:
    if text is None:
        return -1
    t = re.sub(r"\s", "", text)
    if not t or "不限" in t:
        return -1
    if "博士" in t:
        return 5
    if "硕士" in t or "研究生" in t:
        return 4
    if "本科" in t:
        return 3
    if "大专" in t or "专科" in t:
        return 2
    if "中专" in t or "中技" in t:
        return 1
    if "高中" in t:
        return 0.5
    if "初中" in t:
        return 0
    return -1


def match_degree(selected: Optional[List[str]], job_degree: Optional[str]) -> bool:
    if not selected:
        return True
    job_unlimited = job_degree is not None and "不限" in job_degree
    job_level = degree_level(job_degree)
    if job_level < 0 and not job_unlimited:
        return True
    for s in selected:
        if s == "不限":
            if job_unlimited:
                return True
            continue
        lv = degree_level(s)
        if lv < 0:
            continue
        if job_level < 0:
            return True
        if lv == job_level:
            return True
    return False


# ==================== 工作年限 ====================

def year_span(text: Optional[str]) -> Optional[list[int]]:
    if text is None:
        return None
    t = re.sub(r"\s", "", text)
    if not t or "不限" in t:
        return None
    if "应届" in t or "在校" in t:
        return [0, 1]
    m = re.search(r"(\d+)\s*[-~至]\s*(\d+)\s*年", t)
    if m:
        return [int(m.group(1)), int(m.group(2))]
    m = re.search(r"(\d+)\s*年以上", t)
    if m:
        return [int(m.group(1)), 99]
    m = re.search(r"(\d+)\s*年(以下|以内)", t)
    if m:
        return [0, int(m.group(1))]
    return None


def match_experience(selected: Optional[List[str]], job_exp: Optional[str]) -> bool:
    if not selected:
        return True
    job_unlimited = job_exp is not None and "不限" in job_exp
    job = None if job_unlimited else year_span(job_exp)
    if job is None and not job_unlimited:
        return True
    for s in selected:
        if s == "不限":
            if job_unlimited:
                return True
            continue
        if job_unlimited:
            continue
        want = year_span(s)
        if want is None:
            continue
        if job is None:
            return True
        if max(job[0], want[0]) <= min(job[1], want[1]):
            return True
    return False


# ==================== 企业规模 ====================

def scale_span(text: Optional[str]) -> Optional[list[int]]:
    if text is None:
        return None
    t = re.sub(r"\s", "", text).replace("人", "")
    if not t or "不限" in t:
        return None
    if "以上" in t:
        m = re.search(r"(\d+)", t)
        return [int(m.group(1)), 9_999_999] if m else None
    if "以下" in t or "少于" in t or "以内" in t:
        m = re.search(r"(\d+)", t)
        return [0, int(m.group(1))] if m else None
    if "大于" in t or "超过" in t:
        m = re.search(r"(\d+)", t)
        return [int(m.group(1)), 9_999_999] if m else None
    m = re.search(r"(\d+)\s*[-~至]\s*(\d+)", t)
    if m:
        a, b = int(m.group(1)), int(m.group(2))
        return [min(a, b), max(a, b)]
    return None


def match_company_size(selected: Optional[List[str]], job_scale: Optional[str]) -> bool:
    if not selected:
        return True
    job_unlimited = job_scale is not None and "不限" in job_scale
    job = None if job_unlimited else scale_span(job_scale)
    if job is None and not job_unlimited:
        return True
    for s in selected:
        if s == "不限":
            if job_unlimited:
                return True
            continue
        if job_unlimited:
            continue
        want = scale_span(s)
        if want is None:
            continue
        if job is None:
            return True
        if max(job[0], want[0]) <= min(job[1], want[1]):
            return True
    return False


# ==================== 薪资 ====================

def salary_span(text: Optional[str]) -> Optional[list[int]]:
    if text is None:
        return None
    t = re.sub(r"\s", "", text).replace("*", "")
    if not t or "面议" in t or "元/天" in t or "元/时" in t:
        return None
    core = t.split("·")[0]
    if "万" in core:
        unit = 10.0
    elif "元" in core:
        unit = 0.001
    else:
        unit = 1.0
    nums = [float(m.group(1)) for m in re.finditer(r"(\d+(?:\.\d+)?)", core)][:2]
    if not nums:
        return None
    lo = int(round(nums[0] * unit))
    hi = int(round(nums[1] * unit)) if len(nums) > 1 else lo
    if lo <= 0 and hi <= 0:
        return None
    return [min(lo, hi), max(lo, hi)]


def match_salary(want_min_k: Optional[int], want_max_k: Optional[int], job_salary_text: Optional[str]) -> bool:
    if want_min_k is None and want_max_k is None:
        return True
    min_k = want_min_k if want_min_k is not None else 0
    max_k = want_max_k if want_max_k is not None else 2**31 - 1
    job = salary_span(job_salary_text)
    if job is None:
        return True
    return job[0] <= max_k and job[1] >= min_k


def salary_skip_reason(want_min_k: Optional[int], want_max_k: Optional[int], job_salary_text: Optional[str]) -> Optional[str]:
    if match_salary(want_min_k, want_max_k, job_salary_text):
        return None
    min_k = want_min_k if want_min_k is not None else 0
    max_k = want_max_k if want_max_k is not None else 2**31 - 1
    return f"薪资【{job_salary_text}】与期望 {min_k}-{max_k}k 无交集"
