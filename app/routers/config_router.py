"""配置控制器（对应原 ConfigController）。"""
from __future__ import annotations

import logging
from typing import Any, Dict

from fastapi import APIRouter, Body
from fastapi.responses import JSONResponse

from app import deps
from app.routers.common import now_ms

log = logging.getLogger(__name__)
router = APIRouter(prefix="/api/config", tags=["config"])


@router.get("")
def get_all_configs():
    try:
        configs = deps.get_config_service().get_all_configs_as_map()
        return {"success": True, "data": configs, "message": "获取配置成功"}
    except Exception as exc:
        log.error("获取配置失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"获取配置失败: {exc}"})


@router.get("/risk")
def get_risk_config():
    try:
        return {"success": True, "data": deps.get_risk_config().current_values(),
                "message": "下一轮投递自动生效；修改用 PUT /api/config"}
    except Exception as exc:
        return JSONResponse(status_code=500, content={"success": False, "message": f"获取风控配置失败: {exc}"})


@router.get("/health")
def config_health():
    return {"success": True, "service": "ConfigController", "status": "healthy", "timestamp": now_ms()}


@router.get("/{key}")
def get_config_by_key(key: str):
    try:
        config = deps.get_config_service().get_config_by_key(key)
        if config is not None:
            # 对齐 MyBatis 实体序列化（camelCase 字段）
            data = {
                "id": config.get("id"),
                "configKey": config.get("config_key"),
                "configValue": config.get("config_value"),
                "configType": config.get("config_type"),
                "category": config.get("category"),
                "description": config.get("description"),
                "createdAt": config.get("created_at"),
                "updatedAt": config.get("updated_at"),
            }
            return {"success": True, "data": data, "message": "获取配置成功"}
        return JSONResponse(status_code=404, content={"success": False, "message": "配置不存在"})
    except Exception as exc:
        log.error("获取配置失败: %s", key, exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"获取配置失败: {exc}"})


@router.post("")
def batch_update_configs(config_map: Dict[str, str] = Body(default_factory=dict)):
    try:
        if not config_map:
            return JSONResponse(status_code=400, content={"success": False, "message": "配置数据不能为空"})
        update_count = deps.get_config_service().batch_update_configs(config_map)
        log.info("批量更新配置成功，共更新 %d 项", update_count)
        return {"success": True, "message": "配置更新成功", "updateCount": update_count}
    except Exception as exc:
        log.error("批量更新配置失败", exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"配置更新失败: {exc}"})


@router.put("/{key}")
def update_config(key: str, request_body: Dict[str, Any] = Body(default_factory=dict)):
    try:
        value = request_body.get("value")
        if value is None:
            return JSONResponse(status_code=400, content={"success": False, "message": "配置值不能为空"})
        ok = deps.get_config_service().update_config(key, str(value))
        if ok:
            return {"success": True, "message": "配置更新成功"}
        return JSONResponse(status_code=400, content={"success": False, "message": "配置更新失败，配置键可能不存在"})
    except Exception as exc:
        log.error("更新配置失败: %s", key, exc_info=True)
        return JSONResponse(status_code=500, content={"success": False, "message": f"配置更新失败: {exc}"})
