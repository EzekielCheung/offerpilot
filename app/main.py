"""FastAPI 应用入口。

承载原 Spring Boot 后端的全部 REST / SSE 接口，并托管前端静态产物（static/）。
"""
from __future__ import annotations

import logging
import os
import threading
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse

from app import bootstrap, config, db, deps
from app.logging_setup import setup_logging
from app.routers import (
    accounts, ai, blacklist, boss, boss_config, config_router, cookie, health,
    jobs, liepin, local_filter, pending, playwright, resume, stats, zhilian,
)

log = logging.getLogger(__name__)

_stop_event = threading.Event()
_scheduler_thread = None


@asynccontextmanager
async def lifespan(app: FastAPI):
    global _scheduler_thread
    setup_logging()
    log.info("========================================")
    log.info("  OfferPilot 职航启动中")
    log.info("========================================")
    skip_bootstrap = os.environ.get("OFFERPILOT_SKIP_BOOTSTRAP") == "1"
    if not skip_bootstrap:
        db.prepare_database()
        bootstrap.initialize_services()
    _stop_event.clear()
    _scheduler_thread = bootstrap.start_scheduler(_stop_event)
    if not skip_bootstrap:
        bootstrap.start_browser_initialization()
    log.info("OfferPilot 已启动：http://localhost:%d/boss", config.PORT)
    try:
        yield
    finally:
        _stop_event.set()
        try:
            deps.get_playwright_manager().destroy()
        except Exception as exc:
            log.debug("关闭 PlaywrightManager 异常: %s", exc)
        log.info("OfferPilot 已停止")


def create_app() -> FastAPI:
    app = FastAPI(title="OfferPilot 职航", version=config.APP_VERSION, lifespan=lifespan)

    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_credentials=False,
        allow_methods=["*"],
        allow_headers=["*"],
    )

    # 注意注册顺序：/api/config/risk 等在 config_router 内部已按正确顺序声明
    app.include_router(health.router)
    app.include_router(config_router.router)
    app.include_router(accounts.router)
    app.include_router(blacklist.router)
    app.include_router(boss_config.router)
    app.include_router(boss.router)
    app.include_router(liepin.router)
    app.include_router(zhilian.router)
    app.include_router(local_filter.router)
    app.include_router(resume.router)
    app.include_router(ai.router)
    app.include_router(pending.router)
    app.include_router(cookie.router)
    app.include_router(jobs.router)
    app.include_router(playwright.router)
    app.include_router(stats.router)

    @app.get("/{full_path:path}", include_in_schema=False)
    async def serve_static(full_path: str):
        if full_path.startswith("api/") or full_path.startswith("actuator/"):
            raise HTTPException(status_code=404, detail="Not Found")
        base = config.STATIC_DIR.resolve()
        if not base.is_dir():
            return JSONResponse(status_code=404, content={"message": "未找到静态资源目录（static/）"})

        def safe(rel: str):
            if not rel:
                return None
            candidate = (base / rel).resolve()
            try:
                candidate.relative_to(base)
            except ValueError:
                return None
            return candidate

        if not full_path:
            index = base / "index.html"
            if index.is_file():
                return FileResponse(index)
            return JSONResponse(status_code=404, content={"message": "index.html 不存在"})

        candidate = safe(full_path)
        if candidate is not None and candidate.is_file():
            return FileResponse(candidate)
        # Next.js 静态导出：无后缀路径优先匹配同名 .html / .txt，再兜底 index.html
        if "." not in Path(full_path).name:
            for suffix in (".html", ".txt"):
                c = safe(full_path + suffix)
                if c is not None and c.is_file():
                    return FileResponse(c)
            index = base / "index.html"
            if index.is_file():
                return FileResponse(index)
        raise HTTPException(status_code=404, detail="Not Found")

    return app


app = create_app()
