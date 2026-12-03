/**
 * 后端进程管理（Electron 主进程侧的 sidecar 控制器）。
 *
 * 职责：
 *   - 启动前判断 9527 上是不是已经有一个健康的后端（复用而不是重复起）；
 *   - 用 java.exe + windowsHide 拉起 jar（控制台窗口不可见，但 stdout 被我们接管）；
 *   - 轮询 /actuator/health 直到就绪，把每行输出写进客户端日志；
 *   - 退出时按进程树杀掉后端（taskkill /T），避免 Tomcat 线程和 node 驱动残留；
 *   - 运行中后端意外退出要能被上层感知，而不是留一个白屏窗口。
 */
import { execFile, spawn, type ChildProcess } from 'node:child_process'
import { EventEmitter } from 'node:events'
import net from 'node:net'
import path from 'node:path'
import {
  BACKEND_HEALTH_URL,
  BACKEND_PORT,
  BACKEND_READY_TIMEOUT_MS,
  HEALTH_POLL_INTERVAL_MS,
} from './constants'
import { log } from './logger'
import {
  ensureDataDirs,
  resolveDataRoot,
  resolveDriverDir,
  resolveJar,
  resolveJavaExe,
  resolveNodeExe,
} from './paths'

export type BackendPhase = 'stopped' | 'starting' | 'ready' | 'failed'

export interface BackendSnapshot {
  phase: BackendPhase
  port: number
  pid: number | null
  startedAt: number | null
  reused: boolean
  message: string
  error?: string
}

const delay = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

/** 端口是否已被监听（不看是不是我们的服务） */
function isPortOpen(port: number, timeoutMs = 600): Promise<boolean> {
  return new Promise((resolve) => {
    const socket = new net.Socket()
    const finish = (result: boolean) => {
      socket.destroy()
      resolve(result)
    }
    socket.setTimeout(timeoutMs)
    socket.once('connect', () => finish(true))
    socket.once('timeout', () => finish(false))
    socket.once('error', () => finish(false))
    socket.connect(port, '127.0.0.1')
  })
}

/** 打健康检查接口，确认 9527 上的确实是本项目的后端 */
async function isHealthy(): Promise<boolean> {
  try {
    const res = await fetch(BACKEND_HEALTH_URL, { signal: AbortSignal.timeout(2500) })
    if (!res.ok) return false
    const body = await res.text()
    return body.includes('"status"') && body.includes('UP')
  } catch {
    return false
  }
}

export class Backend extends EventEmitter {
  private child: ChildProcess | null = null
  private phase: BackendPhase = 'stopped'
  private message = '未启动'
  private error: string | undefined
  private startedAt: number | null = null
  private reused = false
  private stopping = false

  /** 最近若干行输出，进程崩掉时用来解释原因 */
  private readonly recent: string[] = []

  snapshot(): BackendSnapshot {
    return {
      phase: this.phase,
      port: BACKEND_PORT,
      pid: this.child?.pid ?? null,
      startedAt: this.startedAt,
      reused: this.reused,
      message: this.message,
      error: this.error,
    }
  }

  private setPhase(phase: BackendPhase, message: string, error?: string): void {
    this.phase = phase
    this.message = message
    this.error = error
    this.emit('change', this.snapshot())
  }

  async start(): Promise<void> {
    if (this.phase === 'starting' || this.phase === 'ready') return

    this.error = undefined
    this.reused = false
    this.setPhase('starting', '正在检查本地服务…')
    ensureDataDirs()

    // 1) 端口已有服务：是自家的就复用，别重复起一份（会抢 profile 目录）
    if (await isPortOpen(BACKEND_PORT)) {
      if (await isHealthy()) {
        this.reused = true
        this.startedAt = Date.now()
        log.warn('backend', `端口 ${BACKEND_PORT} 已有健康的后端在运行，直接复用（关闭客户端不会杀掉它）`)
        this.setPhase('ready', '已连接正在运行的本地服务')
        return
      }
      const msg = `端口 ${BACKEND_PORT} 被其他程序占用，无法启动本地服务。请关闭占用该端口的程序后重试。`
      log.error('backend', msg)
      this.setPhase('failed', '端口被占用', msg)
      throw new Error(msg)
    }

    // 2) 准备可执行文件与资源
    const jar = resolveJar()
    if (!jar) {
      const msg = '没有找到后端 jar（build/libs/offerpilot-*.jar），请先在项目根目录执行 gradlew bootJar。'
      log.error('backend', msg)
      this.setPhase('failed', '缺少后端程序', msg)
      throw new Error(msg)
    }
    const java = resolveJavaExe()
    if (!java) {
      const msg = '没有找到 JDK 21（javaw/java）。开发态请设置 JAVA_HOME，或把 jdk-21 放到项目同级目录。'
      log.error('backend', msg)
      this.setPhase('failed', '缺少 Java 运行时', msg)
      throw new Error(msg)
    }
    const driverDir = resolveDriverDir()
    const node = resolveNodeExe()
    if (!driverDir) {
      log.warn('backend', '没找到 patchright driver，后端会退回官方 driver-bundle，反检测能力下降')
    } else if (!node) {
      log.warn('backend', '没找到 node 可执行文件，patchright driver 可能起不来（后端会报 Playwright 初始化失败）')
    }

    const dataRoot = resolveDataRoot()
    const args = [
      '-Xms256m',
      '-Xmx1024m',
      // 中文日志在 GBK 控制台会乱码；这里固定 UTF-8 并统一按 UTF-8 解码
      '-Dfile.encoding=UTF-8',
      '-Dstdout.encoding=UTF-8',
      '-Dstderr.encoding=UTF-8',
      // 客户端自己开窗口，禁止后端再去拉起系统浏览器
      '-Dapp.open-browser=false',
      ...(driverDir ? [`-Dplaywright.cli.dir=${driverDir}`] : []),
      '-jar',
      jar,
      // 只监听回环：这套界面没有任何鉴权，能驱动用户已登录的招聘账号，
      // 默认绑 0.0.0.0 等于把它暴露给同一局域网。浏览器版是历史行为，客户端不该沿用。
      '--server.address=127.0.0.1',
    ]

    log.info('backend', `启动后端: ${java} ${args.join(' ')}`)
    log.info('backend', `工作目录: ${dataRoot}`)

    const env: NodeJS.ProcessEnv = {
      ...process.env,
      // driver 目录里不带 node，必须显式告知；顺带避免 playwright 去下载浏览器
      PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD: '1',
      ...(node ? { PLAYWRIGHT_NODEJS_PATH: node } : {}),
    }

    this.stopping = false
    this.recent.length = 0
    const child = spawn(java, args, {
      cwd: dataRoot,
      env,
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    this.child = child
    this.startedAt = Date.now()

    const pipe = (chunk: Buffer) => {
      const text = chunk.toString('utf8')
      for (const line of text.split(/\r?\n/)) {
        const trimmed = line.trimEnd()
        if (!trimmed) continue
        this.recent.push(trimmed)
        if (this.recent.length > 120) this.recent.shift()
        log.raw('backend', trimmed)
        // 用日志里的关键节点推进启动提示，让等待过程有反馈
        if (trimmed.includes('Tomcat started on port')) {
          this.setPhase('starting', '本地服务已监听，正在初始化浏览器…')
        } else if (trimmed.includes('Started OfferPilotApplication')) {
          this.setPhase('starting', '本地服务已就绪，正在打开界面…')
        }
      }
    }
    child.stdout?.on('data', pipe)
    child.stderr?.on('data', pipe)

    child.on('error', (err) => {
      log.error('backend', `后端进程启动失败: ${err.message}`)
      this.setPhase('failed', '后端启动失败', err.message)
      this.emit('crash', err.message)
    })

    child.on('exit', (code, signal) => {
      const wasStopping = this.stopping
      this.child = null
      log.warn('backend', `后端进程退出: code=${code} signal=${signal}`)
      if (wasStopping) {
        this.setPhase('stopped', '已停止')
        return
      }
      if (this.phase !== 'failed') {
        const tail = this.recent.slice(-8).join('\n')
        this.setPhase('failed', `后端进程意外退出（code=${code}）`, tail)
        this.emit('crash', `后端进程意外退出（code=${code}）`)
      }
    })

    // 3) 等健康检查通过
    const deadline = Date.now() + BACKEND_READY_TIMEOUT_MS
    while (Date.now() < deadline) {
      if (this.phase === 'failed') throw new Error(this.error ?? '后端启动失败')
      if (await isHealthy()) {
        log.info('backend', `后端已就绪，耗时 ${((Date.now() - (this.startedAt ?? Date.now())) / 1000).toFixed(1)}s`)
        this.setPhase('ready', '本地服务已就绪')
        return
      }
      await delay(HEALTH_POLL_INTERVAL_MS)
    }

    const msg = `后端在 ${Math.round(BACKEND_READY_TIMEOUT_MS / 1000)} 秒内没有就绪，已放弃等待。请查看后端日志排查。`
    log.error('backend', msg)
    this.setPhase('failed', '启动超时', msg)
    await this.stop()
    throw new Error(msg)
  }

  async stop(): Promise<void> {
    if (this.reused) {
      // 复用的是别处启动的进程，不该由我们杀掉
      this.reused = false
      this.setPhase('stopped', '已断开连接')
      return
    }
    const child = this.child
    if (!child || child.pid == null) {
      this.setPhase('stopped', '已停止')
      return
    }

    this.stopping = true
    const pid = child.pid
    log.info('backend', `正在停止后端进程树 pid=${pid}`)

    try {
      if (process.platform === 'win32') {
        // /T 连同 Tomcat 的线程池与 node 驱动子进程一起结束；/F 强制，避免挂在验证页时不响应
        await new Promise<void>((resolve) => {
          execFile('taskkill', ['/pid', String(pid), '/t', '/f'], { windowsHide: true }, (err) => {
            if (err) log.warn('backend', `taskkill 返回: ${err.message}`)
            resolve()
          })
        })
      } else {
        child.kill('SIGTERM')
      }
    } catch (err) {
      log.warn('backend', `结束进程失败: ${(err as Error).message}`)
    }

    // 不依赖 'exit' 事件：它要等 stdio 关闭，子进程如果被强杀且句柄被子孙进程继承，
    // 事件可能迟迟不来，退出流程就卡死在这里。直接轮询 exitCode 更可控。
    const deadline = Date.now() + 5000
    while (child.exitCode === null && child.signalCode === null && Date.now() < deadline) {
      await new Promise((resolve) => setTimeout(resolve, 100))
    }
    if (child.exitCode === null && child.signalCode === null) {
      log.warn('backend', `进程 ${pid} 在 5 秒内没有退出，放弃等待`)
    } else {
      log.info('backend', `后端进程已退出 code=${child.exitCode} signal=${child.signalCode}`)
    }

    this.child = null
    this.phase = 'stopped'
    this.message = '已停止'
    this.emit('change', this.snapshot())
  }

  async restart(): Promise<void> {
    log.info('backend', '收到重启请求')
    await this.stop()
    await this.start()
  }
}
