"""启动入口：python run.py

可通过 `启动服务.bat` 或直接运行本脚本启动服务。
默认监听 9527 端口，启动后访问 http://localhost:9527/boss。
"""
from __future__ import annotations

import os

import uvicorn

from app import config


def main() -> None:
    uvicorn.run(
        "app.main:app",
        host=config.HOST,
        port=config.PORT,
        log_level=os.environ.get("OFFERPILOT_LOG_LEVEL", "info").lower(),
        access_log=False,
    )


if __name__ == "__main__":
    main()
