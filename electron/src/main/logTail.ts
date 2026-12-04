/**
 * 日志跟随器。
 *
 * 数据源是 %APPDATA%\OfferPilot\logs\client.log —— 后端 stdout/stderr 已经由主进程
 * 全量转写进这个文件，所以一份文件就能覆盖"客户端事件 + 后端日志"，不需要再去读
 * target/logs/offerpilot.log 另开一条通道。
 *
 * 用轮询 stat 而不是 fs.watch：Windows 上 fs.watch 对"持续追加的同一个文件"偶尔会丢事件，
 * 表现为日志窗口看着看着就不动了；400ms 一次 stat 的开销可以忽略，换来的是不会静默失效。
 *
 * 只做"追加读取"，不做全文解析：按字节偏移读新增部分，跨块的行先缓存到 remainder。
 * 文件被截断或滚动（size < offset）时当作重置，从头再读。
 */
import { EventEmitter } from 'node:events'
import fs from 'node:fs'

/** 一次最多读多少字节，防止第一次打开时把 8MB 日志整个灌进内存 */
const MAX_CHUNK_BYTES = 512 * 1024

/** 历史回看的字节窗口：够铺满一屏就行 */
const HISTORY_BYTES = 192 * 1024

const POLL_INTERVAL_MS = 400

export class LogTailer extends EventEmitter {
  constructor(private readonly filePath: string) {
    super()
  }

  private offset = 0
  private remainder = ''
  private timer: NodeJS.Timeout | null = null
  private running = false

  /** 开始跟随；重复调用无副作用 */
  start(): void {
    if (this.running) return
    this.running = true
    // 先对齐到文件末尾，避免"打开窗口瞬间把历史又推一遍"（历史由 history() 单独给）
    this.offset = this.size()
    this.remainder = ''
    this.timer = setInterval(() => this.poll(), POLL_INTERVAL_MS)
    this.timer.unref?.()
  }

  stop(): void {
    this.running = false
    if (this.timer) {
      clearInterval(this.timer)
      this.timer = null
    }
  }

  /** 读末尾若干行作为初始内容 */
  history(maxLines = 800): string[] {
    const file = this.filePath
    let size = 0
    try {
      size = fs.statSync(file).size
    } catch {
      return []
    }
    const start = Math.max(0, size - HISTORY_BYTES)
    let text = ''
    try {
      const fd = fs.openSync(file, 'r')
      try {
        const length = size - start
        const buffer = Buffer.alloc(length)
        fs.readSync(fd, buffer, 0, length, start)
        text = buffer.toString('utf8')
      } finally {
        fs.closeSync(fd)
      }
    } catch {
      return []
    }
    const lines = text.split(/\r?\n/)
    // 从中间截断时第一行大概率是残缺的，直接丢掉
    if (start > 0) lines.shift()
    return lines.filter((line) => line.length > 0).slice(-maxLines)
  }

  private size(): number {
    try {
      return fs.statSync(this.filePath).size
    } catch {
      return 0
    }
  }

  private poll(): void {
    const file = this.filePath
    let size = 0
    try {
      size = fs.statSync(file).size
    } catch {
      return
    }

    // 文件被清空 / 滚动 / 换了个新文件
    if (size < this.offset) {
      this.offset = 0
      this.remainder = ''
      this.emit('reset')
    }
    if (size === this.offset) return

    const start = this.offset
    const end = Math.min(size, start + MAX_CHUNK_BYTES)
    let text = ''
    try {
      const fd = fs.openSync(file, 'r')
      try {
        const length = end - start
        const buffer = Buffer.alloc(length)
        fs.readSync(fd, buffer, 0, length, start)
        text = buffer.toString('utf8')
      } finally {
        fs.closeSync(fd)
      }
    } catch {
      return
    }

    this.offset = end

    const combined = this.remainder + text
    const parts = combined.split(/\r?\n/)
    // 最后一段可能还没写完整，留到下一次
    this.remainder = parts.pop() ?? ''

    const lines = parts.filter((line) => line.length > 0)
    if (lines.length > 0) {
      this.emit('lines', lines)
    }

    // 这一轮被 MAX_CHUNK_BYTES 截断了，说明积压很多，立刻再读一轮
    if (end < size) {
      this.poll()
    }
  }
}
