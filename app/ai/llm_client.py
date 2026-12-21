"""LLM 精排客户端（OpenAI 兼容接口，基于 LangChain ChatOpenAI）。"""
from __future__ import annotations

import json
import logging
import re
import threading
import time
from typing import Any, Dict, List, Optional

log = logging.getLogger(__name__)

_SYSTEM_PROMPT = (
    "你是求职投递匹配助手。请根据岗位 JD 与候选人简历，判断候选人与岗位的匹配程度。"
    "必须只输出一个 JSON 对象，不要输出 Markdown 代码块或额外解释。JSON 字段："
    "score（0-100 的整数，表示简历与 JD 的综合匹配度）、"
    "matchedSkills（命中的关键技能/经历字符串数组）、"
    "missingSkills（岗位要求但简历未体现的关键项字符串数组）、"
    "reasons（2-4 条匹配或不匹配理由的字符串数组）、"
    "suggestedGreeting（给招聘者的简短打招呼语，不超过 80 字，可结合岗位与简历亮点）。"
)


class LlmUnavailableError(RuntimeError):
    """LLM 未配置或调用失败。"""


class LlmJudgeClient:
    """默认基于 langchain_openai.ChatOpenAI 的客户端。"""

    def judge(self, jd_text: str, resume_text: str, matched_chunks: List[Dict[str, Any]],
              cfg: Dict[str, Any]) -> Dict[str, Any]:
        try:
            from langchain_core.messages import HumanMessage, SystemMessage  # type: ignore
            from langchain_openai import ChatOpenAI  # type: ignore
        except Exception as exc:
            raise LlmUnavailableError(f"未安装 langchain-openai：{exc}") from exc

        llm = ChatOpenAI(
            model=cfg.get("llmModel"),
            api_key=cfg.get("llmApiKey"),
            base_url=cfg.get("llmBaseUrl") or None,
            temperature=0,
            timeout=float(cfg.get("llmTimeout") or 45),
            max_retries=1,
        )
        chunk_text = "\n".join(
            f"- [{c.get('section') or '简历'}] {str(c.get('content') or '')[:500]}"
            for c in (matched_chunks or [])[:4]
        )
        user_prompt = (
            "【岗位 JD】\n" + str(jd_text or "")[:4000]
            + "\n\n【候选人简历（整体）】\n" + str(resume_text or "")[:4000]
            + "\n\n【简历中最相关的片段（BGE 召回）】\n" + (chunk_text or "无")
            + "\n\n请输出 JSON。"
        )
        try:
            resp = llm.invoke([SystemMessage(content=_SYSTEM_PROMPT), HumanMessage(content=user_prompt)])
            content = resp.content if hasattr(resp, "content") else str(resp)
        except Exception as exc:
            raise LlmUnavailableError(f"LLM 调用失败：{exc}") from exc
        return parse_llm_output(content)


def parse_llm_output(content: Any) -> Dict[str, Any]:
    """从模型输出中解析 JSON；兼容 Markdown 代码块与前后多余文本。"""
    if isinstance(content, list):
        parts = []
        for item in content:
            if isinstance(item, dict):
                parts.append(str(item.get("text") or ""))
            else:
                parts.append(str(item))
        text = "".join(parts)
    else:
        text = str(content or "")
    text = text.strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text)
        text = re.sub(r"\s*```$", "", text)
    data = None
    try:
        data = json.loads(text)
    except Exception:
        m = re.search(r"\{.*\}", text, re.S)
        if m:
            try:
                data = json.loads(m.group(0))
            except Exception:
                data = None
    if not isinstance(data, dict):
        raise LlmUnavailableError("LLM 返回内容不是合法 JSON")

    try:
        score = float(data.get("score"))
    except (TypeError, ValueError):
        raise LlmUnavailableError("LLM 返回缺少合法的 score")
    score = max(0.0, min(100.0, score))

    def _str_list(value: Any) -> List[str]:
        if value is None:
            return []
        if isinstance(value, str):
            return [value.strip()] if value.strip() else []
        if isinstance(value, (list, tuple)):
            out = []
            for item in value:
                s = str(item).strip()
                if s:
                    out.append(s)
            return out
        return [str(value)]

    return {
        "score": score,
        "matchedSkills": _str_list(data.get("matchedSkills") or data.get("matched_skills")),
        "missingSkills": _str_list(data.get("missingSkills") or data.get("missing_skills")),
        "reasons": _str_list(data.get("reasons")),
        "suggestedGreeting": str(data.get("suggestedGreeting") or data.get("suggested_greeting") or "").strip()[:300],
    }


# ---------------------------------------------------------------------------
# 默认客户端与熔断
# ---------------------------------------------------------------------------

_default_client: Any = None
_breaker_lock = threading.Lock()
_consecutive_failures = 0
_open_until = 0.0
_FAILURE_THRESHOLD = 3
_COOLDOWN_SECONDS = 60.0


def set_default_client(client: Any) -> None:
    """测试用：注入假的 LLM 客户端（传 None 恢复默认）。"""
    global _default_client, _consecutive_failures, _open_until
    with _breaker_lock:
        _default_client = client
        _consecutive_failures = 0
        _open_until = 0.0


def get_default_client() -> Any:
    global _default_client
    if _default_client is not None:
        return _default_client
    return LlmJudgeClient()


def circuit_open() -> bool:
    with _breaker_lock:
        return time.monotonic() < _open_until


def record_success() -> None:
    global _consecutive_failures, _open_until
    with _breaker_lock:
        _consecutive_failures = 0
        _open_until = 0.0


def record_failure() -> None:
    global _consecutive_failures, _open_until
    with _breaker_lock:
        _consecutive_failures += 1
        if _consecutive_failures >= _FAILURE_THRESHOLD:
            _open_until = time.monotonic() + _COOLDOWN_SECONDS
            log.warning("[AI匹配] LLM 连续失败 %d 次，暂停调用 %.0f 秒", _consecutive_failures, _COOLDOWN_SECONDS)
