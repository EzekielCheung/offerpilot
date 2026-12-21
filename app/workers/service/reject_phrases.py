"""HR 回复拒绝判定规则（对应原 RejectPhrases）。"""
from __future__ import annotations

import re
from typing import Optional

_REJECT_TOKENS = [
    "不适合", "不合适", "不太适合", "不匹配", "不太匹配",
    "暂不考虑", "不考虑", "没有合适", "无合适",
    "已招满", "招满", "已招到", "已找到", "名额已满", "职位已关闭",
    "婉拒", "无法满足", "不通过", "未通过", "已结束", "沟通结束",
    "抱歉", "很遗憾", "遗憾",
    "感谢您的关注", "感谢你的关注", "感谢关注", "感谢您的投递", "感谢你的投递",
    "祝你在", "祝您求职", "祝你求职", "祝早日", "祝你早日",
    "再接再厉", "希望下次", "后续有机会",
]

_SYSTEM_MESSAGE_TOKENS = [
    "请登录", "APP查看", "app查看", "此消息查看", "不支持此消息",
    "消息内容", "登录后查看", "前往APP", "前往App",
]

_PLACEHOLDER_TOKENS = [
    "已发送附件简历", "已发送简历", "已投递",
    "这是我的简历", "向对方发送了简历",
]

_NOT_REJECT_TOKENS = [
    "不是", "不生", "不知道", "不过", "不确定", "不介意", "不用", "不需要",
]

_PREFIX_RE = re.compile(r"^\s*\[(已读|未读|送达|已送达)\]\s*")


def is_rejection(message: Optional[str]) -> bool:
    if message is None:
        return False
    text = message.strip()
    if not text:
        return False
    text = _PREFIX_RE.sub("", text).strip()
    if not text:
        return False
    for sys_token in _SYSTEM_MESSAGE_TOKENS:
        if sys_token in text:
            return False
    for ph in _PLACEHOLDER_TOKENS:
        if ph in text:
            return False
    for negative in _NOT_REJECT_TOKENS:
        if negative in text:
            return False
    for token in _REJECT_TOKENS:
        if token in text:
            return True
    return False


def is_usable_company_name(company_name: Optional[str]) -> bool:
    if company_name is None:
        return False
    name = company_name.strip()
    if len(name) < 2:
        return False
    return bool(re.search(r"[\u4e00-\u9fff]{2,}|[a-zA-Z]{4,}", name))


def clean_company_name(raw: Optional[str]) -> Optional[str]:
    if raw is None:
        return None
    name = re.sub(r"\.{2,}", "", raw).replace("…", "")
    name = re.sub(r"\s+", " ", name).strip()
    return name or None
