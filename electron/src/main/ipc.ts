/**
 * 渲染进程可调用的主进程能力。
 *
 * 界面本身是后端返回的网页，它不需要感知 Electron；这套 IPC 主要给启动遮罩用，
 * 另外向前端暴露一个 `window.offerpilot.isDesktop` 标记，方便将来在网页里
 * 按"桌面客户端"环境做差异化展示（例如隐藏"在浏览器打开"之类的提示）。
 */
import { app, ipcMain, shell } from 'electron'
import type { Backend } from './backend'
import { backendLogFile, clientLogFile, resolveDataRoot } from './paths'
import { log } from './logger'

export interface IpcContext {
  backend: Backend
  showMainWindow: () => void
  openPanel: () => void
  /** 读日志文件末尾若干行（日志面板展开时先铺一屏历史） */
  logsHistory: (limit: number) => string[]
  /** 启动器控制台输出（黑框的内容） */
  launcherHistory: (limit: number) => string[]
  /** 网页上的「控制台」按钮：展开面板并切到启动器输出 */
  openLauncherLog: () => void
  /** 收起底部日志面板 */
  closeLogs: () => void
  /** 走主进程统一的退出流程（停后端 + 落日志），不要直接调 app.quit() */
  quit: () => void
}

export function registerIpc(ctx: IpcContext): void {
  ipcMain.handle('backend:status', () => ctx.backend.snapshot())

  ipcMain.handle('backend:restart', async () => {
    try {
      await ctx.backend.restart()
      ctx.showMainWindow()
      return { ok: true }
    } catch (err) {
      return { ok: false, error: (err as Error).message }
    }
  })

  ipcMain.handle('app:open-backend-log', () => shell.openPath(backendLogFile()))
  ipcMain.handle('app:open-client-log', () => shell.openPath(clientLogFile()))
  ipcMain.handle('app:open-data-dir', () => shell.openPath(resolveDataRoot()))

  ipcMain.handle('app:show-main', () => {
    ctx.showMainWindow()
    return true
  })

  ipcMain.handle('app:open-panel', () => {
    ctx.openPanel()
    return true
  })

  ipcMain.handle('logs:history', (_event, limit: number) => ctx.logsHistory(Number(limit) || 800))
  ipcMain.handle('logs:launcher-history', (_event, limit: number) =>
    ctx.launcherHistory(Number(limit) || 800),
  )

  ipcMain.handle('logs:open-launcher', () => {
    ctx.openLauncherLog()
    return true
  })

  ipcMain.handle('logs:close', () => {
    ctx.closeLogs()
    return true
  })

  ipcMain.handle('app:quit', () => {
    log.info('ipc', '渲染进程请求退出')
    ctx.quit()
    return true
  })

  ipcMain.handle('app:info', () => ({
    version: app.getVersion(),
    electron: process.versions.electron,
    chrome: process.versions.chrome,
    node: process.versions.node,
    platform: process.platform,
    arch: process.arch,
    packaged: app.isPackaged,
  }))
}
