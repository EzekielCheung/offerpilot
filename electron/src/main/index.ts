/**
 * 客户端主进程入口。
 *
 * 启动顺序刻意做成"遮罩先出现、后端后拉起"：用户双击后 300ms 内就能看到窗口，
 * 而不是盯着一个没有任何反馈的桌面。后端就绪后再创建真正的主窗口、关掉遮罩，
 * 这样主窗口的第一帧就是可用界面，不会出现白屏或"连接不上"的错误页。
 */
import { app, BrowserWindow, dialog, Menu } from 'electron'
import { Backend } from './backend'
import { registerIpc } from './ipc'
import { log, logSync, closeLogger } from './logger'
import { resolveDataRoot } from './paths'
import { createTray, type TrayHandle } from './tray'
import {
  createMainWindow,
  createSplash,
  focusOrCreate,
  pushSplashStatus,
} from './windows'

const APP_USER_MODEL_ID = 'com.offerpilot.desktop'

let splash: BrowserWindow | null = null
let mainWindow: BrowserWindow | null = null
let tray: TrayHandle | null = null

const backend = new Backend()
let shuttingDown = false
let shuttingDownStarted = false

function showMainWindow(): void {
  // 启动阶段点托盘/二次启动不该把用户扔到一个连不上后端的错误页，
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
  })

  if (!app.isPackaged) {
    // 生产态没有菜单，留个开发者快捷键，不然想看控制台只能改代码
    win.webContents.on('before-input-event', (event, input) => {
      const isF12 = input.key === 'F12'
      const isInspect = input.control && input.shift && input.key.toLowerCase() === 'i'
      if (isF12 || isInspect) {
        win.webContents.toggleDevTools()
        event.preventDefault()
      }
    })
  }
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

  splash = createSplash()

  backend.on('change', (snapshot) => {
    pushSplashStatus(splash, snapshot)
    tray?.update(snapshot)
  })
  backend.on('crash', handleCrash)

  registerIpc({ backend, showMainWindow, quit: () => void shutdown('ipc') })

  tray = createTray({
    show: showMainWindow,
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
    await backend.start()
    await openMainWindow()
  } catch (err) {
    // 遮罩上已经显示失败原因，这里只补日志，不再弹第二个框打断用户
    log.error('app', `启动失败: ${(err as Error).message}`)
  }
}

app.setAppUserModelId(APP_USER_MODEL_ID)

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
