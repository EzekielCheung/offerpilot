"""日志配置：控制台精简输出 + 文件按天滚动（保留 30 天）。

排版约定：
- 日志器名称缩写（如 app.workers.zhilian.zhilian -> zhilian），减少左侧占位；
- 消息内的换行/连续空白折叠为单个空格，避免页面文本里的换行把日志撕成多行；
- 控制台输出按终端宽度自动折行，续行与消息起始列对齐；
- httpx / httpcore / openai 等第三方请求日志降级为 WARNING，避免刷屏。
"""

from __future__ import annotations

import logging
import logging.handlers
import re
import shutil
import sys
import unicodedata
from pathlib import Path
from typing import Optional

from app import config

_configured = False

# 常见日志器名称缩写；未命中的走通用缩写规则
_LOGGER_ALIASES = {
    "app.workers.boss.boss": "boss",
    "app.workers.boss.boss_chat_navigator": "boss.chat",
    "app.workers.liepin.liepin": "liepin",
    "app.workers.zhilian.zhilian": "zhilian",
    "app.workers.manager.playwright_manager": "browser",
    "app.workers.utils.risk_guard": "risk",
    "app.workers.utils.risk_config": "risk.cfg",
    "app.workers.utils.account_block_guard": "risk.block",
    "app.workers.service.abstract_job_service": "job.core",
    "app.workers.service.boss_job_service": "job.boss",
    "app.workers.service.liepin_job_service": "job.liepin",
    "app.workers.service.zhilian_job_service": "job.zhilian",
    "app.workers.service.start_cooldown": "cooldown",
    "app.workers.service.delivery_pause_gate": "pause",
    "app.services.pending_job_service": "pending",
    "app.services.job_match_service": "ai.match",
    "app.services.resume_service": "resume",
    "app.services.config_service": "config",
    "app.services.platform_state_store": "state",
    "app.services.blacklist_service": "blacklist",
    "app.ai.llm_client": "ai.llm",
    "app.ai.embedding_service": "ai.bge",
    "app.ai.resume_parser": "ai.ocr",
    "app.routers.liepin": "api.liepin",
    "app.routers.zhilian": "api.zhilian",
    "app.routers.boss": "api.boss",
    "app.routers.pending": "api.pending",
    "app.routers.jobs": "api.jobs",
    "app.routers.ai": "api.ai",
    "app.routers.resume": "api.resume",
    "app.main": "server",
    "app.bootstrap": "bootstrap",
    "app.db": "db",
}

_WHITESPACE_RE = re.compile(r"\s+")
_SPACE_BEFORE_CJK_PUNCT = re.compile(r"\s+([，。；：、）】」』》])")
_SPACE_AFTER_CJK_OPEN = re.compile(r"([（【「『《])\s+")

# 左侧列宽：asctime(8) + 空格 + levelname(5) + 空格 + name(12) + 空格
_NAME_WIDTH = 12


def shorten_logger_name(name: Optional[str]) -> str:
    """把完整模块名缩写成适合控制台展示的短名称。"""
    raw = (name or "").strip()
    if not raw:
        return "-"
    if raw in _LOGGER_ALIASES:
        return _LOGGER_ALIASES[raw]
    short = raw[4:] if raw.startswith("app.") else raw
    if short.startswith("workers."):
        short = short[len("workers.") :]
        parts = short.split(".")
        if len(parts) >= 2 and parts[0] == parts[1]:
            return parts[0]
        return ".".join(parts)
    if short.startswith("services."):
        short = short[len("services.") :]
        if short.endswith("_service"):
            short = short[: -len("_service")]
        return short
    if short.startswith("routers."):
        return "api." + short[len("routers.") :]
    if len(short) > _NAME_WIDTH:
        parts = short.split(".")
        return ".".join(parts[-2:]) if len(parts) > 1 else short[:_NAME_WIDTH]
    return short


class CompactLogFormatter(logging.Formatter):
    """把日志压成对齐、易读的单行/悬挂缩进格式。"""

    def __init__(self, *, wrap: bool = False, datefmt: str = "%H:%M:%S"):
        super().__init__(datefmt=datefmt)
        self._wrap = wrap

    def format(self, record: logging.LogRecord) -> str:
        message = record.getMessage()
        # 折叠换行与连续空白（页面文本、异常消息里常带换行），避免日志被撕成多行；
        # 同时去掉中文标点两侧因换行折叠产生的多余空格
        message = _WHITESPACE_RE.sub(" ", message).strip()
        message = _SPACE_BEFORE_CJK_PUNCT.sub(r"\1", message)
        message = _SPACE_AFTER_CJK_OPEN.sub(r"\1", message)
        level = record.levelname
        name = shorten_logger_name(record.name)[:_NAME_WIDTH]
        prefix = f"{self.formatTime(record, self.datefmt)} {level:<5} {name:<{_NAME_WIDTH}} "
        if self._wrap:
            body = self._wrap_message(message, prefix)
        else:
            body = message
        if record.exc_info:
            exc_text = self.formatException(record.exc_info)
            body = f"{body}\n{exc_text}" if body else exc_text
        return prefix + body

    @staticmethod
    def _wrap_message(message: str, prefix: str) -> str:
        if not message:
            return ""
        try:
            columns = shutil.get_terminal_size((120, 20)).columns
        except Exception:
            columns = 120
        available = max(40, columns - len(prefix) - 1)
        if _display_width(message) <= available:
            return message
        # 按终端显示宽度折行：中文等全角字符按 2 列计算，避免 cmd 自己折行后顶到最左侧
        lines = []
        current = []
        current_width = 0
        for ch in message:
            ch_width = _char_width(ch)
            if current and current_width + ch_width > available:
                lines.append("".join(current))
                current = [ch]
                current_width = ch_width
            else:
                current.append(ch)
                current_width += ch_width
        if current:
            lines.append("".join(current))
        # 续行缩进到消息正文起始列，视觉上仍属于同一条日志
        indent = " " * len(prefix)
        return ("\n" + indent).join(lines)


def _char_width(ch: str) -> int:
    return 2 if unicodedata.east_asian_width(ch) in ("W", "F") else 1


def _display_width(text: str) -> int:
    return sum(_char_width(ch) for ch in text)


def setup_logging(level: int = logging.INFO, log_file: Path | None = None) -> None:
    """初始化根日志器；重复调用无副作用。"""
    global _configured
    if _configured:
        return
    _configured = True

    root = logging.getLogger()
    root.setLevel(level)

    console = logging.StreamHandler(sys.stdout)
    console.setFormatter(CompactLogFormatter(wrap=True))
    console.setLevel(level)
    root.addHandler(console)

    try:
        target = log_file or config.LOG_FILE
        target.parent.mkdir(parents=True, exist_ok=True)
        file_handler = logging.handlers.TimedRotatingFileHandler(
            str(target), when="midnight", backupCount=30, encoding="utf-8"
        )
        file_handler.setFormatter(CompactLogFormatter(wrap=False))
        file_handler.setLevel(level)
        root.addHandler(file_handler)
    except Exception as exc:  # 文件日志失败不影响运行
        root.warning("初始化文件日志失败（仅使用控制台输出）: %s", exc)

    # 第三方库的噪音日志降级（httpx 的每次请求/响应日志会刷屏）
    for noisy in (
        "uvicorn.access",
        "watchfiles",
        "patchright",
        "asyncio",
        "httpx",
        "httpcore",
        "openai",
        "urllib3",
    ):
        logging.getLogger(noisy).setLevel(logging.WARNING)
