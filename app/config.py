"""全局配置：路径、端口、浏览器通道等。

所有路径都以项目根目录（app 包的上一级）为基准，可通过环境变量覆盖，
方便在不同工作目录或测试环境中运行。
"""
from __future__ import annotations

import os
from pathlib import Path

# 项目根目录（offerpilot-py/），可用 OFFERPILOT_HOME 覆盖
BASE_DIR: Path = Path(os.environ.get("OFFERPILOT_HOME", str(Path(__file__).resolve().parent.parent))).resolve()

# 应用内置资源目录（默认页面配置、空库模板等）
APP_DIR: Path = Path(__file__).resolve().parent
RESOURCES_DIR: Path = APP_DIR / "resources"
DEFAULTS_DIR: Path = RESOURCES_DIR / "defaults"

# 前端静态产物目录
STATIC_DIR: Path = BASE_DIR / "static"

# 运行期目录
DB_DIR: Path = BASE_DIR / "db"
DB_PATH: Path = Path(os.environ.get("OFFERPILOT_DB_PATH", str(DB_DIR / "offerpilot.db"))).resolve()
DB_BACKUP_DIR: Path = DB_DIR / "backup"
DB_TEMPLATE_FILE: Path = BASE_DIR / "offerpilot.db.template"
DB_TEMPLATE_RESOURCE: Path = DEFAULTS_DIR / "offerpilot.db.template"
LEGACY_DB_PATH: Path = DB_DIR / "getjobs.db"

# 浏览器持久化 profile 根目录（每个平台一个 browser-data-<platform>[-edge][-a<id>]）
BROWSER_DATA_BASE: Path = BASE_DIR
LEGACY_SHARED_PROFILE: Path = BASE_DIR / "browser-data"

# 简历文件目录
RESUME_DIR: Path = BASE_DIR / "data" / "boss" / "resume"
# AI 简历解析文件目录（上传的 PDF/DOCX/图片等原始简历）
RESUME_UPLOAD_DIR: Path = BASE_DIR / "data" / "resumes"
# 本地 AI 模型目录（BGE 等模型离线存放位置）
AI_MODEL_DIR: Path = BASE_DIR / "data" / "ai" / "models"

# 日志目录
LOG_DIR: Path = BASE_DIR / "target" / "logs"
LOG_FILE: Path = LOG_DIR / "offerpilot.log"

# 服务端口（固定 9527；不要改成 9679，落在 Windows Hyper-V 保留端口段内）
PORT: int = int(os.environ.get("OFFERPILOT_PORT", "9527"))
HOST: str = os.environ.get("OFFERPILOT_HOST", "0.0.0.0")

# 浏览器通道：msedge / chrome / 其他 chromium 通道；空串表示回退到自带 Chromium
BROWSER_CHANNEL: str = os.environ.get("OFFERPILOT_BROWSER_CHANNEL", "msedge")

# 启动时是否自动打开管理页面
OPEN_BROWSER_ON_START: bool = os.environ.get("OFFERPILOT_OPEN_BROWSER", "true").lower() not in ("0", "false", "no")

# 启动时是否初始化三平台浏览器（测试/纯 API 场景可设为 false）
INIT_BROWSERS_ON_START: bool = os.environ.get("OFFERPILOT_INIT_BROWSERS", "true").lower() not in ("0", "false", "no")

# 应用版本
APP_VERSION = "2.0.1"


def profile_dir_suffix() -> str:
    """不同浏览器的 Cookie 加密密钥不同，Edge 使用 -edge 后缀与 Chrome 隔离。"""
    return "-edge" if BROWSER_CHANNEL == "msedge" else ""


def browser_data_dir(platform: str, account_profile_dir: str = "") -> Path:
    """计算某平台（及某账号）的浏览器持久化 profile 目录。"""
    suffix = profile_dir_suffix()
    account_suffix = account_profile_dir or ""
    return BROWSER_DATA_BASE / f"browser-data-{platform}{account_suffix}{suffix}"
