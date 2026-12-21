"""仪表盘统计接口（对应原 StatsController）。"""
from __future__ import annotations

from fastapi import APIRouter

from app import deps

router = APIRouter(prefix="/api/stats", tags=["stats"])


@router.get("/overview")
def overview():
    return deps.get_delivery_stats_service().overview()
