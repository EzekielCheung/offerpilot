/**
 * 系统托盘。
 *
 * 关掉窗口 = 退出程序（后端也会被一起停掉），所以托盘不是"最小化到托盘"的入口，
 * 而是常驻状态显示 + 快捷操作：踢后端重启、直奔日志、打开数据目录。
 */
import { Menu, Tray, nativeImage } from 'electron'
import path from 'node:path'
import type { BackendSnapshot } from './backend'
import { backendLogFile, clientLogFile, resolveDataRoot } from './paths'
import { shell } from 'electron'

export interface TrayActions {
  show: () => void
  openPanel: () => void
  openLogs: () => void
  restart: () => void
  quit: () => void
}

export interface TrayHandle {
  update: (snapshot: BackendSnapshot) => void
  destroy: () => void
}

const PHASE_LABEL: Record<BackendSnapshot['phase'], string> = {
  stopped: '本地服务已停止',
  starting: '本地服务启动中…',
  ready: '本地服务运行中',
  failed: '本地服务异常',
}

export function createTray(actions: TrayActions): TrayHandle {
  const iconPath = path.join(__dirname, '..', '..', 'assets', 'icon.png')
  const image = nativeImage.createFromPath(iconPath).resize({ width: 16, height: 16 })
  const tray = new Tray(image.isEmpty() ? nativeImage.createEmpty() : image)
  tray.setToolTip('OfferPilot 职航')

  const render = (snapshot: BackendSnapshot) => {
    const menu = Menu.buildFromTemplate([
      { label: '打开 OfferPilot', click: actions.show },
      { label: '浏览器画面（扫码 / 验证）', click: () => actions.openPanel() },
      { label: '运行日志（底部面板）', click: () => actions.openLogs() },
      { label: PHASE_LABEL[snapshot.phase], enabled: false },
      {
        label: `端口 ${snapshot.port}${snapshot.pid ? ` · PID ${snapshot.pid}` : ''}`,
        enabled: false,
      },
      { type: 'separator' },
      { label: '重启本地服务', click: actions.restart, enabled: snapshot.phase !== 'starting' },
      { label: '打开数据目录', click: () => shell.openPath(resolveDataRoot()) },
      { label: '查看后端日志', click: () => shell.openPath(backendLogFile()) },
      { label: '查看客户端日志', click: () => shell.openPath(clientLogFile()) },
      { type: 'separator' },
      { label: '退出', click: actions.quit },
    ])
    tray.setContextMenu(menu)
    tray.setToolTip(`OfferPilot 职航 · ${PHASE_LABEL[snapshot.phase]}`)
  }

  tray.on('click', actions.show)
  tray.on('double-click', actions.show)

  return {
    update: render,
    destroy: () => tray.destroy(),
  }
}
