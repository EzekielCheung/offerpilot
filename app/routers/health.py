"""健康检查接口（对应原 HealthController）。"""
from __future__ import annotations

from fastapi import APIRouter

from app.routers.common import now_ms

router = APIRouter(tags=["health"])


@router.get("/api/health")
def health():
    return {"status": "UP", "timestamp": now_ms(), "service": "OfferPilot"}


@router.get("/actuator/health")
def actuator_health():
    return {"status": "UP"}
