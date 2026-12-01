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
<p><strong>多平台求职自动化控制台</strong></p>
<p>把重复的岗位搜索、筛选与投递交给程序，把精力留给真正值得聊的岗位。</p>
</div>

---

## 项目简介

OfferPilot 职航 是一个本地运行的求职自动化工具。后端基于 Spring Boot，通过 Patchright（Playwright 的反检测分支）驱动真实浏览器完成岗位搜索与投递；前端是一个独立的管理控制台，用网页表单管理各平台参数、查看运行日志。

所有数据都存在本地 SQLite 中，不上传云端，登录态也仅保存在本机。

## 支持平台

| 平台 | 状态 | 说明 |
| :--- | :--- | :--- |
| **Boss直聘** | 支持 | 投递上限约每日 150 次；建议仍以手动投递为主，本工具作为兜底 |
| **猎聘** | 支持 | 默认打招呼无上限；需在猎聘 App 最新版设置打招呼语 |
| **智联招聘** | 支持 | 投递上限约 100 次；需指定默认投递简历（在线或附件） |
| 51job | 已移除 | 平台限制严格、活跃度低，代码已删除 |

> 猎聘与智联均只支持微信扫码登录，请先绑定微信账号。

## 功能特性

- **图形化配置**：网页端集中管理各平台搜索条件、筛选规则与打招呼设置，改完即生效。
- **智能过滤**：按不活跃 HR、猎头岗位、目标薪资范围等条件筛掉不合适的岗位。
- **黑名单机制**：投递后自动沉淀不合适的公司，避免重复投递同一家。
- **持久登录**：登录 Cookie 长期保存，大部分平台每周扫码一次即可。

## 快速开始

### 环境要求

- JDK 21
- Node.js 20+（仅前端开发时需要）
- 网络可访问目标招聘平台

### 1. 获取代码

```bash
git clone https://github.com/YOUR_GITHUB_USER/offerpilot.git
cd offerpilot
```

### 2. 准备数据库（新用户必做）

程序不会自动建表，**没有数据库文件无法启动**。仓库根目录内已附带空库模板：

1. 复制 `offerpilot.db.template`
2. 重命名为 `offerpilot.db`
3. 放到项目根目录的 `db/` 文件夹，最终路径为 `db/offerpilot.db`

```bash
mkdir -p db
cp offerpilot.db.template db/offerpilot.db
```

空库已包含各平台表结构与下拉框字典数据（Boss 580 条、猎聘 16 条、智联 43 条）。首次启动时若配置为空，程序会自动写入各平台配置，并从 `src/main/resources/defaults/page-config.json` 加载默认搜索条件。

> 默认配置是一份示例快照（上海地区、Java/Python/大模型方向），**投递前请改成你自己的真实经历与目标岗位**。
>
> 升级时不要覆盖已有的 `db/offerpilot.db`，否则配置与登录态会全部丢失。

### 3. 启动

Windows 下双击 `启动服务.bat` 即可（脚本会自动定位 JDK、校验数据库、构建前端）。

也可以手动运行：

```bash
./gradlew bootRun -PrebuildFrontend
```

看到 `Started OfferPilotApplication` 即启动完成，浏览器打开 <http://localhost:9527/boss>。

### 4. 配置并运行

1. 在对应平台页填好搜索关键词、城市、薪资范围等条件并保存
2. 扫码登录目标平台
3. 点击「开始投递」

## 项目结构

```
├── front/                      # Next.js 管理控制台
│   └── app/
│       ├── components/         # TopNav / PageHeader / BrandMark
│       └── boss/ liepin/ zhilian/   # 各平台配置页
├── src/main/java/com/offerpilot/
│   ├── application/            # 控制器、服务、实体、Mapper
│   └── worker/                 # 各平台的浏览器自动化实现
├── src/main/resources/
│   ├── defaults/               # 首次启动的默认配置
│   └── dist/                   # 前端静态产物（构建时生成）
└── db/                         # SQLite 数据库（需自行放置）
```

## 常见问题

**启动报找不到数据库**
确认 `db/offerpilot.db` 存在且非空。仓库不附带数据库文件，需从 Releases 下载模板。

**页面打开是白屏**
前端产物未构建。执行 `./gradlew bootRun -PrebuildFrontend` 重新构建，或单独在 `front/` 下运行 `npm run build:prod`。

**登录态很快失效**
各平台 Cookie 有效期不同，且会因异地登录或风控提前失效，重新扫码即可。

**投递数量比预期少**
平台本身有每日上限（Boss 约 150、智联约 100），达到上限后当天会停止。

## 说明

- 本项目采用 `PolyForm Noncommercial 1.0.0` 协议，仅允许非商业使用。
- 自动化操作存在被平台风控识别的可能，请控制频率、自行承担使用风险。
- 请遵守各平台的服务条款，不要用于任何违规用途。
