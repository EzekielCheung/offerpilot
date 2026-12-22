"""LangGraph 岗位匹配图：prepare_job -> bge_retrieve -> llm_judge(可选) -> route。

LangGraph 不可用时自动退化为顺序执行（节点逻辑完全一致）。
"""
from __future__ import annotations

import logging
from typing import Any, Dict, List, TypedDict

from app.ai import llm_client as llm_module
from app.ai import vector_store

log = logging.getLogger(__name__)


class MatchState(TypedDict, total=False):
    job: Dict[str, Any]
    jd_text: str
    config: Dict[str, Any]
    resume: Any
    chunks: List[Dict[str, Any]]
    embedder: Any
    llm_client: Any
    decision: Any
    fallback_reason: str
    reasons: List[str]
    matched_skills: List[str]
    missing_skills: List[str]
    suggested_greeting: str
    llm_used: bool
    llm_pruned: bool
    bge_score: float
    bge_percent: float
    llm_score: Any
    final_score: float
    matched_chunks: List[Dict[str, Any]]
    llm_error: str


def _weights(cfg: Dict[str, Any]) -> tuple:
    """读取 BGE / LLM 权重；都 <=0 时与路由节点一致回落到 0.4 / 0.6。"""
    wb = float(cfg.get("bgeWeight") or 0.0)
    wl = float(cfg.get("llmWeight") or 0.0)
    if wb + wl <= 0:
        return 0.4, 0.6
    return wb, wl


def _llm_upper_bound(cfg: Dict[str, Any], bge_percent: float) -> float:
    """LLM 给满分 100 时的综合分理论上限（用于无损剪枝）。"""
    wb, wl = _weights(cfg)
    return (wb * bge_percent + wl * 100.0) / (wb + wl)


def _init_state(state: Dict[str, Any]) -> Dict[str, Any]:
    s = dict(state or {})
    s.setdefault("decision", None)
    s.setdefault("fallback_reason", "")
    s.setdefault("reasons", [])
    s.setdefault("matched_skills", [])
    s.setdefault("missing_skills", [])
    s.setdefault("suggested_greeting", "")
    s.setdefault("llm_used", False)
    s.setdefault("llm_pruned", False)
    s.setdefault("bge_score", 0.0)
    s.setdefault("bge_percent", 0.0)
    s.setdefault("llm_score", None)
    s.setdefault("final_score", 0.0)
    s.setdefault("matched_chunks", [])
    s.setdefault("llm_error", "")
    return s


def node_prepare_job(state: Dict[str, Any]) -> Dict[str, Any]:
    s = _init_state(state)
    cfg = s.get("config") or {}
    jd_text = str(s.get("jd_text") or "").strip()
    resume = s.get("resume") or {}
    chunks = s.get("chunks") or []
    if not cfg.get("enabled", True):
        s["decision"] = "fallback"
        s["fallback_reason"] = "AI匹配已关闭"
        return s
    if not jd_text:
        s["decision"] = "pending"
        s["fallback_reason"] = "缺少岗位JD描述"
        s["reasons"] = ["岗位缺少JD描述，无法进行语义匹配，已放入待投递区人工确认"]
        return s
    if not resume or not chunks:
        s["decision"] = "fallback"
        s["fallback_reason"] = "未配置可用简历或简历尚未解析完成"
        return s
    return s


def after_prepare(state: Dict[str, Any]) -> str:
    return "end" if state.get("decision") else "bge"


def node_bge_retrieve(state: Dict[str, Any]) -> Dict[str, Any]:
    s = _init_state(state)
    embedder = s.get("embedder")
    cfg = s.get("config") or {}
    chunks = s.get("chunks") or []
    jd_text = str(s.get("jd_text") or "")
    if embedder is None:
        s["decision"] = "fallback"
        s["fallback_reason"] = "BGE 向量服务不可用"
        return s
    try:
        vectors = embedder.encode([jd_text])
        if not vectors:
            raise RuntimeError("向量结果为空")
        query_vec = vectors[0]
    except Exception as exc:
        log.warning("[AI匹配] BGE 向量化失败，降级本地规则：%s", exc)
        s["decision"] = "fallback"
        s["fallback_reason"] = f"BGE 向量化失败：{exc}"
        return s

    results = vector_store.search_chunks(query_vec, chunks, top_k=int(cfg.get("topK") or 4))
    if not results:
        s["decision"] = "fallback"
        s["fallback_reason"] = "简历片段缺少向量数据"
        return s
    raw = vector_store.aggregate_bge_score(results)
    percent = vector_store.calibrate_bge_percent(raw)
    s["bge_score"] = round(raw, 4)
    s["bge_percent"] = round(percent, 2)
    s["final_score"] = round(percent, 2)
    s["matched_chunks"] = [
        {
            "chunkIndex": r.get("chunkIndex"),
            "section": r.get("section"),
            "score": r.get("score"),
            "snippet": str(r.get("content") or "")[:300],
        }
        for r in results[:3]
    ]
    s["reasons"] = [f"BGE 向量相似度 {percent:.1f} 分（原始余弦 {raw:.3f}）"]
    # LLM 无损剪枝：即使 LLM 给满分 100，综合分也低于跳过阈值 -> 调用 LLM 不可能改变结论
    s["llm_pruned"] = False
    if cfg.get("llmEnabled") and s.get("llm_client") is not None:
        skip_threshold = float(cfg.get("skipScore") or 45.0)
        if _llm_upper_bound(cfg, percent) < skip_threshold:
            s["llm_pruned"] = True
    return s


def after_bge(state: Dict[str, Any]) -> str:
    if state.get("decision"):
        return "end"
    cfg = state.get("config") or {}
    client = state.get("llm_client")
    if cfg.get("llmEnabled") and client is not None and not state.get("llm_pruned"):
        return "llm"
    return "route"


def node_llm_judge(state: Dict[str, Any]) -> Dict[str, Any]:
    s = _init_state(state)
    cfg = s.get("config") or {}
    client = s.get("llm_client")
    resume = s.get("resume") or {}
    llm_expected = bool(cfg.get("llmEnabled"))
    if llm_expected and llm_module.circuit_open():
        s["decision"] = "fallback"
        s["fallback_reason"] = "LLM 连续失败熔断中"
        s["llm_error"] = s["fallback_reason"]
        return s
    if client is None:
        if llm_expected:
            s["decision"] = "fallback"
            s["fallback_reason"] = "LLM 客户端不可用"
            s["llm_error"] = s["fallback_reason"]
        return s
    try:
        result = client.judge(
            str(s.get("jd_text") or ""),
            str(resume.get("raw_text") or ""),
            s.get("matched_chunks") or [],
            cfg,
        )
        if not isinstance(result, dict):
            raise RuntimeError("LLM 返回结构不正确")
        score = float(result.get("score"))
        score = max(0.0, min(100.0, score))
        s["llm_score"] = round(score, 2)
        s["llm_used"] = True
        s["matched_skills"] = list(result.get("matchedSkills") or [])
        s["missing_skills"] = list(result.get("missingSkills") or [])
        s["suggested_greeting"] = str(result.get("suggestedGreeting") or "")
        llm_reasons = list(result.get("reasons") or [])
        s["reasons"] = list(s.get("reasons") or []) + llm_reasons
        if cfg.get("generateGreeting") is False:
            s["suggested_greeting"] = ""
        llm_module.record_success()
    except Exception as exc:
        log.warning("[AI匹配] LLM 精排失败，降级本地规则：%s", exc)
        llm_module.record_failure()
        s["llm_error"] = str(exc)
        if llm_expected:
            s["decision"] = "fallback"
            s["fallback_reason"] = f"LLM 调用失败：{exc}"
    return s


def node_route(state: Dict[str, Any]) -> Dict[str, Any]:
    s = _init_state(state)
    if s.get("decision"):
        return s
    cfg = s.get("config") or {}
    bge_percent = float(s.get("bge_percent") or 0.0)
    if s.get("llm_pruned"):
        # 理论上限都低于跳过阈值：直接判 skip，不调用 LLM
        skip_threshold = float(cfg.get("skipScore") or 45.0)
        upper = max(0.0, min(100.0, _llm_upper_bound(cfg, bge_percent)))
        s["final_score"] = round(upper, 2)
        s["decision"] = "skip"
        s.setdefault("reasons", []).append(
            f"BGE 相似度 {bge_percent:.1f} 分过低，即使 LLM 满分综合分也仅 {upper:.1f}，"
            f"低于跳过阈值 {skip_threshold:.0f}，已跳过 LLM 精排"
        )
        return s
    if s.get("llm_used") and s.get("llm_score") is not None:
        wb, wl = _weights(cfg)
        final = (wb * bge_percent + wl * float(s.get("llm_score"))) / (wb + wl)
    else:
        final = bge_percent
    final = max(0.0, min(100.0, final))
    s["final_score"] = round(final, 2)
    auto_threshold = float(cfg.get("autoApplyScore") or 75.0)
    skip_threshold = float(cfg.get("skipScore") or 45.0)
    if final >= auto_threshold:
        s["decision"] = "auto_apply"
    elif final >= skip_threshold:
        s["decision"] = "pending"
    else:
        s["decision"] = "skip"
        s.setdefault("reasons", []).append(f"综合匹配分 {final:.1f} 低于跳过阈值 {skip_threshold:.0f}")
    return s


def _run_sequential(state: Dict[str, Any]) -> Dict[str, Any]:
    s = node_prepare_job(state)
    if not s.get("decision"):
        s = node_bge_retrieve(s)
    if not s.get("decision") and after_bge(s) == "llm":
        s = node_llm_judge(s)
    if not s.get("decision"):
        s = node_route(s)
    return s


def run_match(state: Dict[str, Any]) -> Dict[str, Any]:
    """执行匹配图并返回完整 state。"""
    try:
        from langgraph.graph import END, START, StateGraph  # type: ignore
        graph = StateGraph(MatchState)
        graph.add_node("prepare_job", node_prepare_job)
        graph.add_node("bge_retrieve", node_bge_retrieve)
        graph.add_node("llm_judge", node_llm_judge)
        graph.add_node("route", node_route)
        graph.add_edge(START, "prepare_job")
        graph.add_conditional_edges("prepare_job", after_prepare, {"bge": "bge_retrieve", "end": END})
        graph.add_conditional_edges("bge_retrieve", after_bge, {"llm": "llm_judge", "route": "route", "end": END})
        graph.add_edge("llm_judge", "route")
        graph.add_edge("route", END)
        compiled = graph.compile()
        result = compiled.invoke(_init_state(state))
        return dict(result)
    except Exception as exc:
        log.debug("LangGraph 执行失败，改用顺序节点：%s", exc)
        return _run_sequential(state)
