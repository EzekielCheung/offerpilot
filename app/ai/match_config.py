"""AI 匹配配置读写（存入通用 config 表的 AI_MATCH_CONFIG 键）。"""
from __future__ import annotations

import json
import logging
import os
from typing import Any, Dict

from app import db

log = logging.getLogger(__name__)

CONFIG_KEY = "AI_MATCH_CONFIG"

DEFAULT_CONFIG: Dict[str, Any] = {
    "decisionMode": "ai",
    "enabled": True,
    "autoApplyScore": 75.0,
    "skipScore": 45.0,
    "bgeWeight": 0.4,
    "llmWeight": 0.6,
    "llmEnabled": False,
    "llmBaseUrl": "",
    "llmApiKey": "",
    "llmModel": "",
    "llmTimeout": 45,
    "generateGreeting": True,
    "embeddingModel": "BAAI/bge-small-zh-v1.5",
    "embeddingDevice": "cpu",
    "ocrEngine": "auto",
    "fallbackRuleEnabled": True,
    "topK": 4,
}


def _env(name: str, default: str = "") -> str:
    return (os.environ.get(name) or default).strip()


def _to_float(value: Any, default: float) -> float:
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _to_int(value: Any, default: int) -> int:
    try:
        return int(float(value))
    except (TypeError, ValueError):
        return default


def _to_bool(value: Any, default: bool) -> bool:
    if isinstance(value, bool):
        return value
    if value is None:
        return default
    return str(value).strip().lower() in ("1", "true", "yes", "on")


def _normalize(cfg: Dict[str, Any]) -> Dict[str, Any]:
    out = dict(DEFAULT_CONFIG)
    for key in DEFAULT_CONFIG:
        if key in cfg:
            out[key] = cfg[key]
    out["enabled"] = _to_bool(out.get("enabled"), True)
    # decisionMode 与 enabled 保持同步：local=本地判定模式，ai=LLM/AI 判定模式
    out["decisionMode"] = "ai" if out["enabled"] else "local"
    out["llmEnabled"] = _to_bool(out.get("llmEnabled"), False)
    out["generateGreeting"] = _to_bool(out.get("generateGreeting"), True)
    out["fallbackRuleEnabled"] = _to_bool(out.get("fallbackRuleEnabled"), True)
    out["autoApplyScore"] = max(0.0, min(100.0, _to_float(out.get("autoApplyScore"), 75.0)))
    out["skipScore"] = max(0.0, min(100.0, _to_float(out.get("skipScore"), 45.0)))
    if out["skipScore"] > out["autoApplyScore"]:
        out["skipScore"] = out["autoApplyScore"]
    out["bgeWeight"] = max(0.0, _to_float(out.get("bgeWeight"), 0.4))
    out["llmWeight"] = max(0.0, _to_float(out.get("llmWeight"), 0.6))
    if out["bgeWeight"] + out["llmWeight"] <= 0:
        out["bgeWeight"], out["llmWeight"] = 0.4, 0.6
    out["llmTimeout"] = max(5, _to_int(out.get("llmTimeout"), 45))
    out["topK"] = max(1, min(10, _to_int(out.get("topK"), 4)))
    for key in ("llmBaseUrl", "llmApiKey", "llmModel", "embeddingModel", "embeddingDevice",
                "ocrEngine", "modelDir"):
        out[key] = str(out.get(key) or "").strip()
    if not out["embeddingModel"]:
        out["embeddingModel"] = DEFAULT_CONFIG["embeddingModel"]
    if not out["embeddingDevice"]:
        out["embeddingDevice"] = DEFAULT_CONFIG["embeddingDevice"]
    if not out["ocrEngine"]:
        out["ocrEngine"] = DEFAULT_CONFIG["ocrEngine"]
    return out


def load_raw_config() -> Dict[str, Any]:
    """读取原始配置（含明文 API Key），供内部调用。"""
    cfg = dict(DEFAULT_CONFIG)
    try:
        row = db.query_one("SELECT config_value FROM config WHERE config_key=?", (CONFIG_KEY,))
        if row and row.get("config_value"):
            stored = json.loads(row["config_value"])
            if isinstance(stored, dict):
                cfg.update(stored)
    except Exception as exc:
        log.debug("读取 AI 匹配配置失败，使用默认值: %s", exc)

    # 环境变量仅作为配置缺省项补充，不覆盖页面已保存的非空设置
    env_model = _env("OFFERPILOT_AI_MODEL")
    if env_model and not str(cfg.get("embeddingModel") or "").strip():
        cfg["embeddingModel"] = env_model
    env_dir = _env("OFFERPILOT_AI_MODEL_DIR")
    if env_dir and not str(cfg.get("modelDir") or "").strip():
        cfg["modelDir"] = env_dir
    if _env("OFFERPILOT_LLM_BASE_URL") and not str(cfg.get("llmBaseUrl") or "").strip():
        cfg["llmBaseUrl"] = _env("OFFERPILOT_LLM_BASE_URL")
    if _env("OFFERPILOT_LLM_API_KEY") and not str(cfg.get("llmApiKey") or "").strip():
        cfg["llmApiKey"] = _env("OFFERPILOT_LLM_API_KEY")
    if _env("OFFERPILOT_LLM_MODEL") and not str(cfg.get("llmModel") or "").strip():
        cfg["llmModel"] = _env("OFFERPILOT_LLM_MODEL")
    return _normalize(cfg)


def mask_secret(secret: str) -> str:
    s = str(secret or "")
    if not s:
        return ""
    if len(s) <= 6:
        return "****"
    return s[:3] + "****" + s[-4:]


def public_config(cfg: Dict[str, Any] | None = None) -> Dict[str, Any]:
    """返回给前端的配置：API Key 脱敏。"""
    source = cfg if cfg is not None else load_raw_config()
    out = dict(source)
    key = out.pop("llmApiKey", "")
    out["hasApiKey"] = bool(key)
    out["llmApiKeyMasked"] = mask_secret(key)
    out["llmApiKey"] = ""
    out["llmEffectiveEnabled"] = bool(is_llm_available(source))
    return out


def is_llm_available(cfg: Dict[str, Any] | None = None) -> bool:
    c = cfg if cfg is not None else load_raw_config()
    return bool(
        c.get("llmEnabled")
        and str(c.get("llmBaseUrl") or "").strip()
        and str(c.get("llmApiKey") or "").strip()
        and str(c.get("llmModel") or "").strip()
    )


def save_config(update: Dict[str, Any]) -> Dict[str, Any]:
    """保存配置；前端留空或传回脱敏值时不覆盖原 API Key。"""
    current = load_raw_config()
    incoming = dict(update or {})
    if "llmApiKey" in incoming:
        new_key = str(incoming.get("llmApiKey") or "").strip()
        if new_key and "****" not in new_key and new_key != current.get("llmApiKey"):
            current["llmApiKey"] = new_key
    merged = dict(current)
    # 支持前端直接提交 decisionMode（local / ai），内部统一同步到 enabled。
    # decisionMode 是投递判定模式的权威字段：显式传入时忽略同请求里的 enabled，避免两个字段互相覆盖。
    mode = str(incoming.get("decisionMode") or "").strip().lower()
    has_mode = bool(mode)
    if has_mode:
        merged["enabled"] = mode not in ("local", "rule", "rules", "local_rule")
    for key, value in incoming.items():
        if key in ("llmApiKey", "decisionMode"):
            continue
        if key == "enabled" and has_mode:
            continue
        if key in DEFAULT_CONFIG:
            merged[key] = value
    normalized = _normalize(merged)
    payload = json.dumps(normalized, ensure_ascii=False, separators=(",", ":"))
    now = db.now_iso()
    existing = db.query_one("SELECT id FROM config WHERE config_key=?", (CONFIG_KEY,))
    if existing:
        db.execute("UPDATE config SET config_value=?, updated_at=? WHERE id=?",
                   (payload, now, existing["id"]))
    else:
        db.execute_insert(
            "INSERT INTO config(config_key, config_value, config_type, category, description, created_at, updated_at) "
            "VALUES(?,?,?,?,?,?,?)",
            (CONFIG_KEY, payload, "json", "ai", "AI 匹配与简历向量检索配置", now, now))
    log.info("[AI匹配] 配置已保存：enabled=%s 自动阈值=%s 待确认阈值=%s LLM=%s",
             normalized.get("enabled"), normalized.get("autoApplyScore"),
             normalized.get("skipScore"), is_llm_available(normalized))
    return normalized
