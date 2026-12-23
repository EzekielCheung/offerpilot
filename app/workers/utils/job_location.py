"""岗位地域白名单匹配（三平台共用）。

站点搜索结果（尤其是 Boss 的推荐岗）可能混入非搜索城市的岗位。配置了期望城市后，
这里按城市名做硬校验，校验不通过的岗位直接跳过，不进入 AI 评分/待投递区。

匹配规则：
- 城市级词（北京、石家庄等）：要求命中岗位城市字段或地域文本按分隔符切分后的整词，
  避免「鞍山」误命中「马鞍山」这类子串问题；允许「市」后缀差异。
- 区县级词（容城县、朝阳区等）：要求出现在岗位地域全文（含详细地址）中。
- 未配置城市（None/空）视为不限，直接放行。
- 岗位地域完全缺失时不放行（无法确认在期望城市，宁可少投不误投）。
"""
from __future__ import annotations

import re
from typing import List, Optional, Sequence

_LOCATION_SPLIT_RE = re.compile(r"[\s,，、·•\-—_/|\\]+")
_DISTRICT_SUFFIXES = ("区", "县", "旗", "镇", "乡", "街道")


def _clean(value: object) -> str:
    return str(value).strip() if value is not None else ""


def _strip_city_suffix(name: str) -> str:
    if len(name) > 2 and name.endswith("市"):
        return name[:-1]
    return name


def _segments(text: str) -> List[str]:
    return [seg for seg in _LOCATION_SPLIT_RE.split(text or "") if seg]


def _is_district(token: str) -> bool:
    return token.endswith(_DISTRICT_SUFFIXES)


def _match_token(token: str, job_city: str, full_text: str) -> bool:
    if _is_district(token):
        # 区县级：优先全文包含（如「容城县」），
        # 站点有时只写简称（如「容城」），退化为按分隔符切分后的整词匹配
        if token in full_text:
            return True
        stem = token[:-1]
        return len(stem) >= 2 and stem in _segments(full_text)
    core = _strip_city_suffix(token)
    if job_city and _strip_city_suffix(job_city) == core:
        return True
    return any(_strip_city_suffix(seg) == core for seg in _segments(full_text))


def match_location(
    selected: Optional[Sequence[str]],
    job_city: Optional[str] = None,
    job_area: Optional[str] = None,
) -> bool:
    """岗位地域是否命中期望城市（白名单）。

    :param selected: 期望城市/区县名称列表；为空表示不限，直接放行
    :param job_city: 岗位城市字段（Boss 的 locationName 等）
    :param job_area: 岗位地域全文（可含详细地址）
    """
    tokens = [_clean(t) for t in (selected or []) if _clean(t)]
    if not tokens:
        return True
    city_text = _clean(job_city)
    area_text = _clean(job_area)
    full_text = " ".join(p for p in (area_text, city_text) if p) if area_text else city_text
    if not full_text:
        return False
    return any(_match_token(token, city_text, full_text) for token in tokens)


def skip_reason(
    selected: Optional[Sequence[str]],
    job_city: Optional[str] = None,
    job_area: Optional[str] = None,
) -> Optional[str]:
    """返回不通过原因；None 表示通过（或未配置白名单）。"""
    if match_location(selected, job_city, job_area):
        return None
    allowed = [_clean(t) for t in (selected or []) if _clean(t)]
    shown_parts: List[str] = []
    for part in (_clean(job_city), _clean(job_area)):
        if part and part not in shown_parts:
            shown_parts.append(part)
    shown = " ".join(shown_parts) or "未知"
    return f"地域【{shown}】不在期望城市{allowed}"
