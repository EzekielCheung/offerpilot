"""岗位相关性闸门（对应原 JobRelevance）。"""
from __future__ import annotations

import re
from typing import List, Optional

_JD_CONFIRM_TITLE = ["python", "开发工程师", "智能化工程师", "算法工程师", "技术专员"]

_NON_PYTHON_LANG = [
    "java", "golang", "go开发", "c++", "c#", ".net", "php", "ruby", "rust",
    "scala", "kotlin", "swift", "ios", "android", "鸿蒙", "flutter", "vue",
    "前端", "嵌入式", "qt", "plc",
]

_JD_CONFIRM_EXCLUDE_TITLE = [
    "安卓", "后端", "服务端", "web", "前端", "小程序", "客户端", "桌面",
    "信创",
    "运维", "devops", "数据", "测试", "实施", "技术支持", "售后", "售前",
    "catia", "nc", "erp", "eap", "wms", "plm", "pdm", "mes", "sap", "oa",
    "视觉", "图像", "智驾", "自动驾驶", "机器人",
    "嵌入式", "单片机", "mcu", "驱动", "硬件",
]

_STRONG_AI = [
    "大模型", "llm", "大语言", "agent", "智能体", "rag", "检索增强",
    "知识库", "向量", "微调", "提示词", "prompt", "多模态", "生成式",
    "aigc", "人工智能", "ai应用", "ai开发", "ai工程师", "ai engineer",
    "llmops", "mcp", "langchain", "dify",
]


def _normalize(text: str) -> str:
    return re.sub(r"[\s\u00A0\u3000]+", "", text.lower())


def _contains_any(text: str, words: List[str]) -> bool:
    return any(w in text for w in words)


def _is_ascii_token(word: str) -> bool:
    return all(("a" <= c <= "z") or ("0" <= c <= "9") for c in word)


def _is_ascii_letter(c: str) -> bool:
    return "a" <= c <= "z"


def _contains_any_token(text: str, words: List[str]) -> bool:
    for w in words:
        if not w:
            continue
        if not _is_ascii_token(w):
            if w in text:
                return True
            continue
        start = 0
        while True:
            idx = text.find(w, start)
            if idx < 0:
                break
            end = idx + len(w)
            left_ok = idx == 0 or not _is_ascii_letter(text[idx - 1])
            right_ok = end >= len(text) or not _is_ascii_letter(text[end])
            if left_ok and right_ok:
                return True
            start = idx + 1
    return False


def direction_skip_reason(job_title: Optional[str], directions: Optional[List[str]]) -> Optional[str]:
    if not directions:
        return None
    if not job_title or not job_title.strip():
        return None
    t = job_title.lower()
    for d in directions:
        if d and d.strip() and d.strip().lower() in t:
            return None
    return "岗位标题未命中投递方向"


def needs_ai_context(job_title: Optional[str]) -> bool:
    if not job_title or not job_title.strip():
        return False
    t = _normalize(job_title)
    if _contains_any(t, _NON_PYTHON_LANG):
        return False
    if _contains_any_token(t, _JD_CONFIRM_EXCLUDE_TITLE):
        return False
    return _contains_any(t, _JD_CONFIRM_TITLE)


def jd_has_ai_signal(jd_text: Optional[str]) -> bool:
    if not jd_text or not jd_text.strip():
        return False
    return _contains_any(_normalize(jd_text), _STRONG_AI)


def should_exempt_for_jd_confirm(skip_reason: Optional[str]) -> bool:
    if skip_reason is None:
        return False
    return skip_reason in (
        "岗位标题未命中大模型/Agent 技术方向",
        "岗位标题未命中投递方向",
        "岗位方向无关【专员】",
    )
