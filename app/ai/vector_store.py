"""简历片段向量的序列化与余弦检索。"""
from __future__ import annotations

import array
import math
from typing import Any, Dict, List, Sequence


def serialize_vector(vec: Sequence[float]) -> bytes:
    return array.array("f", [float(x) for x in vec]).tobytes()


def deserialize_vector(blob: Any) -> List[float]:
    if blob is None:
        return []
    if isinstance(blob, memoryview):
        blob = blob.tobytes()
    if isinstance(blob, (bytes, bytearray)):
        arr = array.array("f")
        try:
            arr.frombytes(bytes(blob))
        except Exception:
            return []
        return [float(x) for x in arr]
    if isinstance(blob, list):
        return [float(x) for x in blob]
    return []


def cosine_similarity(a: Sequence[float], b: Sequence[float]) -> float:
    if not a or not b or len(a) != len(b):
        return 0.0
    dot = 0.0
    na = 0.0
    nb = 0.0
    for x, y in zip(a, b):
        fx = float(x)
        fy = float(y)
        dot += fx * fy
        na += fx * fx
        nb += fy * fy
    if na <= 0.0 or nb <= 0.0:
        return 0.0
    return max(-1.0, min(1.0, dot / math.sqrt(na * nb)))


def search_chunks(query_vec: Sequence[float], chunks: List[Dict[str, Any]], top_k: int = 4) -> List[Dict[str, Any]]:
    """在简历片段中检索与 JD 最相关的 top_k 片段。"""
    scored: List[Dict[str, Any]] = []
    for chunk in chunks or []:
        vec = chunk.get("embedding_vec")
        if vec is None:
            vec = deserialize_vector(chunk.get("embedding"))
        if not vec:
            continue
        sim = cosine_similarity(query_vec, vec)
        scored.append({
            "chunkIndex": chunk.get("chunk_index", chunk.get("chunkIndex")),
            "section": chunk.get("section") or "",
            "content": chunk.get("content") or "",
            "score": round(sim, 6),
        })
    scored.sort(key=lambda x: x["score"], reverse=True)
    return scored[: max(1, int(top_k or 4))]


def aggregate_bge_score(results: List[Dict[str, Any]]) -> float:
    """把 top-k 片段相似度聚合为 0-1 的原始 BGE 分数。"""
    if not results:
        return 0.0
    scores = [float(r.get("score") or 0.0) for r in results]
    best = scores[0]
    mean_top = sum(scores) / len(scores)
    raw = 0.55 * best + 0.45 * mean_top
    return max(0.0, min(1.0, raw))


def calibrate_bge_percent(raw_score: float) -> float:
    """把 BGE 余弦相似度校准到 0-100，便于设置直观阈值。

    中文 JD 与简历片段的无关相似度通常在 0.25-0.40，相关片段约在 0.55-0.80。
    这里把 0.25 映射到 0 分、0.80 映射到 100 分，越界截断。
    """
    percent = (float(raw_score) - 0.25) / 0.55 * 100.0
    return max(0.0, min(100.0, percent))
