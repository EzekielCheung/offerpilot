"""日志配置：控制台精简输出 + 文件按天滚动（保留 30 天）。"""
from __future__ import annotations

import logging
import logging.handlers
import sys
from pathlib import Path

from app import config

_configured = False


def setup_logging(level: int = logging.INFO, log_file: Path | None = None) -> None:
    """初始化根日志器；重复调用无副作用。"""
    global _configured
    if _configured:
        return
    _configured = True

    root = logging.getLogger()
    root.setLevel(level)

    formatter = logging.Formatter(
        "%(asctime)s %(levelname)-5s %(name)-26s %(message)s",
        datefmt="%H:%M:%S",
    )

    console = logging.StreamHandler(sys.stdout)
    console.setFormatter(formatter)
    console.setLevel(level)
    root.addHandler(console)

    try:
        target = log_file or config.LOG_FILE
        target.parent.mkdir(parents=True, exist_ok=True)
        file_handler = logging.handlers.TimedRotatingFileHandler(
            str(target), when="midnight", backupCount=30, encoding="utf-8"
        )
        file_handler.setFormatter(
            logging.Formatter("%(asctime)s %(levelname)-5s %(name)-26s %(message)s")
        )
        file_handler.setLevel(level)
        root.addHandler(file_handler)
    except Exception as exc:  # 文件日志失败不影响运行
        root.warning("初始化文件日志失败（仅使用控制台输出）: %s", exc)

    # 第三方库的噪音日志降级
    for noisy in ("uvicorn.access", "watchfiles", "patchright", "asyncio"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
