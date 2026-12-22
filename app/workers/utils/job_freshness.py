"""岗位发布时间 / 刷新时间解析与新鲜度判断。

站点搜索页没有"最新发布"排序选项，这里在本地解析列表/详情里已有的时间文案，
用于过滤长期未刷新的岗位，作为新鲜度的替代方案。
解析失败一律返回 None 并放行，避免误杀。
"""
from __future__ import annotations

import re
from datetime import datetime, timedelta
from typing import Optional


def parse_publish_time(text) -> Optional[datetime]:
    """解析岗位发布时间/刷新时间文案，返回 datetime；无法识别返回 None。"""
    if text is None:
        return None
    # 数字时间戳（秒或毫秒）
    if isinstance(text, (int, float)):
        ts = float(text)
        if ts > 1_000_000_000_000:
            ts /= 1000.0
        if ts <= 0:
            return None
        try:
            return datetime.fromtimestamp(ts)
        except Exception:
            return None
    s = str(text).strip()
    if not s:
        return None
    now = datetime.now()

    # 纯数字时间戳字符串
    if re.fullmatch(r"\d{10}(?:\d{3})?", s):
        ts = float(s)
        if ts > 1_000_000_000_000:
            ts /= 1000.0
        try:
            return datetime.fromtimestamp(ts)
        except Exception:
            return None

    # 相对日期
    if "刚刚" in s or "今天" in s or "今日" in s:
        return now
    if "昨天" in s or "昨日" in s:
        return now - timedelta(days=1)
    if "前天" in s:
        return now - timedelta(days=2)
    m = re.search(r"(\d+)\s*分钟前", s)
    if m:
        return now - timedelta(minutes=int(m.group(1)))
    m = re.search(r"(\d+)\s*小时前", s)
    if m:
        return now - timedelta(hours=int(m.group(1)))
    m = re.search(r"(\d+)\s*天前", s)
    if m:
        return now - timedelta(days=int(m.group(1)))
    m = re.search(r"(\d+)\s*周前", s)
    if m:
        return now - timedelta(weeks=int(m.group(1)))
    m = re.search(r"(\d+)\s*个?月前", s)
    if m:
        return now - timedelta(days=30 * int(m.group(1)))

    # 绝对日期：YYYY-MM-DD / YYYY/M/D / YYYY年M月D日
    m = re.search(r"(\d{4})\s*[-/年.]\s*(\d{1,2})\s*[-/月.]\s*(\d{1,2})\s*日?", s)
    if m:
        try:
            return datetime(int(m.group(1)), int(m.group(2)), int(m.group(3)))
        except ValueError:
            return None

    # 无年份：M月D日（只在出现"月/日/更新"时匹配，避免误把薪资等数字当日期）
    if "月" in s or "日" in s or "更新" in s:
        m = re.search(r"(?<!\d)(\d{1,2})\s*月\s*(\d{1,2})\s*日?", s)
        if m:
            try:
                dt = datetime(now.year, int(m.group(1)), int(m.group(2)))
            except ValueError:
                return None
            if dt > now + timedelta(days=1):
                try:
                    dt = dt.replace(year=now.year - 1)
                except ValueError:
                    return None
            return dt
    return None


def age_days(text, now: Optional[datetime] = None) -> Optional[float]:
    """返回距离发布/刷新已过去的天数；解析失败返回 None。"""
    dt = parse_publish_time(text)
    if dt is None:
        return None
    base = now or datetime.now()
    return max(0.0, (base - dt).total_seconds() / 86400.0)


def is_stale(text, max_age_days: Optional[float], now: Optional[datetime] = None) -> bool:
    """发布时间超过 max_age_days 天返回 True；未配置阈值或解析失败返回 False（放行）。"""
    if max_age_days is None or max_age_days <= 0:
        return False
    days = age_days(text, now)
    if days is None:
        return False
    return days > float(max_age_days)
