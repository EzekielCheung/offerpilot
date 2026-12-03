/**
 * 客户端日志。
 *
 * 后端进程的 stdout/stderr 会被重定向到这里，所以这份日志同时承担
 * "控制台"的角色——没有黑框窗口之后，出问题只能靠它定位。
 * 单文件超过 8MB 滚动一份 .1，避免长期运行把磁盘写满。
 */
import fs from 'node:fs'
import path from 'node:path'
import { app } from 'electron'
import { clientLogFile } from './paths'

const MAX_BYTES = 8 * 1024 * 1024

/** 是否还要往 stdout 写。打包后的 GUI 程序没有控制台，写了只会制造噪声和 EPIPE */
const consoleEnabled = (): boolean => !process.env.OFFERPILOT_QUIET && !app.isPackaged

/**
 * stdout 是否已经断了。
 *
 * <p>这里踩过一次坑：{@code console.log} 写一个已关闭的管道**不会同步抛错**，
 * Node 是把 EPIPE 作为 stream 的 'error' 事件异步抛出来的，没监听就变成 uncaughtException。
 * 只在调用处 try/catch 包一层根本挡不住。</p>
 *
 * <p>更糟的是当时的 uncaughtException 处理器自己也在写 console.log，
 * 于是"异常 → 记日志 → 再异常"无限递归，日志文件几分钟刷了几千行。</p>
 *
 * <p>正确做法是先给两个流挂上空监听并置灰：此后 EPIPE 只会安静地进到这里，
 * 不会再冒到 uncaughtException。</p>
 */
let consoleBroken = false

function guardConsoleStreams(): void {
  const swallow = () => {
    consoleBroken = true
  }
  try {
    process.stdout?.on('error', swallow)
  } catch {
    // 没有 stdout（纯 GUI 启动）时忽略
  }
  try {
    process.stderr?.on('error', swallow)
  } catch {
    // 同上
  }
}

guardConsoleStreams()

function safeConsole(line: string): void {
  if (consoleBroken || !consoleEnabled()) return
  try {
    console.log(line)
  } catch {
    // 管道已断，静默丢弃：文件日志才是唯一可信来源
    consoleBroken = true
  }
}

/**
 * ANSI 颜色转义。
 *
 * 后端控制台的 logback pattern 用了 %clr，stdout 里是 {@code \x1b[2m...\x1b[0;39m}。
 * 这些字节直接落进日志文件后，日志窗口按"时间 + 级别 + 类名"切列会全部错位，
 * 而且用记事本打开也是一片乱码。这里在写入前统一剥掉——颜色信息对文件本来就没意义。
 */
const ANSI_ESCAPE = /\x1b\[[0-9;]*[A-Za-z]/g

export function stripAnsi(text: string): string {
  return text.replace(ANSI_ESCAPE, '')
}

let stream: fs.WriteStream | null = null
let currentSize = 0

function rotate(file: string): void {
  try {
    const stat = fs.statSync(file)
    if (stat.size < MAX_BYTES) {
      currentSize = stat.size
      return
    }
    // Windows 上 rename 到已存在的目标会直接失败，旧的滚动文件先删掉
    try {
      fs.unlinkSync(`${file}.1`)
    } catch {
      // 不存在就无所谓
    }
    fs.renameSync(file, `${file}.1`)
    currentSize = 0
  } catch {
    currentSize = 0
  }
}

function ensureStream(): fs.WriteStream | null {
  if (stream) return stream
  try {
    const file = clientLogFile()
    fs.mkdirSync(path.dirname(file), { recursive: true })
    rotate(file)
    stream = fs.createWriteStream(file, { flags: 'a', encoding: 'utf8' })
    stream.on('error', () => {
      stream = null
    })
    return stream
  } catch {
    return null
  }
}

function write(level: string, scope: string, message: string): void {
  const line = `${new Date().toISOString()} ${level.padEnd(5)} [${scope}] ${message}`
  // 开发态保留控制台输出，方便 `npm run dev` 时直接看
  safeConsole(line)
  const target = ensureStream()
  if (!target) return
  target.write(`${line}\n`)
  currentSize += Buffer.byteLength(line) + 1
  if (currentSize >= MAX_BYTES) {
    stream?.end()
    stream = null
    currentSize = 0
  }
}

export const log = {
  info: (scope: string, message: string) => write('INFO', scope, message),
  warn: (scope: string, message: string) => write('WARN', scope, message),
  error: (scope: string, message: string) => write('ERROR', scope, message),
  /** 后端原样输出，不再加时间戳前缀（它自己带了） */
  raw: (scope: string, message: string) => {
    const clean = stripAnsi(message)
    safeConsole(`[${scope}] ${clean}`)
    ensureStream()?.write(`${clean}\n`)
  },
}

/**
 * 同步写一行日志。
 *
 * 退出流程里不能用上面的异步 stream：一旦主进程卡在某个原生调用上，
 * 事件循环不再推进，缓冲里的最后几行（恰好是"卡在哪一步"的证据）会全丢。
 * appendFileSync 是同步的，返回就已经落盘。
 */
export function logSync(scope: string, message: string): void {
  const line = `${new Date().toISOString()} SYNC  [${scope}] ${message}`
  safeConsole(line)
  try {
    ensureLogDir()
    fs.appendFileSync(clientLogFile(), `${line}\n`)
  } catch {
    // 日志写不进去也不能影响退出
  }
}

function ensureLogDir(): void {
  fs.mkdirSync(path.dirname(clientLogFile()), { recursive: true })
}

export function closeLogger(): Promise<void> {
  return new Promise((resolve) => {
    const target = stream
    stream = null
    if (!target) {
      resolve()
      return
    }
    // 必须等 end 回调：紧接着 app.exit() 会直接掐掉进程，
    // 还在缓冲里的最后几行（正好是"退出"这类关键日志）会丢
    target.end(() => resolve())
  })
}
