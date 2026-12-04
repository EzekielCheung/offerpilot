/**
 * 预加载脚本：主进程能力的唯一暴露面。
 *
 * contextIsolation + sandbox 均为开启状态，渲染进程拿不到 require / Node API，
 * 只能通过这里显式暴露的这几个方法做事。加载的是本地后端的网页，
 * 所以这份 API 也要按"不可信页面"的假设来设计——不暴露任意文件读写、不暴露 exec。
 */
import { contextBridge, ipcRenderer } from 'electron'

export interface BootstrapStatus {
  phase: 'stopped' | 'starting' | 'ready' | 'failed'
  port: number
  pid: number | null
  startedAt: number | null
  reused: boolean
  message: string
  error?: string
}

const api = {
  /** 网页里可以据此判断自己跑在桌面客户端里 */
  isDesktop: true,
  platform: process.platform,

  info: () => ipcRenderer.invoke('app:info'),
  getStatus: (): Promise<BootstrapStatus> => ipcRenderer.invoke('backend:status'),
  restart: (): Promise<{ ok: boolean; error?: string }> => ipcRenderer.invoke('backend:restart'),
  showMain: () => ipcRenderer.invoke('app:show-main'),
  quit: () => ipcRenderer.invoke('app:quit'),
  openBackendLog: () => ipcRenderer.invoke('app:open-backend-log'),
  openClientLog: () => ipcRenderer.invoke('app:open-client-log'),
  openDataDir: () => ipcRenderer.invoke('app:open-data-dir'),

  /** 启动阶段的状态推送；返回取消订阅函数 */
  onBootstrap: (callback: (status: BootstrapStatus) => void): (() => void) => {
    const handler = (_event: unknown, status: BootstrapStatus) => callback(status)
    ipcRenderer.on('bootstrap:status', handler)
    return () => ipcRenderer.removeListener('bootstrap:status', handler)
  },

  /** 日志面板：先取一段历史，再订阅增量 */
  logsHistory: (limit = 800): Promise<string[]> => ipcRenderer.invoke('logs:history', limit),
  onLogLines: (callback: (lines: string[]) => void): (() => void) => {
    const handler = (_event: unknown, lines: string[]) => callback(lines)
    ipcRenderer.on('logs:lines', handler)
    return () => ipcRenderer.removeListener('logs:lines', handler)
  },
  /** 收起底部日志面板（面板里的 × 按钮） */
  closeLogDrawer: () => ipcRenderer.invoke('logs:close'),

  /** 平台标签栏：切换内嵌页面 */
  switchPlatform: (platform: string): Promise<boolean> => ipcRenderer.invoke('platform:switch', platform),
  onPlatformChanged: (callback: (platform: string) => void): (() => void) => {
    const handler = (_event: unknown, platform: string) => callback(platform)
    ipcRenderer.on('platform:changed', handler)
    return () => ipcRenderer.removeListener('platform:changed', handler)
  },

  /** 启动器控制台输出（页面顶部第五个按钮用） */
  openLauncherLog: () => ipcRenderer.invoke('logs:open-launcher'),
  launcherHistory: (limit = 800): Promise<string[]> => ipcRenderer.invoke('logs:launcher-history', limit),
  onLauncherLogLines: (callback: (lines: string[]) => void): (() => void) => {
    const handler = (_event: unknown, lines: string[]) => callback(lines)
    ipcRenderer.on('logs:launcher-lines', handler)
    return () => ipcRenderer.removeListener('logs:launcher-lines', handler)
  },
  /** 主进程要求切到某个日志来源 */
  onLogSource: (callback: (source: string) => void): (() => void) => {
    const handler = (_event: unknown, source: string) => callback(source)
    ipcRenderer.on('logs:source', handler)
    return () => ipcRenderer.removeListener('logs:source', handler)
  },
}

contextBridge.exposeInMainWorld('offerpilot', api)

export type OfferPilotApi = typeof api
