# OfferPilot 桌面客户端（Electron）

这是 `electron-client` 分支的客户端工程。

`lightweight-launcher` 分支的做法是：`javaw` 后台起 jar → 等端口 → 用 Edge 应用模式打开页面。
本质还是"一个浏览器窗口套着网页"，用户能在任务管理器里看到 Edge 进程、窗口没有自己的图标、
关掉浏览器也不代表程序退出。

这里的做法是 **Electron 主进程做宿主，Java 后端作为 sidecar 子进程**：

```
┌─────────────────────────────────────────────────┐
│ Electron 主进程                                  │
│  · 单实例锁 / 托盘 / 窗口状态                    │
│  · spawn java.exe（windowsHide，stdout 接管）    │
│  · 轮询 /actuator/health 直到就绪                │
│  · 退出时 taskkill /T 清理整棵进程树             │
│         │                                        │
│         ├── Java 后端（jar + jlink JRE）         │
│         │     └── patchright driver（node.exe）  │
│         └── BrowserWindow ──► localhost:9527     │
└─────────────────────────────────────────────────┘
```

选择 sidecar 而不是纯 Node 重写的原因写在 `docs/` 之外的一次性权衡里，一句话：
三平台投递引擎是 8000 行 Patchright 逻辑，重写的行为漂移风险远高于收益，
而客户端要解决的问题（无黑框、有图标、托盘、单实例、装完即用）主进程就能解决。

## 目录

```
electron/
├── src/main/           主进程
│   ├── index.ts        生命周期编排：遮罩 → 起后端 → 开主窗口
│   ├── backend.ts      后端进程管理（启动/健康检查/停止/崩溃感知）
│   ├── windows.ts      主窗口 + 启动遮罩 + 窗口位置持久化
│   ├── tray.ts         托盘菜单
│   ├── ipc.ts          渲染进程可调用的能力
│   ├── paths.ts        resources / 数据目录 / JDK / Node / jar 定位
│   └── logger.ts       客户端日志（后端 stdout 也汇到这里）
├── src/preload/        contextBridge 暴露面（sandbox 开启）
├── src/renderer/       splash.html（启动遮罩）/ panel.html（浏览器画面）/ logs.html（日志面板）
├── assets/             图标（icon.svg → icon.png → 由 builder 转 ico）
├── scripts/            资源拷贝、图标生成、运行时装配
├── runtime/            打包用的 JRE / node / jar（构建生成，不进仓库）
└── electron-builder.yml
```

## 开发态运行

前置：JDK 21、Node.js 20+、`build/libs/offerpilot-*.jar`、`build/patchright-driver/`。

```bash
# 仓库根目录
./gradlew bootJar
# 客户端
cd electron
npm install
npm run dev          # tsc → electron .
```

开发态的"工作目录"直接指向仓库根目录，所以 `db/`、`browser-data-*-edge/`、
`target/logs/` 的布局和 `启动服务.bat` 跑出来的一模一样；想清空重来就删掉这些目录。
主进程和后端的日志都写到 `%APPDATA%\OfferPilot\logs\client.log`。

F12 / Ctrl+Shift+I 可开开发者工具（仅开发态生效）。

### 两个启动器

| 文件 | 表现 | 什么时候用 |
| :--- | :--- | :--- |
| `启动客户端（无窗口）.vbs` | 双击后**没有黑色控制台**，输出写进 `launcher.log` | 日常使用，推荐 |
| `启动客户端.bat` | 保留控制台窗口，实时看到 npm/tsc 输出 | 排查启动失败、第一次装依赖 |

`.vbs` 用 `WScript.Shell.Run(cmd, 0, True)` 把窗口隐藏，进程非零退出时弹对话框并指向
`launcher.log`；客户端起来之后看日志用 `Ctrl+Shift+L` 的底部面板，不需要黑框。

两个启动器都会先 `set "ELECTRON_RUN_AS_NODE="`：这个变量从父环境漏进来时，electron.exe
会退化成纯 Node 运行，直接死在 `app is undefined`，报错信息和真实原因毫无关系。

`.bat` 里还有 `chcp 65001`：后端日志是 UTF-8（java 写管道时用 UTF-8，Electron 原样转发），
cmd 默认 936 代码页会把中文显示成乱码。

> 两个启动器都必须是**纯 ASCII + CRLF**。含中文的 UTF-8 批处理会让 cmd 的解析器错位，
> 把 `if (...)` 块拆成碎片逐条执行（`'exist' 不是内部或外部命令` 之类），仓库
> `.gitattributes` 里也锁了 `*.bat text eol=crlf`。

## 三平台页面：内嵌在客户端里（当前架构）

三个平台的页面**真正跑在 Electron 的 WebContentsView 里**，不是截图投屏：
顶部标签切换 Boss / 猎聘 / 智联（快捷键 Ctrl+1/2/3），页面原生渲染、可直接交互。

- Electron 启动即在 `127.0.0.1:9333` 开 CDP 调试端口，并全局伪装成真实 Edge UA；
- Java 后端通过 `connectOverCDP` 连进来，按页面里的 `offerpilot-<platform>` 标记认领
  三个 page，后续投递逻辑全部在这些 page 上执行，代码几乎没动；
- Cookie 走的还是数据库那条路（`context.addCookies`），不需要解密 Edge 的 DPAPI。

**回退开关**：万一某个平台在 Electron 里被风控，用
`-Dofferpilot.embedded.pages=false` 启动即可退回老方案（每平台一个屏幕外 Edge 进程 +
screencast 投屏），不用回滚代码。老架构的代码保留着，就是为了这个。

## 浏览器窗口藏到哪里去了

（以下为回退方案的说明，当前默认内嵌架构下不涉及。）

三个平台的真实浏览器**启动在屏幕外**（`--window-position=-26214,-26214`，实测 Windows 会把
-32000 收敛到 -26214，仍然远在任何显示器之外），窗口尺寸固定 1440×900。

关键不是"移到外面"，而是**移到外面之后还在渲染**：Chromium 会把不可见窗口降频甚至停止绘制，
截图就会一直是同一帧。所以启动参数里额外关掉了遮挡判定：

```
--disable-backgrounding-occluded-windows
--disable-renderer-backgrounding
--disable-features=CalculateNativeWinOcclusion
```

不用 `headless: true` 的原因很简单：headless 的渲染特征、UA、窗口属性都和真实浏览器不同，
Patchright 好不容易抹平的反自动化痕迹会被抹掉，账号被判成机器的风险明显上升。窗口在屏幕外
但进程仍然是"有头"的，反检测能力一点没损失。

### 内嵌画面（托盘 →「浏览器画面」）

客户端开一个独立窗口，把三个平台按标签做成截图流（默认约 1.4 帧/秒），可以：

- **看**：二维码、滑块、页面状态都能直接看；
- **点**：在画面上单击 → 换算成页面 CSS 坐标 → `page.mouse().click()`；
- **拖**：按住拖动 → 转发成分步缓动的拖拽（滑块验证用），只转发人手动作，不自动破解；
- **显示 / 隐藏浏览器**：把真实窗口移回屏幕（`Browser.setWindowBounds`）或再挪回去。

**自动弹出**：点「登录」要扫码、或投递中撞上验证页时，后端会在 `/api/panel/state` 里置
`attention=true`，客户端 3 秒内轮询到就把画面窗口弹出来，并直接停在出事的那个平台。
用户看过后手动关掉会撤掉标记，不会两分钟后再弹一次。

### 投递进行中为什么画面会变慢

投递任务会把平台的 Playwright 线程占满（Playwright 对象不能跨线程用），面板请求不能简单
排进同一个执行器，否则要等整个任务跑完。做法是两条消费路径：

1. 线程空闲 → 入队后踢一脚执行器，立刻执行；
2. 线程忙 → 借 `RiskGuard.sleepInterruptible` 的 1 秒等待切片，顺手把队列消费掉。

所以投递过程中画面会降频到 2 秒一帧（前端收到 HTTP 504 自动退避），验证页等待期间反而能
正常刷新——那正是最需要看画面的时刻。

### 面板接口

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| GET | `/api/panel/state` | 三平台运行状态、当前 URL、是否需要人工介入 |
| GET | `/api/panel/{platform}/shot?quality=62` | JPEG 截图（CSS 像素尺度，与点击坐标 1:1） |
| POST | `/api/panel/{platform}/click` | `{x,y}` 转发点击 |
| POST | `/api/panel/{platform}/drag` | `{fromX,fromY,toX,toY}` 转发拖拽 |
| POST | `/api/panel/{platform}/visible` | `{visible:true}` 移回屏幕 / `false` 移出屏幕 |
| POST | `/api/panel/{platform}/seen` | 撤掉"需要介入"标记 |

状态码：`200` 正常、`409` 浏览器未启动、`504` 平台正忙（前端应降频）、`503` 其他失败。

## 页面是直接显示在客户端里的

浏览器本体仍在屏幕外跑（反检测不变），但用户在客户端里看到的是**CDP 实时帧流**：
`Page.startScreencast` 让 Chromium 一帧一帧推过来，客户端用 EventSource 直接显示，
不再是"每 700ms 截一张图"那种卡顿感。截图、点击、拖动的坐标映射保持不变。

两个实现细节值得记：

- 屏幕外的窗口会被 Chromium 当后台页，screencast 一帧都不推。除了启动参数里的
  `--disable-features=CalculateNativeWinOcclusion`，还要在开流前发
  `Emulation.setFocusEmulationEnabled` + `Page.setWebLifecycleState(active)`；
- `Page.screencastFrameAck` 的 `sessionId` 是**数字**，转字符串会被 CDP 判
  `Invalid parameters`，必须原样转发。

连接建立不起来时自动退回截图轮询，面板不会黑掉。投递任务占着平台线程时帧会变少，
任务停下来的瞬间就恢复。

## 任务栏里那三个 Edge 图标

窗口虽然在屏幕外，Windows 还是会画任务栏图标。用 JNA 给这些窗口加
`WS_EX_TOOLWINDOW`、清 `WS_EX_APPWINDOW`，任务栏和 Alt+Tab 里就都看不到了，
但 CDP 截图和输入照常工作。

怎么认出"哪些 Edge 是我们起的"：只处理**当前 JVM 的后代进程**里的 `msedge.exe`。
不要试图按 `--user-data-dir` 匹配——Windows 上 `ProcessHandle.info().commandLine()`
对别的进程返回空串，一个都匹配不到（`command()` 可执行文件路径倒是能读）。
启动后抹一次，之后每 10 秒巡检，兜住窗口延迟创建和浏览器崩溃重建。

## 运行日志（主窗口底部面板）

日志和投递界面在**同一个窗口**里，上下分屏——盯投递进度的同时就能看到后端在做什么，
不用来回切窗口。

- 展开 / 收起：**Ctrl+Shift+L**，或托盘「运行日志（底部面板）」，或面板右上角的 ×；
- 面板挂在主窗口底部，高度 280px（窗口被拉矮时按 55% 压缩），窗口缩放会自动跟随；
- 启动时加 `--open-logs` 可以直接带着面板起来，排障时省一步；
- 网页顶部导航多了一个「控制台」按钮（只在客户端里出现）：点它展开面板并切到
  **控制台输出**，看的是启动器（npm/tsc/Electron）写进 `launcher.log` 的黑框内容；
  面板里也有「运行日志 / 控制台输出」两个标签可以来回切。

实现上用的是 `WebContentsView` 挂在 `window.contentView` 上，**不是**往网页里注入 DOM：
页面是 Next.js 构建产物，注入的节点随时可能被 React 的重渲染冲掉，原生视图不受页面结构影响。

数据源就是 `%APPDATA%\OfferPilot\logs\client.log`——后端的 stdout/stderr 已经由主进程
全量转写进去了，所以一份文件覆盖"客户端事件 + 后端日志"，不用另开通道。

- 列：时间 / 级别 / 来源 / 内容，INFO 蓝、WARN 黄、ERROR 红、SYNC 青；
- 搜索框按关键字过滤（对整行原文匹配），级别下拉可选「INFO 及以上 / WARN 及以上 / 只看 ERROR」；
- 往上翻会自动停止跟随，底部出现「跳到最新」；点它或滚回底部恢复；
- 「暂停」只停 UI 接收，后台照常记录，恢复时把暂停期间的行一次性补上；
- 「清空视图」不清文件，只是把当前视图清掉；「打开文件」用系统默认程序打开原文件。

三个刻意的选择：

1. **轮询 stat，不用 `fs.watch`**：Windows 上 `fs.watch` 对"持续追加的同一个文件"偶尔丢事件，
   表现是日志面板看着看着就不动了。400ms 一次 `stat` 的开销可以忽略，换来不会静默失效。
2. **写入时剥掉 ANSI 颜色码**：后端 logback pattern 用了 `%clr`，stdout 里是 `\x1b[2m...`。
   这些字节直接落盘后，面板按"时间 + 级别 + 来源"切列会全部错位，记事本打开也是一片乱码。
   渲染层还会再剥一次，兼容磁盘上已有的旧日志。
3. **stdout 断了要能扛住**：`console.log` 写已关闭的管道不会同步抛错，而是把 EPIPE 作为
   stream 的 `error` 事件异步抛出来——没监听就变成 `uncaughtException`，Electron 会弹
   "JavaScript error occurred in the main process" 把客户端卡死。现在给 `process.stdout`
   和 `stderr` 挂了空监听并置灰，异常处理器也改用同步写文件（`logSync`）+ 重入开关，
   避免"处理异常时又写控制台"的递归。

面板收起时立刻停止跟随，不读文件；DOM 最多保留 2000 行，超出从头部裁掉。

## 打包

```bash
cd electron
npm run dist        # 先装配 runtime，再出 NSIS 安装包到 ../release
```

`npm run runtime` 会：

1. 用 `jdeps` 分析 jar 的真实模块依赖，并上一份固定兜底清单；
2. `jlink` 裁出 `runtime/jre`（约 45 MB，含 java.naming / java.sql / jdk.unsupported 等 Spring 必需模块）；
3. 复制本机 `node.exe` 到 `runtime/node/`；
4. 把 `build/libs/offerpilot-*.jar` 复制成 `runtime/offerpilot.jar`（去掉版本号）。

装完后用户机器上**不需要 JDK、不需要 Node.js**，只需要一个 Edge（或改 `-Dofferpilot.browser.channel=chrome`
用 Chrome；都没有时退回 Playwright 自带 Chromium）。

### 打包踩坑：winCodeSign 符号链接

electron-builder 改 exe 图标 / 写版本信息前要解压 `winCodeSign`，包里有两条 macOS 的
`.dylib` 符号链接。Windows 上创建符号链接需要特权，普通账户会直接失败：

```
ERROR: Cannot create symbolic link : 客户端没有所需的特权。
```

两种解法，任选其一：

1. **开启「开发者模式」**（设置 → 系统 → 开发者选项），或**用管理员身份**跑一次打包。之后
   `npm run dist` 直接可用，exe 带自己的图标和版本信息。
2. **跳过 exe 改写**，在当前账户下也能出包：

   ```bash
   npx electron-builder --win --x64 -c.win.signAndEditExecutable=false
   ```

   代价是 exe 仍用 Electron 默认图标，任务栏/开始菜单里显示的是 Electron 的图标。

调试时想打开渲染进程的控制台，打包版需要显式加调试端口：

```bash
./OfferPilot.exe --remote-debugging-port=9555
```

> 注意：如果环境里存在 `ELECTRON_RUN_AS_NODE=1`（某些工具链会设），exe 会被当成 node 执行并
> 立刻退出，命令行还会报 `bad option: --remote-debugging-port=...`。启动前把它清掉即可。

## 路径约定

| 场景 | 只读资源 | 可写工作目录 |
| :--- | :--- | :--- |
| 开发态 | 仓库根目录 | 仓库根目录 |
| 安装包 | `resources/runtime` | `%APPDATA%\OfferPilot\runtime` |

后端用相对路径写 `db/offerpilot.db`、`target/logs/`、`browser-data-*`，所以它的 cwd
必须指向可写目录；安装目录在 Program Files 下时是只读的，这一点不能搞错。

## 与后端的分工

- 主进程不碰业务数据，只做"进程 + 窗口 + 系统集成"。
- 界面完全由后端返回的静态产物渲染，接口仍是 `http://localhost:9527/api/**`，与浏览器版一致。
- 窗口加载 `http://localhost:9527`（不是 127.0.0.1）：前端产物里的 `API_BASE` 是 `localhost`，
  换 host 会让所有接口变成跨域。
- 遮罩窗口通过 `window.offerpilot` 拿到启动状态，业务页面不使用这套 API；
  页面里可以用 `window.offerpilot?.isDesktop` 判断自己跑在客户端里。
