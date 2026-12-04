/**
 * 三平台内嵌窗口。
 *
 * 重构后的核心变化：三个招聘页面不再是屏幕外的独立 Edge 进程，而是真正跑在
 * Electron 里的 WebContentsView，用户通过顶部的平台标签切换。
 *
 * Java 后端通过 CDP 连到这个 Electron 进程（见 CDP_PORT），按 URL 找到三个 page，
 * 之后所有投递逻辑都在这些 page 上执行——页面是原生渲染的，没有截图帧流。
 */
import { BrowserWindow, session, WebContentsView } from 'electron'
import path from 'node:path'
import { CDP_PORT, EDGE_USER_AGENT, PLATFORM_URLS, APP_TITLE } from './constants'
import { log } from './logger'

const PLATFORMS = ['boss', 'liepin', 'zhilian'] as const
export type Platform = (typeof PLATFORMS)[number]

let platformWindow: BrowserWindow | null = null
const views = new Map<Platform, WebContentsView>()
let activePlatform: Platform = 'boss'

/** 让 UA 全局生效：必须在任何页面加载之前设置 */
export function installSpoofedUserAgent(): void {
  session.defaultSession.setUserAgent(EDGE_USER_AGENT)
  log.info('window', `已伪装 UA 为真实 Edge（${EDGE_USER_AGENT.slice(-24)}…）`)
}

function platformLabel(platform: Platform): string {
  return platform === 'boss' ? 'BOSS直聘' : platform === 'liepin' ? '猎聘' : '智联招聘'
}

/** 只显示当前平台，其它视图移到窗口外（不销毁，保住登录态和滚动位置） */
export function showPlatform(platform: Platform): void {
  if (!PLATFORMS.includes(platform)) return
  activePlatform = platform

  const win = platformWindow
  if (!win || win.isDestroyed()) return
  const { width, height } = win.getContentBounds()

  for (const [name, view] of views) {
    if (name === platform) {
      view.setBounds({ x: 0, y: 0, width, height })
    } else {
      // 移到窗口外，避免隐藏视图继续抢渲染资源
      view.setBounds({ x: -10000, y: -10000, width: 1, height: 1 })
    }
  }

  win.setTitle(`${APP_TITLE} · ${platformLabel(platform)}`)
  if (!win.webContents.isDestroyed()) {
    win.webContents.send('platform:changed', platform)
  }
}

export function createPlatformWindow(): BrowserWindow {
  if (platformWindow && !platformWindow.isDestroyed()) {
    platformWindow.show()
    platformWindow.focus()
    return platformWindow
  }

  const win = new BrowserWindow({
    width: 1440,
    height: 900,
    minWidth: 900,
    minHeight: 600,
    title: `${APP_TITLE} · ${platformLabel(activePlatform)}`,
    backgroundColor: '#ffffff',
    autoHideMenuBar: true,
    icon: path.join(__dirname, '..', '..', 'assets', 'icon.png'),
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  })

  // 顶部一条细标签栏：纯本地 HTML，点击时通知主进程切换视图
  win.loadFile(path.join(__dirname, '..', 'renderer', 'platform-tabs.html'))

  for (const platform of PLATFORMS) {
    const view = new WebContentsView({
      webPreferences: {
        contextIsolation: true,
        nodeIntegration: false,
        sandbox: true,
      },
    })
    views.set(platform, view)
    win.contentView.addChildView(view)

    view.webContents.on('did-finish-load', () => {
      log.info('window', `[${platform}] 页面加载完成: ${view.webContents.getURL().slice(0, 80)}`)
    })
    view.webContents.on('did-fail-load', (_event, code, desc) => {
      log.warn('window', `[${platform}] 页面加载失败 ${code}: ${desc}`)
    })

    // 关键：不要在这里直接加载招聘站。页面一加载就会触发站点风控探测，
    // 而此时 Cookie 还没注入（Cookie 在数据库里，由 Java 连上 CDP 后注入）。
    // 用一个带平台标识的空白页：Java 靠 URL 里的标记认领 page，再导航到目标站。
    view.webContents.loadURL(
      `data:text/html,<title>offerpilot-${platform}</title><body style="background:%23fff"></body>`
    )
  }

  win.on('resize', () => showPlatform(activePlatform))
  win.on('closed', () => {
    views.clear()
    platformWindow = null
  })

  platformWindow = win
  showPlatform(activePlatform)
  log.info('window', `三平台内嵌窗口已创建，CDP 端口 ${CDP_PORT}`)
  return win
}

export function getPlatformWindow(): BrowserWindow | null {
  return platformWindow
}

/** 给 Java 侧用：把三个 view 的 webContents id 和 URL 打出来，便于核对 */
export function describePlatformViews(): Array<{ platform: string; id: number; url: string }> {
  return PLATFORMS.map((platform) => {
    const view = views.get(platform)
    return {
      platform,
      id: view?.webContents.id ?? 0,
      url: view && !view.webContents.isDestroyed() ? view.webContents.getURL() : '',
    }
  })
}
