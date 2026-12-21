"""AI 匹配配置与状态接口。"""
from __future__ import annotations

import logging
from typing import Any, Dict

from fastapi import APIRouter, Body
from fastapi.responses import JSONResponse

from app import deps
from app.ai import embedding_service, llm_client, match_config, resume_parser

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/ai", tags=["ai"])


@router.get("/options")
def get_ai_options():
    """读取本机可用的 BGE 模型与 OCR 引擎，供前端下拉选择。"""
    cfg = match_config.load_raw_config()
    try:
        from app import config as app_config
        model_dir = str(app_config.AI_MODEL_DIR)
        model_dir_exists = app_config.AI_MODEL_DIR.is_dir()
    except Exception:
        model_dir, model_dir_exists = "", False
    return {
        "embeddingModels": embedding_service.list_embedding_models(cfg.get("embeddingModel")),
        "ocrEngines": resume_parser.list_ocr_engines(cfg.get("ocrEngine")),
        "modelDir": model_dir,
        "modelDirExists": model_dir_exists,
    }


@router.get("/config")
def get_ai_config():
    return match_config.public_config()


@router.put("/config")
def update_ai_config(body: Dict[str, Any] = Body(default_factory=dict)):
    try:
        saved = match_config.save_config(body or {})
        return {"success": True, "message": "AI 匹配配置已保存", "config": match_config.public_config(saved)}
    except Exception as exc:
        log.warning("保存 AI 配置失败：%s", exc)
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})


@router.get("/status")
def get_ai_status():
    cfg = match_config.load_raw_config()
    resume_svc = deps.get_resume_service()
    active = resume_svc.get_active()
    embedder = embedding_service.get_embedding_service()
    chunks = 0
    embedded = 0
    if active:
        chunks = int(active.get("chunkCount") or 0)
        embedded = int(active.get("embeddedChunkCount") or 0)
    return {
        "enabled": bool(cfg.get("enabled")),
        "aiReady": deps.get_job_match_service().is_ready(),
        "embeddingAvailable": embedder.is_available(),
        "embeddingModel": cfg.get("embeddingModel"),
        "embeddingDevice": cfg.get("embeddingDevice"),
        "llmConfigured": match_config.is_llm_available(cfg),
        "llmCircuitOpen": llm_client.circuit_open(),
        "activeResume": {
            "id": (active or {}).get("id"),
            "fileName": (active or {}).get("fileName"),
            "status": (active or {}).get("status"),
            "chunkCount": chunks,
            "embeddedChunkCount": embedded,
        } if active else None,
        "autoApplyScore": cfg.get("autoApplyScore"),
        "skipScore": cfg.get("skipScore"),
    }


@router.post("/test-embedding")
def test_embedding():
    try:
        vec = embedding_service.get_embedding_service().encode(["OfferPilot BGE 向量测试"])[0]
        return {"success": True, "dimension": len(vec), "message": f"BGE 向量化成功，维度 {len(vec)}"}
    except Exception as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})


@router.post("/test-llm")
def test_llm(body: Dict[str, Any] = Body(default_factory=dict)):
    cfg = match_config.load_raw_config()
    # 允许用页面上尚未保存的临时值测试连接
    for key in ("llmBaseUrl", "llmModel", "llmTimeout"):
        if body and body.get(key) is not None and str(body.get(key)).strip():
            cfg[key] = body.get(key)
    if body and str(body.get("llmApiKey") or "").strip() and "****" not in str(body.get("llmApiKey")):
        cfg["llmApiKey"] = str(body.get("llmApiKey")).strip()
    cfg["llmEnabled"] = True
    if not match_config.is_llm_available(cfg):
        return JSONResponse(status_code=400, content={
            "success": False, "message": "请先填写 LLM Base URL、API Key 与模型名称"})
    try:
        result = llm_client.get_default_client().judge(
            "岗位：Python 后端开发，要求熟悉 FastAPI 与大模型应用。",
            "候选人：3 年 Python 开发经验，熟悉 FastAPI、RAG 与大模型应用。",
            [], cfg)
        return {"success": True, "message": "LLM 连接测试成功", "result": result}
    except Exception as exc:
        return JSONResponse(status_code=400, content={"success": False, "message": str(exc)})
