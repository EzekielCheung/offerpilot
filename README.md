# OfferPilot 职航

OfferPilot 职航是一个面向个人求职者的多平台自动投递控制台，支持 **Boss直聘 / 猎聘 / 智联招聘** 三个平台，提供本地管理页面、多账号隔离、自动投递、简历向量匹配、AI 岗位评估与待投递人工确认等能力。

项目采用 **Python 3 + FastAPI + Patchright + SQLite** 后端，配合 **Next.js** 静态控制台，一条命令即可在本地启动。

## 功能特性

- **三平台自动投递**：Boss直聘、猎聘、智联招聘共用一套控制台，支持独立浏览器会话、扫码登录、暂停 / 恢复（断点续跑）、停止与自动续跑。
- **投递判定双模式**：
  - **本地判定模式**：按学历、工作年限、企业规模、薪资区间、招聘者活跃度、投递方向白名单以及统一黑名单决定是否投递。
  - **LLM 判定模式**：读取岗位 JD 与已上传简历，使用 BGE 向量召回 + 可选的 LLM 精排评估匹配度；达到自动投递阈值直接投递，处于待确认区间的岗位进入「待投递」页由用户确认。
- **统一黑名单**：在「本地判定」页统一维护公司、岗位、HR 黑名单，三个平台同时生效；本地判定与 AI 判定都会先经过黑名单过滤。任务结束后 Boss / 猎聘 / 智联都会扫描聊天记录，只有出现明确拒绝话术时才自动补充黑名单。
- **上传简历与向量化**：支持 PDF、DOCX、TXT、MD 以及图片 / 扫描版 PDF（OCR 识别），自动提取文本、按章节切块并生成 BGE 向量；提供解析文本预览与人工修正。
- **AI 匹配设置**：独立设置板块，可切换投递判定模式，配置自动投递 / 跳过阈值、BGE 与 LLM 权重、BGE 模型、OCR 引擎、LLM 精排（OpenAI 兼容接口）等。
- **待投递区**：集中展示待确认岗位的匹配分、分项得分、命中 / 缺失技能、JD 预览与建议招呼语，支持确认投递、拒绝、重试与重新评估。
- **多账号与风控**：同平台可保存多个账号并隔离浏览器 profile 与投递记录；内置随机节奏（三角分布 + 偶发长停顿）、批次休整、日投递额度、逐级升级的失败退避、验证页识别与通过后冷却、403 封禁冷却（含相对/绝对解封时间解析）、启停冷却持久化，以及统一中文 locale / 时区的浏览器指纹配置。
- **操作反馈弹窗**：保存配置、启动 / 暂停 / 恢复 / 停止投递、登录 / 退出、上传简历、黑名单增删等操作的成功或失败结果统一以弹窗提示。

## 技术栈

| 模块 | 技术 |
| :--- | :--- |
| 后端框架 | Python 3.11+ / FastAPI / Uvicorn |
| 浏览器自动化 | Patchright（Python）驱动本机 Edge / Chrome |
| 数据存储 | SQLite（Python 标准库 `sqlite3`） |
| AI 匹配 | LangGraph、sentence-transformers（BGE）、OpenAI 兼容 LLM |
| 简历解析 | pypdf、python-docx、Pillow、RapidOCR / PaddleOCR |
| 前端控制台 | Next.js 静态导出（React + Tailwind CSS） |

## 目录结构

```
offerpilot/
├── run.py                      # 启动入口（默认 9527 端口）
├── requirements.txt            # 运行依赖
├── requirements-ai.txt         # AI 匹配依赖（LangGraph / BGE / 简历解析 / OCR）
├── requirements-dev.txt        # 测试依赖（httpx）
├── 一键配置环境.bat            # Windows 双击一键配置环境
├── setup-env.ps1               # 环境配置脚本
├── 启动服务.bat                # Windows 双击启动服务
├── offerpilot.db.template      # 空数据库模板
├── front/                      # Next.js 前端源码
├── static/                     # Next.js 构建产物（后端直接托管）
├── app/
│   ├── ai/                     # BGE 向量、LangGraph 匹配图、LLM 精排、简历解析
│   ├── main.py                 # FastAPI 应用、生命周期、静态资源托管
│   ├── config.py               # 路径 / 端口 / 浏览器通道等配置
│   ├── db.py                   # SQLite 访问层、列迁移、启动备份
│   ├── deps.py                 # 懒加载依赖容器
│   ├── bootstrap.py            # 建表迁移、默认配置、后台调度
│   ├── schemas.py              # 数据模型与序列化辅助
│   ├── resources/defaults/     # 空库模板、默认页面配置
│   ├── services/               # 账号 / 配置 / 黑名单 / 简历 / 匹配 / 待投递 / 统计等服务
│   ├── routers/                # REST / SSE 接口
│   └── workers/
│       ├── manager/            # 三平台浏览器会话、登录监控、Cookie 注入
│       ├── boss/               # Boss直聘 Worker
│       ├── liepin/             # 猎聘 Worker
│       ├── zhilian/            # 智联招聘 Worker
│       ├── service/            # 公共投递骨架、暂停闸门、冷却、任务状态
│       └── utils/              # 风控、相关性 / 本地判定、封禁识别等工具
├── tests/                      # 单元测试与接口冒烟测试
└── db/                         # 运行时 SQLite 数据库（首次启动自动创建）
```

## 快速开始

### 环境要求

- **Python 3.11+**（已在 Python 3.13 验证）
- **Microsoft Edge** 或 **Google Chrome**（默认使用 Edge 通道，失败时自动回退 Chrome / 内置 Chromium）
- **Node.js 20+**（仅重新构建前端时需要）
- 无需单独安装 SQLite（Python 标准库自带）

### 一键配置（Windows）

首次使用双击 **`一键配置环境.bat`**，或在 PowerShell 中执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\setup-env.ps1
```

脚本会按顺序完成：

1. 检测 Python 3.11+（缺失时尝试通过 `winget` 安装）；
2. 创建虚拟环境 `.venv`；
3. 通过国内镜像源（腾讯云 / 清华 / 阿里云，失败自动切换）安装 `requirements.txt` 与 `requirements-ai.txt` 中的依赖；
4. 若 `db/offerpilot.db` 不存在，则从 `offerpilot.db.template` 复制创建；
5. 检查本机 Edge / Chrome 浏览器，必要时安装 Patchright 自带的 Chromium；
6. 执行语法编译、模块导入与静态页面检查；
7. 运行 `tests/` 基线测试（加 `-SkipTests` 可跳过）。

脚本支持重复执行，已就绪的步骤会自动跳过。配置完成后双击 **`启动服务.bat`** 启动服务。

### 手动安装与启动

```powershell
# 创建并激活虚拟环境（可任选 python / uv）
python -m venv .venv
.\.venv\Scripts\Activate.ps1

# 安装依赖
.\.venv\Scripts\python.exe -m pip install -i https://mirrors.cloud.tencent.com/pypi/simple -r requirements.txt
.\.venv\Scripts\python.exe -m pip install -i https://mirrors.cloud.tencent.com/pypi/simple -r requirements-ai.txt

# 启动服务
.\.venv\Scripts\python.exe run.py
```

启动后访问 <http://localhost:9527/boss>。服务默认监听 **9527** 端口，可通过环境变量 `OFFERPILOT_PORT` 修改；前端使用同源相对 API 地址，更换端口后页面仍可正常使用。

首次启动会自动完成：

1. 复制模板生成 `db/offerpilot.db`；
2. 创建 / 迁移账号、平台状态、任务游标、本地判定配置等数据表与默认配置；
3. 后台并行初始化三个平台的独立浏览器会话，并打开管理页面。

### 前端构建

`static/` 是 `front/` 的静态导出产物，后端直接托管。修改前端源码后执行：

```powershell
cd front
npm install
npm run build:static    # next build 并自动复制到 ../static
```

## 使用指南

### 1. 上传简历与 AI 匹配设置

1. 打开「上传简历」页，上传 PDF / DOCX / TXT / MD / 图片 / 扫描版 PDF 简历，系统自动解析、切块并生成 BGE 向量。
2. 在页面下方的 **「AI 匹配设置」** 独立板块中：
   - 选择 **本地判定模式** 或 **LLM 判定模式**（切换后立即生效，下一轮投递使用新模式）；
   - 调整自动投递阈值、跳过阈值、BGE / LLM 权重、BGE 模型、OCR 引擎；
   - 可选配置 OpenAI 兼容 LLM 接口（Base URL、API Key、模型名称、超时），并测试 LLM 连接与 BGE 向量模型。
3. 切到 LLM 判定模式时，如果简历尚未完成向量化或 BGE 模型不可用，页面会提示未就绪，投递时会自动降级为本地规则兜底。

BGE 默认模型为 `BAAI/bge-small-zh-v1.5`，首次使用会从 `hf-mirror.com` 下载（约 100MB）；也可通过环境变量 `OFFERPILOT_AI_MODEL_DIR` 或本地目录 `data/ai/models/` 放置离线模型，并支持切换 `BAAI/bge-m3` 等模型。

### 2. 投递判定流程

**本地判定模式** 下，Worker 逐项检查本地判定页配置的硬性条件、投递方向白名单与统一黑名单。

**LLM 判定模式** 下，Worker 对每个岗位执行 LangGraph 流程：

```
prepare_job → bge_retrieve → llm_judge（可选）→ route
```

- 统一黑名单（公司 / 岗位 / HR）在进入 AI 匹配前优先过滤，命中直接跳过；
- 综合分 ≥ `autoApplyScore`：自动投递；
- 综合分在 `[skipScore, autoApplyScore)`：进入「待投递」页人工确认；
- 综合分 < `skipScore`：跳过；
- 未配置 LLM 或调用失败时自动降级：优先使用本地规则兜底，缺少可用简历或 BGE 不可用时回退完整本地规则流程。

### 3. 本地判定与黑名单

「本地判定」页由三个平台共用，用于配置：

- 学历、工作年限、企业规模、招聘者活跃度；
- 投递薪资区间（k/月，按区间交集判定）；
- 投递方向白名单（岗位标题需命中任一方向词）；
- 统一黑名单：公司、岗位、HR 三类，三个平台同时生效。

### 4. 待投递区与投递管理

- 「待投递」页展示进入待确认区间的岗位，可查看匹配分、BGE / LLM 分项、技能命中情况、JD 预览与建议招呼语，并执行确认投递 / 拒绝 / 重试 / 重新评估。
- 各平台页面支持开始投递、暂停、继续、停止、自动续跑、扫码登录、退出登录与封禁冷却解除。
- 「账号管理」页支持同平台多账号的新增、切换、登录、退出与删除，各账号独立保存登录态与投递进度。

## 环境变量

| 变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `OFFERPILOT_PORT` | `9527` | 服务端口 |
| `OFFERPILOT_HOST` | `0.0.0.0` | 监听地址 |
| `OFFERPILOT_DB_PATH` | `db/offerpilot.db` | SQLite 数据库路径 |
| `OFFERPILOT_HOME` | 项目根目录 | 运行期数据目录根路径 |
| `OFFERPILOT_BROWSER_CHANNEL` | `msedge` | 浏览器通道：`msedge` / `chrome` / 空串（内置 Chromium） |
| `OFFERPILOT_INIT_BROWSERS` | `true` | 启动时是否初始化三平台浏览器（纯 API / 测试可设 `false`） |
| `OFFERPILOT_OPEN_BROWSER` | `true` | 启动时是否自动打开管理页面 |
| `OFFERPILOT_AI_MODEL` | `BAAI/bge-small-zh-v1.5` | BGE 向量模型名称（页面配置优先） |
| `OFFERPILOT_AI_MODEL_DIR` | 空 | 本地 BGE 模型目录（离线部署时指定） |
| `OFFERPILOT_LLM_BASE_URL` | 空 | LLM 精排 OpenAI 兼容接口地址（缺省补充） |
| `OFFERPILOT_LLM_API_KEY` | 空 | LLM 接口密钥（缺省补充） |
| `OFFERPILOT_LLM_MODEL` | 空 | LLM 模型名称（缺省补充） |
| `OFFERPILOT_LOG_LEVEL` | `info` | 服务日志级别 |

## 接口清单

- 健康检查：`GET /api/health`、`GET /actuator/health`
- Boss：`GET/PUT /api/boss/config`、`GET /api/boss/config/options/{type}`、`GET/POST/DELETE /api/boss/config/blacklist...`、`POST/GET /api/boss/config/resume-image...`、`GET /api/boss/stream`(SSE)、`POST /api/boss/execute|start|stop|pause|resume|auto-continue|login|logout|clear-ban`、`GET /api/boss/status`
- 猎聘：`GET/PUT /api/liepin/config`、`GET /api/liepin/config/options/{type}`、`POST /api/liepin/pause|resume|login|start|stop|auto-continue|logout|save-cookie`、`GET /api/liepin/login-status|status|health|cookie`
- 智联：`GET/PUT /api/zhilian/config`、`GET /api/zhilian/config/options/city`、`POST /api/zhilian/pause|resume|login|start|stop|auto-continue|logout|save-cookie`、`GET /api/zhilian/login-status|status|health|cookie`
- 多账号：`GET/POST /api/accounts`、`PUT/DELETE /api/accounts/{id}`、`GET /api/accounts/active`、`POST /api/accounts/{id}/activate|login|save-cookie|logout`
- 统一黑名单：`GET/POST /api/blacklist/{platform}`、`DELETE /api/blacklist/{platform}/{id}`（`platform` 支持 `boss` / `liepin` / `zhilian` / `all`）
- 本地判定：`GET/POST /api/local-filter`
- 通用配置：`GET/POST /api/config`、`GET/PUT /api/config/{key}`、`GET /api/config/risk`
- Cookie / 登录状态 SSE：`GET /api/cookie`、`POST /api/cookie/save`、`GET /api/jobs/login-status/stream`
- 统计与诊断：`GET /api/stats/overview`、`GET /api/playwright/status|fingerprint|diagnose|test-navigate`
- 简历与 AI 匹配：`POST /api/resume/upload`、`GET /api/resume/list|active`、`GET /api/resume/{id}`、`PUT /api/resume/{id}/text`、`POST /api/resume/{id}/activate|reparse`、`DELETE /api/resume/{id}`、`GET/PUT /api/ai/config`、`GET /api/ai/status`、`GET /api/ai/options`、`POST /api/ai/test-embedding|test-llm`
- 待投递区：`GET /api/pending`、`GET /api/pending/summary`、`GET /api/pending/{id}`、`POST /api/pending/{id}/approve|reject|retry|recompute`、`POST /api/pending/batch`

## 测试

```powershell
.\.venv\Scripts\python.exe -m pip install -i https://mirrors.cloud.tencent.com/pypi/simple -r requirements-dev.txt
.\.venv\Scripts\python.exe -m unittest discover -s tests -v
```

测试覆盖：多账号迁移与隔离、平台状态与冷却、黑名单作用域与去重、AI 判定使用统一黑名单、判定模式切换与配置同步、按账号日额度、本地判定匹配器、相关性 / 活跃度 / 拒绝短语解析、风控参数容错、BGE / LangGraph / 待投递流程以及 FastAPI 接口冒烟测试等。

## 数据迁移

SQLite 表结构与旧版兼容。如需继续使用已有数据，可将旧版 `db/offerpilot.db` 放到本项目的 `db/offerpilot.db`，配置、黑名单、投递记录、多账号与登录态都会保留；各平台浏览器持久化目录命名为 `browser-data-<平台>-edge`（新账号为 `browser-data-<平台>-a<id>-edge`），也可以一并复制以保留扫码登录态。

## 说明

- 自动化操作存在被招聘平台风控识别的可能，请合理控制投递频率并遵守各平台服务条款，仅用于个人求职。
- 请勿将数据库、Cookie、浏览器 profile、简历文件、API Key 等个人敏感数据提交到仓库；`.gitignore` 已默认忽略相关运行期文件。
- 本项目采用 [PolyForm Noncommercial 1.0.0](./LICENSE) 协议，仅限非商业使用；参与贡献前请阅读 [贡献者许可协议（CLA）](./CLA.md)。
