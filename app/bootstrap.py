"""启动引导：建表/迁移/默认配置初始化/后台调度线程。"""

from __future__ import annotations

import json
import logging
import os
import platform
import subprocess
import threading
import time
import webbrowser
from typing import Optional

from app import config, db, deps

log = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# 默认页面配置（对应原 DefaultPageConfigInitializer）
# ---------------------------------------------------------------------------


def init_default_page_config() -> None:
    try:
        db.execute("CREATE TABLE IF NOT EXISTS default_page_config_seed (id INTEGER PRIMARY KEY)")
        seeded = db.query_scalar("SELECT COUNT(*) FROM default_page_config_seed", default=0)
        if seeded and int(seeded) > 0:
            return
        tables = ["boss_config", "liepin_config", "zhilian_config", "boss_blacklist"]
        fresh = True
        for table in tables:
            count = db.query_scalar(f"SELECT COUNT(*) FROM {table}", default=0)
            if count and int(count) > 0:
                fresh = False
                break
        if fresh:
            defaults_path = config.DEFAULTS_DIR / "page-config.json"
            with open(defaults_path, "r", encoding="utf-8") as fh:
                defaults = json.load(fh)
            if set(defaults.keys()) != set(tables):
                raise RuntimeError("默认页面配置的表范围不正确")
            for table in tables:
                columns = db.table_columns(table)
                for row in defaults.get(table, []):
                    if not row or not set(row.keys()).issubset(columns):
                        raise RuntimeError(f"默认页面配置字段不正确: {table}")
                    if any(not _valid_col(k) for k in row.keys()):
                        raise RuntimeError(f"默认页面配置字段不正确: {table}")
                    names = list(row.keys())
                    placeholders = ",".join("?" for _ in names)
                    db.execute(
                        f"INSERT INTO {table} ({','.join(names)}) VALUES ({placeholders})", [row[n] for n in names]
                    )
            log.info("已加载默认页面配置（三个平台、Boss黑名单）")
        else:
            log.info("检测到已有页面配置，保留用户设置，不加载项目默认值")
        db.execute("INSERT INTO default_page_config_seed (id) VALUES (1)")
    except Exception as exc:
        log.warning("加载默认页面配置失败（不影响启动）: %s", exc)


def _valid_col(name: str) -> bool:
    import re

    return bool(re.match(r"^[a-z_]+$", name or ""))


# ---------------------------------------------------------------------------
# 启动初始化顺序（对齐 Spring @PostConstruct + CommandLineRunner）
# ---------------------------------------------------------------------------


def initialize_services() -> None:
    deps.get_account_service().init()
    deps.get_boss_service().init_migrations()
    deps.get_liepin_service().ensure_table_exists()
    deps.get_zhilian_service().ensure_zhilian_data_table_exists()
    try:
        db.execute(
            "CREATE TABLE IF NOT EXISTS zhilian_option ("
            " id INTEGER PRIMARY KEY AUTOINCREMENT,"
            " type VARCHAR(50), name VARCHAR(100), code VARCHAR(100),"
            " sort_order INTEGER, created_at DATETIME, updated_at DATETIME)"
        )
        log.info("确保 zhilian_option 表已存在")
    except Exception as exc:
        log.warning("创建 zhilian_option 表失败: %s", exc)
    deps.get_local_filter_service().ensure_table_exists()
    try:
        deps.get_resume_service().ensure_tables()
        deps.get_job_match_service().ensure_tables()
    except Exception as exc:
        log.warning("初始化 AI 匹配数据表失败: %s", exc)
    try:
        deps.get_seen_job_service().ensure_tables()
    except Exception as exc:
        log.warning("初始化已见岗位表失败: %s", exc)
    try:
        deps.get_combo_stats_service().ensure_tables()
    except Exception as exc:
        log.warning("初始化组合统计表失败: %s", exc)
    deps.get_platform_state_store().init()
    deps.get_task_state_store().recover_stale_running_state()
    init_default_page_config()
    try:
        deps.get_account_service().ensure_active_account()
    except Exception as exc:
        log.debug("账号种子初始化失败（忽略）: %s", exc)


# ---------------------------------------------------------------------------
# 后台调度：登录状态探测 / 卡死看门狗 / SSE 心跳
# ---------------------------------------------------------------------------


def start_scheduler(stop_event: threading.Event) -> threading.Thread:
    def loop():
        last_login = 0.0
        last_watchdog = 0.0
        last_heartbeat = 0.0
        while not stop_event.is_set():
            now = time.time()
            try:
                if now - last_login >= 2.0:
                    last_login = now
                    deps.get_playwright_manager().scheduled_login_check()
            except Exception as exc:
                log.debug("登录状态调度异常: %s", exc)
            try:
                if now - last_watchdog >= 15.0:
                    last_watchdog = now
                    deps.get_playwright_manager().stall_watchdog()
            except Exception as exc:
                log.debug("卡死看门狗调度异常: %s", exc)
            try:
                if now - last_heartbeat >= 30.0:
                    last_heartbeat = now
                    deps.get_boss_progress_registry().broadcast_sync("ping", "keep-alive")
                    deps.get_login_status_registry().broadcast_sync("ping", "keep-alive")
            except Exception as exc:
                log.debug("SSE 心跳调度异常: %s", exc)
            stop_event.wait(0.5)

    thread = threading.Thread(target=loop, name="offerpilot-scheduler", daemon=True)
    thread.start()
    # 人工确认投递队列调度器（跳过启动引导的测试环境不启动）
    if os.environ.get("OFFERPILOT_SKIP_BOOTSTRAP") != "1":
        try:
            deps.get_manual_delivery_service().start(stop_event)
        except Exception as exc:
            log.warning("启动人工投递队列调度失败: %s", exc)
        # 后台预热 BGE 模型（不阻塞启动）
        try:
            from app.ai import embedding_service as _embedding

            if deps.get_resume_service().get_active() is not None:

                def _warm():
                    try:
                        svc = _embedding.get_embedding_service()
                        if svc.is_available():
                            svc.encode(["预热"])
                    except Exception as exc:
                        log.debug("BGE 模型预热失败（忽略）: %s", exc)

                threading.Thread(target=_warm, name="offerpilot-bge-warmup", daemon=True).start()
        except Exception as exc:
            log.debug("启动 BGE 预热失败（忽略）: %s", exc)
    return thread


# ---------------------------------------------------------------------------
# 启动后：打开管理页面 + 初始化浏览器（对应原 StartupRunner）
# ---------------------------------------------------------------------------


def open_management_page(port: int) -> None:
    if not config.OPEN_BROWSER_ON_START:
        log.info("已关闭启动时自动打开浏览器（OFFERPILOT_OPEN_BROWSER=false）")
        return
    if not (config.STATIC_DIR / "index.html").is_file():
        log.info("未找到可用的管理页面，跳过自动打开浏览器")
        return
    url = f"http://localhost:{port}/boss"
    try:
        if platform.system().lower().startswith("win"):
            subprocess.Popen(["cmd", "/c", "start", "", url], shell=False)
        elif platform.system().lower() == "darwin":
            subprocess.Popen(["open", url])
        else:
            subprocess.Popen(["xdg-open", url])
        log.info("已打开浏览器: %s", url)
    except Exception as exc:
        log.warning("打开浏览器失败: %s（请手动访问 %s）", exc, url)


def start_browser_initialization() -> Optional[threading.Thread]:
    if not config.INIT_BROWSERS_ON_START:
        log.info("已关闭启动时初始化浏览器（OFFERPILOT_INIT_BROWSERS=false）")
        return None

    def run():
        try:
            open_management_page(config.PORT)
        except Exception as exc:
            log.debug("自动打开管理页面失败: %s", exc)
        try:
            deps.get_playwright_manager().init()
        except Exception as exc:
            log.error("Playwright 初始化失败: %s", exc)

    thread = threading.Thread(target=run, name="offerpilot-browser-init", daemon=True)
    thread.start()
    return thread
