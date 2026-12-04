/** 平台标签栏的 IPC 桥接 */
import { ipcMain } from 'electron'
import { showPlatform, describePlatformViews, getPlatformWindow } from './platformWindow'
import type { Platform } from './platformWindow'

export function registerPlatformIpc(): void {
  ipcMain.handle('platform:switch', (_event, platform: Platform) => {
    showPlatform(platform)
    return true
  })

  ipcMain.handle('platform:views', () => describePlatformViews())

  ipcMain.handle('platform:show-window', () => {
    const win = getPlatformWindow()
    if (win && !win.isDestroyed()) {
      win.show()
      win.focus()
    }
    return true
  })
}
