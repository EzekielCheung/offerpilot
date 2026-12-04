/**
 * 客户端主进程入口。
 *
 * 启动顺序刻意做成"遮罩先出现、后端后拉起"：用户双击后 300ms 内就能看到窗口，
 * 而不是盯着一个没有任何反馈的桌面。后端就绪后再创建真正的主窗口、关掉遮罩，
 * 这样主窗口的第一帧就是可用界面，不会出现白屏或"连接不上"的错误页。
 */
import { app, BrowserWindow, dialog, Menu, WebContentsView } from 'electron'
import { Backend } from './backend'
import { BACKEND_PORT, CDP_PORT } from './constants'
import { registerIpc } from './ipc'
import {
  createPlatformWindow,
  describePlatformViews,
  getPlatformWindow,
  installSpoofedUserAgent,
  showPlatform,
  type Platform,
} from './platformWindow'
import { registerPlatformIpc } from './platformIpc'
import { LogTailer } from './logTail'
import { log, logSync, closeLogger } from './logger'
import { resolveDataRoot, clientLogFile, launcherLogFile } from './paths'
import { createTray, type TrayHandle } from './tray'
import {
  createLogView,
  createMainWindow,
  createPanelWindow,
  createSplash,
  focusOrCreate,
  pushSplashStatus,
} from './windows'

const APP_USER_MODEL_ID = 'com.offerpilot.desktop'

let splash: BrowserWindow | null = null
let mainWindow: BrowserWindow | null = null
let panelWindow: BrowserWindow | null = null
let tray: TrayHandle | null = null

/** 日志面板：挂在主窗口底部的原生视图，跟投递界面同屏 */
let logView: WebContentsView | null = null
let logDrawerOpen = false
/** 展开高度（像素）；窗口太矮时按比例压缩，避免把小窗口挤没 */
const LOG_DRAWER_HEIGHT = 280

const logTailer = new LogTailer(clientLogFile())
/** 启动器（npm/tsc/Electron）的控制台输出，网页上点「控制台」时看的就是它 */
const launcherTailer = new LogTailer(launcherLogFile())

/** 自动弹画面的节流：按平台记，避免一个平台的弹窗压住另一个平台的求助 */
const autoOpenedAt = new Map<string, number>()
let attentionTimer: NodeJS.Timeout | null = null

const backend = new Backend()
let shuttingDown = false
let shuttingDownStarted = false

/** 打开画面窗口时由哪个平台触发，关窗时用它撤掉"需要介入"标记 */
let panelOpenedFor: string | null = null

/** 打开（或聚焦）浏览器画面窗口；platform 指定初始停在哪个标签 */
function openPanelWindow(platform?: string): void {
  focusOrCreate(
    () => panelWindow,
    () => {
      const win = createPanelWindow(platform)
      panelWindow = win
      panelOpenedFor = platform ?? null

      win.webContents.on('did-fail-load', (_e, code, desc, url) => {
        log.error('panel', `画面窗口加载失败 code=${code} ${desc} ${url}`)
      })

      win.on('closed', () => {
        log.info('panel', '画面窗口已关闭')
        panelWindow = null
        // 用户看过后主动关掉，就别再自动弹回来；否则每 2 分钟弹一次很烦。
        // 撤掉标记后，下次再出现登录/验证还会重新提示。
        const openedFor = panelOpenedFor
        panelOpenedFor = null
        if (openedFor) {
          fetch(`http://127.0.0.1:${BACKEND_PORT}/api/panel/${openedFor}/seen`, {
            method: 'POST',
            signal: AbortSignal.timeout(2000),
          }).catch(() => {
            // 后端已停也不影响关窗
          })
        }
      })

      log.info('panel', '已打开浏览器画面窗口')
      return win
    },
  )
}

/**
 * 日志面板贴在主窗口底部。
 *
 * 高度取固定值，但窗口被拉得很矮时按 55% 压缩，避免面板把小窗口的投递界面挤没。
 * 每次窗口尺寸变化都要重算，否则最大化/还原后位置会错。
 */
function layoutLogDrawer(): void {
  if (!logDrawerOpen || !logView || !mainWindow || mainWindow.isDestroyed()) return
  const { width, height } = mainWindow.getContentBounds()
  const panelHeight = Math.max(140, Math.min(LOG_DRAWER_HEIGHT, Math.round(height * 0.55)))
  logView.setBounds({ x: 0, y: height - panelHeight, width, height: panelHeight })
}

/** 展开底部日志面板；已展开则只聚焦。source=launcher 时切到启动器输出 */
function openLogDrawer(source: 'client' | 'launcher' = 'client'): void {
  if (!mainWindow || mainWindow.isDestroyed()) {
    return
  }
  if (!logView) {
    logView = createLogView(source)
    registerShortcuts(logView.webContents)
    logView.webContents.on('destroyed', () => {
      logView = null
      logDrawerOpen = false
    })
  }
  if (!logDrawerOpen) {
    // addChildView 只能加一次，重复加会抛异常
    mainWindow.contentView.addChildView(logView)
    logDrawerOpen = true
    logTailer.start()
    launcherTailer.start()
    log.info('app', '已展开底部日志面板')
  }
  if (source !== 'client') {
    logView.webContents.send('logs:source', source)
  }
  layoutLogDrawer()
  mainWindow.focus()
}

/** 收起底部日志面板（保留视图实例，下次展开更快） */
function closeLogDrawer(): void {
  if (!logView || !mainWindow || mainWindow.isDestroyed()) return
  if (logDrawerOpen) {
    mainWindow.contentView.removeChildView(logView)
    logDrawerOpen = false
    log.info('app', '已收起底部日志面板')
  }
  logTailer.stop()
  launcherTailer.stop()
}

function toggleLogDrawer(): void {
  if (logDrawerOpen) {
    closeLogDrawer()
  } else {
    openLogDrawer()
  }
}

/**
 * 键盘快捷键。主窗口和日志面板各挂一份：焦点在哪个视图，按键就落在哪个 webContents 上，
 * 只挂主窗口的话，用户点进日志面板后就再也按不出 Ctrl+Shift+L 了。
 */
function registerShortcuts(contents: Electron.WebContents): void {
  contents.on('before-input-event', (event, input) => {
    const key = input.key.toLowerCase()
    if (input.control && input.shift && key === 'l') {
      toggleLogDrawer()
      event.preventDefault()
      return
    }
    // Ctrl+1/2/3 切换平台；没有平台窗口时先建一个
    if (input.control && ['1', '2', '3'].includes(key)) {
      const win = createPlatformWindow()
      win.focus()
      showPlatform((['boss', 'liepin', 'zhilian'] as Platform[])[Number(key) - 1])
      event.preventDefault()
      return
    }
    if (app.isPackaged) return

    // 开发态额外留一个开控制台的快捷键，不然想看 DevTools 只能改代码
    if (input.key === 'F12' || (input.control && input.shift && key === 'i')) {
      contents.toggleDevTools()
      event.preventDefault()
    }
  })
}

/**
 * 盯住"需要用户介入"的信号：点登录要扫码、撞上验证页要人过。
 *
 * 浏览器在屏幕外，没人看得到二维码和滑块，所以这两种情况必须把画面窗口自己弹出来，
 * 否则用户只会看到一个卡住的任务。节流 2 分钟：他关掉窗口说明暂时不想处理，
 * 不要每 3 秒再弹一次。
 */
function startAttentionWatch(): void {
  if (attentionTimer) return
  attentionTimer = setInterval(async () => {
    if (backend.snapshot().phase !== 'ready') return
    try {
      const res = await fetch(`http://127.0.0.1:${BACKEND_PORT}/api/panel/state`, {
        signal: AbortSignal.timeout(2000),
      })
      if (!res.ok) return
      const state = (await res.json()) as Record<string, { attention?: boolean }>
      const hot = Object.entries(state).find(([, info]) => info?.attention)
      if (!hot) return
      if (panelWindow && !panelWindow.isDestroyed()) return
      const platform = hot[0]
      if (Date.now() - (autoOpenedAt.get(platform) ?? 0) < 120_000) return
      autoOpenedAt.set(platform, Date.now())
      log.info('panel', `${platform} 需要人工处理（登录二维码或验证页），自动打开画面窗口`)
      openPanelWindow(platform)
    } catch {
      // 后端忙或还没就绪，下一轮再试
    }
  }, 3000)
  attentionTimer.unref?.()
}

function showMainWindow(): void {  // 启动阶段点托盘/二次启动不该把用户扔到一个连不上后端的错误页，
  // 这时把遮罩拉到前台，让进度继续可见。
  if (backend.snapshot().phase !== 'ready') {
    if (splash && !splash.isDestroyed()) {
      splash.show()
      splash.focus()
    }
    return
  }

  focusOrCreate(
    () => mainWindow,
    () => {
      openMainWindow().catch((err) => log.error('app', `打开主窗口失败: ${err.message}`))
      return mainWindow as BrowserWindow
    },
  )
}

/**
 * 统一的退出流程。
 *
 * 刻意不走 app.quit()：实测在渲染进程正等待 IPC 返回时调用 app.quit()，
 * 主进程会卡在"关窗握手"里，之后的 before-quit / 定时器都不再推进，
 * 结果是 java 被杀掉、窗口没关、进程留在后台——用户再双击只会撞上单实例锁。
 * 所以这里自己做：停后端 → 销毁托盘 → flush 日志 → app.exit()，全程有超时兜底。
 */
async function shutdown(reason: string): Promise<void> {
  if (shuttingDownStarted) return
  shuttingDownStarted = true
  shuttingDown = true
  logSync('app', `开始退出（来源: ${reason}）`)

  if (attentionTimer) {
    clearInterval(attentionTimer)
    attentionTimer = null
  }
  logTailer.stop()
  launcherTailer.stop()

  const force = setTimeout(() => {
    logSync('app', '退出流程超过 9 秒，强制结束')
    try {
      tray?.destroy()
    } catch {
      // 托盘可能已经销毁
    }
    app.exit(0)
  }, 9000)
  force.unref?.()

  try {
    await Promise.race([
      backend.stop(),
      new Promise((resolve) => setTimeout(resolve, 7000)),
    ])
    logSync('app', '后端进程已处理完毕')
  } catch (err) {
    logSync('app', `停止后端失败: ${(err as Error).message}`)
  }

  clearTimeout(force)
  log.info('app', '本地服务已停止，退出')
  try {
    tray?.destroy()
  } catch {
    // 同上
  }
  await closeLogger()
  logSync('app', '调用 app.exit(0)')
  app.exit(0)
}

async function openMainWindow(): Promise<void> {
  if (mainWindow && !mainWindow.isDestroyed()) {
    if (mainWindow.isMinimized()) mainWindow.restore()
    mainWindow.show()
    mainWindow.focus()
    return
  }

  const win = createMainWindow({ isQuitting: () => shuttingDown })
  mainWindow = win

  win.once('ready-to-show', () => {
    if (splash && !splash.isDestroyed()) {
      splash.destroy()
      splash = null
    }
  })
  win.on('closed', () => {
    mainWindow = null
    // 主界面没了，附属窗口也没有存在的意义；一起关掉，让 window-all-closed 正常触发退出
    if (panelWindow && !panelWindow.isDestroyed()) panelWindow.close()
    // 这里不能用 closeLogDrawer()：它依赖 mainWindow，而上面刚把 mainWindow 置空，
    // 会直接 return，尾随定时器和视图就漏掉了
    logTailer.stop()
    launcherTailer.stop()
    logDrawerOpen = false
    if (logView) {
      logView.webContents.close()
      logView = null
    }
  })
  // 最大化 / 还原 / 手动拉窗口都要重算面板位置
  win.on('resize', layoutLogDrawer)

  // Ctrl+Shift+L 开/收底部日志面板：生产态没有菜单，托盘之外得留一个能按到的入口
  registerShortcuts(win.webContents)
}

function handleCrash(reason: string): void {
  if (shuttingDown) return
  const tail = logTail()
  log.error('app', `后端异常: ${reason}`)
  const choice = dialog.showMessageBoxSync({
    type: 'error',
    title: '本地服务已停止',
    message: 'OfferPilot 的本地服务意外退出，界面已无法使用。',
    detail: `${reason}\n\n${tail}`.slice(0, 1200),
    buttons: ['重新启动服务', '退出'],
    defaultId: 0,
    cancelId: 1,
    noLink: true,
  })
  if (choice === 0) {
    backend
      .restart()
      .then(() => openMainWindow())
      .catch((err) => log.error('app', `重启失败: ${err.message}`))
  } else {
    void shutdown('crash-dialog')
  }
}

/** 崩溃对话框里带一段最近日志，省得用户还得自己去翻文件 */
function logTail(): string {
  const snapshot = backend.snapshot()
  return snapshot.error ? `最近日志：\n${snapshot.error}` : ''
}

async function bootstrap(): Promise<void> {
  log.info('app', `OfferPilot 客户端启动 v${app.getVersion()}（packaged=${app.isPackaged}）`)
  log.info('app', `数据目录: ${resolveDataRoot()}`)

  Menu.setApplicationMenu(null)

  // UA 必须在任何页面加载前伪装好，否则 Boss 在首帧就查到 Electron 字样并弹验证页
  installSpoofedUserAgent()
  registerPlatformIpc()

  splash = createSplash()

  backend.on('change', (snapshot) => {
    pushSplashStatus(splash, snapshot)
    tray?.update(snapshot)
  })
  backend.on('crash', handleCrash)

  registerIpc({
    backend,
    showMainWindow,
    openPanel: openPanelWindow,
    logsHistory: (limit) => logTailer.history(limit),
    launcherHistory: (limit) => launcherTailer.history(limit),
    openLauncherLog: () => openLogDrawer('launcher'),
    closeLogs: closeLogDrawer,
    quit: () => void shutdown('ipc'),
  })

  // 增量推给日志面板；面板收起来时尾随已停，不用推送
  logTailer.on('lines', (lines: string[]) => {
    if (logDrawerOpen && logView) {
      logView.webContents.send('logs:lines', lines)
    }
  })
  launcherTailer.on('lines', (lines: string[]) => {
    if (logDrawerOpen && logView) {
      logView.webContents.send('logs:launcher-lines', lines)
    }
  })

  tray = createTray({
    show: showMainWindow,
    openPanel: () => {
      const win = createPlatformWindow()
      win.focus()
    },
    openLogs: toggleLogDrawer,
    restart: () => {
      backend
        .restart()
        .then(() => openMainWindow())
        .catch((err) => log.error('app', `手动重启失败: ${err.message}`))
    },
    quit: () => void shutdown('tray'),
  })
  tray.update(backend.snapshot())

  try {
    // 先把三个内嵌页面建好并开 CDP 端口，后端启动时才能连上来认领页面
    createPlatformWindow()
    await backend.start()
    await openMainWindow()
    if (OPEN_LOGS_ON_START) openLogDrawer()
    startAttentionWatch()
  } catch (err) {
    // 遮罩上已经显示失败原因，这里只补日志，不再弹第二个框打断用户
    log.error('app', `启动失败: ${(err as Error).message}`)
  }
}

/** 带 --open-logs 启动时，主窗口出来后直接展开底部日志面板（排障用） */
const OPEN_LOGS_ON_START = process.argv.includes('--open-logs')

app.setAppUserModelId(APP_USER_MODEL_ID)

/*
 * CDP 调试端口必须在 app ready 之前开。Java 后端靠它连进来接管三个平台页面——
 * 这是"页面真正跑在客户端里"和原来"屏幕外 Edge + 投屏"的分界线。
 * 只在 127.0.0.1 监听，不暴露到局域网。
 */
app.commandLine.appendSwitch('remote-debugging-port', String(CDP_PORT))
app.commandLine.appendSwitch('remote-debugging-address', '127.0.0.1')

/*
 * 主进程里漏网的异常不该弹 Electron 那个"JavaScript error occurred"对话框：
 * 一旦弹出来，整个客户端就卡在模态框上，后端还在跑而界面完全没反应。
 *
 * 注意这里用 logSync（同步写文件）而不是 log.error：后者会写 console，
 * 如果异常本身就来自 stdout 管道断裂，就会"处理异常 → 再抛异常"地递归下去。
 * 再加一个重入开关兜底，保证处理链本身绝不会套娃。
 */
let handlingFatal = false

process.on('uncaughtException', (err) => {
  if (handlingFatal) return
  handlingFatal = true
  try {
    logSync('app', `未捕获异常: ${err instanceof Error ? err.stack ?? err.message : String(err)}`)
  } catch {
    // 日志本身也写不了就只能放弃
  } finally {
    handlingFatal = false
  }
})

process.on('unhandledRejection', (reason) => {
  try {
    logSync('app', `未处理的 Promise 拒绝: ${reason instanceof Error ? reason.stack ?? reason.message : String(reason)}`)
  } catch {
    // 同上
  }
})

const gotLock = app.requestSingleInstanceLock()
if (!gotLock) {
  // 已经有实例在跑，交给它处理（second-instance 会把窗口拉到前台）
  app.quit()
} else {
  app.on('second-instance', () => showMainWindow())

  app.whenReady().then(bootstrap).catch((err) => {
    log.error('app', `初始化失败: ${(err as Error).message}`)
    dialog.showErrorBox('OfferPilot 启动失败', (err as Error).message)
    app.exit(1)
  })

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0 && backend.snapshot().phase === 'ready') {
      openMainWindow()
    }
  })

  app.on('window-all-closed', () => {
    // 客户端没有"留在后台"的语义：关掉窗口就该把后端一起收掉
    void shutdown('window-all-closed')
  })

  app.on('before-quit', (event) => {
    if (shuttingDownStarted) return
    event.preventDefault()
    void shutdown('before-quit')
  })
}
