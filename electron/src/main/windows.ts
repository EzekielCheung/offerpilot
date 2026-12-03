/**
 * 窗口管理：启动遮罩 + 主窗口。
 *
 * 主窗口不做无边框自绘——自绘标题栏要自己实现最小化/最大化/拖拽/双击还原/贴边分屏，
 * 在 Windows 上还要处理高 DPI 与 Snap Layouts，收益为负。这里保留原生窗体，
 * 只把菜单栏藏掉，观感就是普通桌面软件。
 */
import { app, BrowserWindow, Menu, screen, shell } from 'electron'
import fs from 'node:fs'
import path from 'node:path'
import { APP_TITLE, BACKEND_PORT, PAGE_PATH, PAGE_URL } from './constants'
import { log } from './logger'
import type { BackendSnapshot } from './backend'

interface WindowState {
  width: number
  height: number
  x?: number
  y?: number
  maximized?: boolean
}

const DEFAULT_STATE: WindowState = { width: 1440, height: 920 }
const MIN_WIDTH = 1120
const MIN_HEIGHT = 720

function stateFile(): string {
  return path.join(app.getPath('userData'), 'window-state.json')
}

function loadWindowState(): WindowState {
  try {
    const parsed = JSON.parse(fs.readFileSync(stateFile(), 'utf8')) as WindowState
    // 显示器可能被拔掉或换分辨率，位置落在可视区域外就回落到默认居中
    if (parsed.x != null && parsed.y != null) {
      const visible = screen.getAllDisplays().some((display) => {
        const { x, y, width, height } = display.workArea
        return parsed.x! >= x && parsed.y! >= y && parsed.x! < x + width && parsed.y! < y + height
      })
      if (!visible) {
        parsed.x = undefined
        parsed.y = undefined
      }
    }
    return { ...DEFAULT_STATE, ...parsed }
  } catch {
    return { ...DEFAULT_STATE }
  }
}

function saveWindowState(win: BrowserWindow): void {
  try {
    if (win.isDestroyed() || win.isMinimized()) return
    const maximized = win.isMaximized()
    // 最大化时 getBounds 返回的是最大化后的尺寸，存普通态边界才不会被撑满下一次启动
    const bounds = maximized ? win.getNormalBounds() : win.getBounds()
    fs.writeFileSync(stateFile(), JSON.stringify({ ...bounds, maximized }, null, 2), 'utf8')
  } catch (err) {
    log.warn('window', `保存窗口位置失败: ${(err as Error).message}`)
  }
}

export function createSplash(): BrowserWindow {  const splash = new BrowserWindow({
    width: 460,
    height: 300,
    frame: false,
    resizable: false,
    show: true,
    backgroundColor: '#0f172a',
    roundedCorners: true,
    webPreferences: {
      preload: path.join(__dirname, '..', 'preload', 'index.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  })
  splash.loadFile(path.join(__dirname, '..', 'renderer', 'splash.html'))
  return splash
}

export function pushSplashStatus(splash: BrowserWindow | null, snapshot: BackendSnapshot): void {
  if (!splash || splash.isDestroyed()) return
  splash.webContents.send('bootstrap:status', snapshot)
}

export function createMainWindow(options: { isQuitting: () => boolean }): BrowserWindow {
  const state = loadWindowState()

  Menu.setApplicationMenu(null)

  const win = new BrowserWindow({
    width: state.width,
    height: state.height,
    x: state.x,
    y: state.y,
    minWidth: MIN_WIDTH,
    minHeight: MIN_HEIGHT,
    show: false,
    title: APP_TITLE,
    backgroundColor: '#ffffff',
    autoHideMenuBar: true,
    icon: path.join(__dirname, '..', '..', 'assets', 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, '..', 'preload', 'index.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      spellcheck: false,
    },
  })

  if (state.maximized) win.maximize()

  // 首帧画完再显示，避免白色空窗闪一下
  win.once('ready-to-show', () => {
    win.show()
    win.focus()
  })

  win.on('close', () => saveWindowState(win))

  // 站内链接留在窗口内，站外链接交给系统默认浏览器
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (url.startsWith(PAGE_URL)) return { action: 'allow' }
    if (/^https?:\/\//i.test(url)) shell.openExternal(url)
    return { action: 'deny' }
  })

  win.webContents.on('will-navigate', (event, url) => {
    if (url.startsWith(PAGE_URL) || url.startsWith('file://')) return
    event.preventDefault()
    if (/^https?:\/\//i.test(url)) shell.openExternal(url)
  })

  // 渲染进程崩溃就重载，但必须封顶：退出过程中渲染进程被强杀不属于"崩溃"，
  // 无脑 reload 会变成每秒十几次的重载风暴，日志直接把磁盘写满。
  let reloads = 0
  win.webContents.on('render-process-gone', (_event, details) => {
    if (options.isQuitting() || details.reason === 'clean-exit') return
    if (reloads >= 3) {
      log.error('window', `渲染进程连续退出（${details.reason}），停止自动重载`)
      return
    }
    reloads += 1
    log.error('window', `渲染进程退出（${details.reason}），第 ${reloads} 次重载`)
    if (!win.isDestroyed()) win.reload()
  })

  win.loadURL(`${PAGE_URL}${PAGE_PATH}`).catch((err) => {
    log.error('window', `加载界面失败: ${err.message}`)
  })

  return win
}

/**
 * 「浏览器画面」窗口。
 *
 * 三个平台的真实浏览器都在屏幕外，用户在这里看截图流、点鼠标。
 * 这是纯本地页面（file://），只通过 fetch 打本地后端的 /api/panel/*，
 * 所以不需要 preload —— 少一个注入面。
 */
export function createPanelWindow(platform?: string): BrowserWindow {
  const win = new BrowserWindow({
    width: 1060,
    height: 800,
    minWidth: 780,
    minHeight: 540,
    title: '浏览器画面 · OfferPilot',
    backgroundColor: '#f7f9fc',
    autoHideMenuBar: true,
    icon: path.join(__dirname, '..', '..', 'assets', 'icon.png'),
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  })

  win.loadFile(path.join(__dirname, '..', 'renderer', 'panel.html'), {
    // platform 决定打开时停在哪个标签：登录/验证弹窗必须直接落在出事的那个平台，
    // 否则用户还要自己在三个标签里找一遍
    query: { port: String(BACKEND_PORT), ...(platform ? { platform } : {}) },
  })

  return win
}

/**
 * 「运行日志」窗口。
 *
 * 数据不从这里注入：主进程的 LogTailer 会监听 client.log 的追加，命中后通过
 * 'logs:lines' 推给这个窗口。窗口关掉时主进程停止跟随，避免白白读文件。
 */
export function createLogWindow(): BrowserWindow {
  const win = new BrowserWindow({
    width: 1120,
    height: 760,
    minWidth: 820,
    minHeight: 480,
    title: '运行日志 · OfferPilot',
    backgroundColor: '#0f172a',
    autoHideMenuBar: true,
    icon: path.join(__dirname, '..', '..', 'assets', 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, '..', 'preload', 'index.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  })

  win.loadFile(path.join(__dirname, '..', 'renderer', 'logs.html'))
  return win
}

export function focusOrCreate(getWindow: () => BrowserWindow | null, create: () => BrowserWindow): void {
  const existing = getWindow()
  if (existing && !existing.isDestroyed()) {
    if (existing.isMinimized()) existing.restore()
    existing.show()
    existing.focus()
    return
  }
  create()
}
