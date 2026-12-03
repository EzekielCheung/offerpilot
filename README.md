<h1 align="center">OfferPilot 职航</h1>
<div align="center">

[![License](https://img.shields.io/badge/📑license-PolyForm-34D058?labelColor=22863A&style=flat)](LICENSE)
[![JDK](https://img.shields.io/badge/☕JDK-21-FF8C00?labelColor=C04000&style=flat)](https://adoptium.net/temurin/releases/?version=21)
[![Spring Boot](https://img.shields.io/badge/🍃Spring%20Boot-3.5-6DB33F?labelColor=2E7D32&style=flat)](https://spring.io/projects/spring-boot)
[![Gradle](https://img.shields.io/badge/🐘Gradle-9.7-26A69A?labelColor=00695C&style=flat)](https://gradle.org/)
[![Patchright](https://img.shields.io/badge/🎭Patchright-1.62-E2574C?labelColor=A93226&style=flat)](https://github.com/Kaliiiiiiiiii-Vinyzu/patchright)
[![SQLite](https://img.shields.io/badge/🗃️SQLite-3-4FC3F7?labelColor=0277BD&style=flat)](https://www.sqlite.org/)
[![Next.js](https://img.shields.io/badge/⚡Next.js-16-B39DDB?labelColor=5E35B1&style=flat)](https://nextjs.org/)

</div>

<div align="center">
<p><strong>免费开源的三平台自动投递软件</strong></p>
<p>BOSS直聘 / 猎聘 / 智联一键投递，内置防风控机制与多账号管理，把重复的岗位搜索、筛选与投递交给程序。</p>
</div>

---

## 项目简介

OfferPilot 职航是一款**免费开源的三平台自动投递软件**，支持 BOSS直聘、猎聘、智联同时自动投递。它不只是简单的岗位批量发送工具，而是一套围绕"投递效率 + 账号安全"设计的完整方案。

**核心优势：**

- **三平台免费投递**：一个软件同时覆盖 Boss直聘 / 猎聘 / 智联三大招聘平台，无需分别购买多套工具，也无需付费订阅。智能筛选、黑名单、投递去重、打招呼语全部免费开放。
- **防风控设计**：内置随机化投递节奏、启停冷却、403 封禁冷却、验证页人工接管、每日上限硬停。参数可热更新，撞上风控时随时调大间隔，不用改代码。被封的账号会记冷却并硬停，不会继续发请求加深标记。
- **多账号投递**：同一平台可保存多个账号，各自独立登录态、独立浏览器 profile、独立封禁状态，一键切换即可继续投。投递去重按平台全局共享，避免两个账号重复触达同一位 HR。

所有数据都保存在本地 SQLite 中，不上传云端，登录态也仅存在本机——账号安全完全由你自己掌控。

## 支持平台

| 平台 | 状态 | 说明 |
| :--- | :--- | :--- |
| **Boss直聘** | 支持 | 投递上限约每日 150 次；需在 Boss 提前设置好默认打招呼用语 |
| **猎聘** | 支持 | 默认打招呼无上限；需在猎聘 App 最新版设置打招呼语 |
| **智联招聘** | 支持 | 投递上限约 100 次；需指定默认投递简历（在线或附件） |

> 猎聘与智联均只支持微信扫码登录，请先绑定微信账号。

## 功能特性

- **免费投递软件**：三平台自动投递完全免费开源，无需付费订阅，本地部署数据自持。
- **图形化配置**：网页端集中管理各平台搜索条件、筛选规则与打招呼设置，改完即生效。
- **智能过滤**：按不活跃 HR、猎头岗位、目标薪资范围等条件筛掉不合适的岗位。
- **黑名单机制**：按公司 / 岗位 / HR 三类结构化沉淀，避免重复投递同一家。
- **多账号轮换**：同一平台可保存多个账号，各自独立登录态与状态，点一下即可切换。
- **断点续跑**：投递中临时暂停（回消息、开会），从当前岗位继续，不重新导航、不重复投递。
- **自动续跑**：一轮投完自动进入下一轮，空转或异常时自动收尾，不用反复点开始。
- **风控保护**：随机化投递节奏、启停冷却、403 封禁冷却、验证页等待人工处理。
- **持久登录**：扫码成功后自动保存 Cookie，大部分平台每周扫码一次即可。

---

## 快速开始

### 环境要求

| 组件 | 版本 / 要求 | 用途 | 是否必须 |
| :--- | :--- | :--- | :--- |
| **JDK** | 21 | 后端运行与编译（gradle 里锁了 toolchain 21，低版本直接编译失败） | 必须 |
| **Node.js** | 20+ | 前端构建（Next.js）和 Patchright driver 的运行 | 必须（首次构建） |
| **npm** | 随 Node.js | 安装 Patchright driver（`installPatchrightDriver` 任务调用） | 必须（首次构建） |
| **corepack** | 随 Node.js | 前端依赖没装时自动跑 `pnpm install` | 建议 |
| **Microsoft Edge** | 本机已安装 | 自动化浏览器，默认通道 `msedge` | 必须（可改） |
| **SQLite** | 无需单独安装 | JDBC 驱动已打包进项目 | — |
| **网络** | 可访问 mavenCentral 与招聘平台 | 首次拉依赖、后续投递 | 必须 |

> 浏览器默认用 Edge。想换成 Chrome，启动时加 JVM 参数 `-Dofferpilot.browser.channel=chrome`；都没装时会自动回退到 Playwright 自带的 Chromium（反检测能力较弱）。

后端固定监听 **9527** 端口。别改成 9679——它落在 Windows Hyper-V 的保留端口段 9628–9727 内，绑不上。

### 1. 获取代码

```bash
git clone https://github.com/EzekielCheung/offerpilot.git
cd offerpilot
```

### 2. 准备数据库（自动完成）

`db/` 目录被 `.gitignore` 排除，新 clone 下来没有数据库。首次启动时程序会**自动**把仓库根目录的 `offerpilot.db.template` 复制成 `db/offerpilot.db`，无需手动建库或改文件名。

空库已包含各平台表结构与下拉框字典数据（Boss 580 条、猎聘 16 条、智联 43 条）。首次启动时若配置为空，程序会自动写入各平台配置，并从 `src/main/resources/defaults/page-config.json` 加载默认搜索条件。

> 默认配置是一份示例快照（上海地区、Java/Python/大模型方向），**投递前请改成你自己的真实经历与目标岗位**。
>
> 升级时不要覆盖已有的 `db/offerpilot.db`，否则配置与登录态会全部丢失。
>
> 老版本用的是 `db/getjobs.db`，启动时会检测并自动迁移到 `offerpilot.db`。

### 3. 启动

**第一次使用（推荐先跑一次）**：双击根目录的 `配置环境.bat`。它会自动检测并安装所需环境，已就绪的步骤会跳过：

1. 找 JDK 21（依次查 `JAVA_HOME`、常见安装路径、Gradle toolchain 目录；都没有则尝试 winget 安装）
2. 找 Node.js 20+ / npm / corepack（同样支持 winget 安装）
3. 从模板创建 `db/offerpilot.db`
4. 安装前端依赖（`corepack pnpm install`）
5. 安装 Patchright driver
6. 构建管理页面
7. 编译验证

跑完显示"环境配置完成"即可。脚本可重复运行，缺什么补什么。没有 winget 时会给出手动安装地址和指引。

**Windows 启动**：双击根目录的 `启动服务.bat`。脚本会依次做：

1. 切控制台为 UTF-8（否则中文日志乱码）
2. 找 JDK 21：依次检查 `JAVA_HOME`、`D:\tools\JDK21`、`E:\Git_doc\jdk-21`、`C:\Program Files\Java\jdk-21`
3. 数据库不存在时从模板自动创建
4. 执行 `gradlew.bat bootRun -PrebuildFrontend --args=--server.port=9527`

看到 `Started OfferPilotApplication` 即启动完成，浏览器打开 <http://localhost:9527/boss>。

**手动启动**：

```bash
./gradlew bootRun -PrebuildFrontend
```

`bootRun` 会自动执行两个前置任务：

- `installPatchrightDriver`：下载 `patchright-core@1.62.1` 装配到 `build/patchright-driver/`，让 Java 客户端用上打过反检测补丁的 driver（已装配则跳过）。
- `buildFrontend`：检查 `front/node_modules`，缺就用 corepack 跑 pnpm install；然后 `next build` 并把产物复制到 `src/main/resources/dist`（已有产物且没加 `-PrebuildFrontend` 时跳过）。

> **改过前端代码后必须加 `-PrebuildFrontend`** 强制重建，否则跑的还是上次的旧页面。
>
> 前端构建失败但已有旧产物时，程序会沿用旧页面继续启动并在日志里告警，不会直接起不来。

其他启动方式：

```powershell
# PowerShell 启动脚本（不强制重建前端）
./start-local.ps1

# 打成可运行 jar
./gradlew bootJar
java -jar build/libs/offerpilot-2.0.1.jar
```

### 4. 运行时目录与端口

| 路径 / 端口 | 说明 |
| :--- | :--- |
| `db/offerpilot.db` | 全部业务数据：配置、黑名单、投递记录、账号与登录态、运行状态、风控参数 |
| `browser-data-<平台>[-edge]` | 各账号的浏览器持久化 profile，保存 Cookie / localStorage；默认账号用平台名，新账号带 `-a<id>` 后缀 |
| `target/logs/offerpilot.log` | 运行日志，单文件 10MB、保留 30 天 |
| `src/main/resources/dist/` | 前端静态产物（被 Git 忽略，构建时生成） |
| `build/patchright-driver/` | Patchright Node driver（构建时下载） |
| `http://localhost:9527` | 管理界面与全部 API |
| `http://localhost:9527/actuator/health` | 健康检查 |

启动时会依次拉起三个平台各自的浏览器窗口（独立 profile、互不干扰）。浏览器窗口不要手动关闭，关掉后下次操作会自动重建，但当前页面状态会重置。

### 5. 第一次投递的完整流程

1. **填配置**：进入对应平台页，顶部标签分「搜索配置 / 薪资与经验 / 公司要求 / 黑名单管理」四块，逐块填好并点「保存配置」。
2. **登录**：点「登录」按钮，在弹出的浏览器窗口里扫码。登录成功后 Cookie 会自动保存，页面显示「已登录」。
3. **开始投递**：点「开始投递」，页面顶部状态框会实时显示当前处理到哪个岗位。
4. **中途离开**：点「暂停投递」，程序停在检查点等待；回来点「继续投递」接着跑，不会重新扫岗位。
5. **结束**：点「停止投递」，任务在当前岗位后收尾。

---

## 界面功能说明

顶部导航共四个页面：Boss直聘 / 猎聘 / 智联招聘 / 账号管理。

### 平台页（Boss / 猎聘 / 智联）

三个平台页布局一致，页头下方依次是：

- **当前账号标记**：显示本平台正在使用的账号名，点击可跳到账号管理页。
- **投递状态框**：显示运行中 / 已结束 / 被停止 / 上次中断等状态，以及最近一条进度消息；封禁时会显示解封倒计时。
- **操作按钮区**：
  - `开始投递`：启动任务。未登录、封禁冷却期内、已有任务在跑时会被拦下并给出原因。
  - `暂停投递` / `继续投递`：临时停住，从断点恢复。暂停期间仍在运行，只是停在检查点不发请求。
  - `停止投递`：当前岗位处理完后收尾。
  - `登录` / `退出登录`：触发扫码或清除当前账号登录态。
- **配置标签区**：四个标签点击切换，不用上下滚动。

| 标签 | 内容 |
| :--- | :--- |
| 搜索配置 | 关键词、工作城市（可多选）、职位类型、行业、HR 活跃过滤等 |
| 薪资与经验 | 期望薪资范围、工作年限 |
| 公司要求 | 学历、公司规模 / 人数、融资阶段、招聘者活跃度 |
| 黑名单管理 | 按公司 / 岗位 / HR 三类增删黑名单 |

各平台的筛选项略有差异，以页面实际显示为准。

### 账号管理页

用于同一平台下保存和切换多个账号。

- **添加账号**：在对应平台卡片底部填账号名（必填）、备注（可选），也可以直接粘贴已有 Cookie JSON 导入；不填 Cookie 则新建后走扫码登录。
- **扫码登录**：在浏览器窗口扫码，成功后登录态自动保存到该账号，无需手动点保存。
- **切换为当前**：把某账号设为当前使用。切换前必须停止该平台的投递任务；切换会换用该账号独立的浏览器 profile，并重新加载它的登录态。
- **退出登录**：清除当前账号的 Cookie 与浏览器登录态。
- **删除**：删除非当前账号；当前账号和最后一个账号不能删。

账号列表会显示每个账号的登录状态、是否已保存登录态、封禁剩余时间、最近更新时间。

> **同 IP 多账号属于高风险操作**：平台可能按 IP 与行为关联账号。请错开时段、降低频率；被封的账号等冷却结束再用。系统不会在被封后自动切到下一个账号。
>
> 投递去重仍按平台全局共享：已被 A 号打过招呼的 HR，B 号不会重复触达。

### 投递控制说明

- **自动续跑**：默认开启，一轮投完休整 3 分钟后自动进入下一轮。连续 3 轮 0 产出、或连续 3 轮整轮异常会自动收尾。
- **启停冷却**：短时间内反复启停会被自动延后（约 3 分钟），任务结束后 45 秒内不允许立刻重启。这是为了防止"频繁重启"这种机器行为特征。
- **封禁冷却**：命中 403 / 账号异常页会硬停整轮并写冷却（默认 8 小时，站点给出解封时间则按站点时间）。冷却期内点开始会被拒绝。确认站点已恢复可在平台页点解除封禁。
- **验证页**：遇到滑块 / 人机验证会在浏览器里等待人工处理，不自动绕过。
- **断点续跑**：暂停期间程序原地等待并持续打心跳，不会被判卡死；点停止会立即打断暂停并收尾。
- **投递统计**：顶部投递概览显示各平台今日数量与当前状态，来自 `/api/stats/overview`。

---

## 配置说明

### 搜索条件

各平台的关键词、城市、薪资等在对应平台页配置标签里填写并保存。城市可多选，选多个城市时每个城市各跑一轮关键词；选「不限 / 全国」只跑一轮。

Boss直聘需在网页端提前设置好默认打招呼用语（「我的」→「设置」→ 求职隐私与打招呼语），否则自动打招呼可能不生效。猎聘需在 App 最新版里设置好打招呼语。智联需指定默认投递简历（在线或附件）。

### 风控参数（高级）

投递节奏相关参数已外置到 `config` 表，键名以 `RISK_` 开头，支持热更新：改完后**下一轮**自动生效，不用重启或重编译。

查看当前值：

```bash
curl http://localhost:9527/api/config/risk
```

修改（用通用的 config 写接口）：

```bash
curl -X PUT http://localhost:9527/api/config/RISK_BATCH_SIZE \
  -H 'Content-Type: application/json' -d '{"value":"5"}'
```

常用参数：

| 键 | 含义 |
| :--- | :--- |
| `RISK_JOB_WAIT_MIN_MS` / `RISK_JOB_WAIT_MAX_MS` | 相邻岗位之间的随机等待区间 |
| `RISK_PAGE_WAIT_MIN_MS` / `RISK_PAGE_WAIT_MAX_MS` | 翻页等待区间 |
| `RISK_KEYWORD_WAIT_MIN_MS` / `RISK_KEYWORD_WAIT_MAX_MS` | 关键词切换等待区间 |
| `RISK_BATCH_SIZE` | 每批处理岗位数 |
| `RISK_BATCH_REST_MIN_MS` / `RISK_BATCH_REST_MAX_MS` | 批次间休整区间 |
| `RISK_FAIL_BACKOFF_THRESHOLD` / `RISK_FAIL_BACKOFF_MS` | 连续失败后的退避阈值与时长 |
| `RISK_STRICT_*` | 风控收紧状态下的间隔与批量 |

> 参数缺失、非数字或为 0 / 负数时会回落到代码默认值并打 warn。风控参数配错宁可保守，也不会变成 0 间隔狂发请求。
>
> 一般不需要改。只有在明显撞上验证页、又确认不是 Cookie 失效时，才考虑适当调大间隔。

---

## 常见问题

**启动报找不到数据库**
确认 `db/offerpilot.db` 存在且非空。仓库不附带数据库文件，需从 Releases 下载模板。

**页面打开是白屏**
前端产物未构建。执行 `./gradlew bootRun -PrebuildFrontend` 重新构建，或单独在 `front/` 下运行 `npm run build:prod`。

**登录态很快失效**
各平台 Cookie 有效期不同，且会因异地登录或风控提前失效，重新扫码即可。切换账号后登录态按账号隔离，切回来仍是原来的登录态。

**投递数量比预期少**
平台本身有每日上限（Boss 约 150、智联 100），达到上限后当天会停止；此外黑名单、HR 活跃过滤、薪资 / 学历筛选都会减少可投岗位。

**点了开始没反应**
按顺序排查：是否已登录、是否在封禁冷却期、是否在启停冷却等待（会显示倒计时）、是否已有任务在跑、浏览器窗口是否被关闭。

**任务卡住不动**
程序有卡死看门狗：某平台 4 分钟没有进度打点会中止该任务并自动重建浏览器。如果频繁发生，检查浏览器是否被手动关闭或网络是否稳定。

**暂停后想直接停**
暂停中点「停止投递」会立即打断暂停并走停止收尾，不用先恢复。

---

## 项目结构

```
├── front/                      # Next.js 管理控制台
│   └── app/
│       ├── components/         # TopNav / PageHeader / ActiveAccountChip
│       └── boss/ liepin/ zhilian/ accounts/   # 各平台配置页与账号管理页
├── src/main/java/com/offerpilot/
│   ├── application/            # 控制器、服务、实体、Mapper
│   └── worker/                 # 各平台的浏览器自动化实现
├── src/main/resources/
│   ├── defaults/               # 首次启动的默认配置
│   └── dist/                   # 前端静态产物（构建时生成）
└── db/                         # SQLite 数据库（需自行放置）
```

## 说明

- 本项目采用 `PolyForm Noncommercial 1.0.0` 协议，仅允许非商业使用。
- 自动化操作存在被平台风控识别的可能，请控制频率、自行承担使用风险。
- 请遵守各平台的服务条款，不要用于任何违规用途。
