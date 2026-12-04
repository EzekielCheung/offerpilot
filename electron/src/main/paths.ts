/**
 * 路径解析。
 *
 * 客户端有两个"工作目录"概念，必须分清：
 *   1. resourcesDir —— 只读的程序资源（jar、patchright driver、JRE），打包后在
 *      resources/runtime 下，安装目录里不可写；
 *   2. dataRoot     —— 后端进程的 cwd，必须可写。后端用相对路径写
 *      `db/offerpilot.db`、`target/logs/`、`browser-data-<平台>-edge/`，
 *      这些全部落在这里。
 *
 * 开发态直接把 dataRoot 指到仓库根目录，和 `启动服务.bat` 跑出来的目录结构一致，
 * 省掉一次 27MB 的 driver 拷贝；打包态落 %APPDATA%/<产品名>/runtime。
 */
import { app } from 'electron'
import fs from 'node:fs'
import path from 'node:path'

export const isDev = !app.isPackaged

/** 仓库根目录：electron/dist/main -> electron/dist -> electron -> 根 */
export const projectRoot = path.resolve(__dirname, '..', '..', '..')

/** 打包后的只读资源根（electron-builder extraResources 落点） */
const resourcesRoot = path.join(process.resourcesPath, 'runtime')

function existsFile(p: string | undefined | null): p is string {
  if (!p) return false
  try {
    return fs.statSync(p).isFile()
  } catch {
    return false
  }
}

function existsDir(p: string): boolean {
  try {
    return fs.statSync(p).isDirectory()
  } catch {
    return false
  }
}

/** 在 PATH 里找一个可执行文件（Windows 下补 .exe） */
function findInPath(exe: string): string | null {
  const exts = process.platform === 'win32' ? (path.extname(exe) ? [''] : ['.exe', '.cmd', '.bat']) : ['']
  for (const entry of (process.env.PATH ?? '').split(path.delimiter)) {
    const dir = entry.trim().replace(/^"|"$/g, '')
    if (!dir) continue
    for (const ext of exts) {
      const candidate = path.join(dir, exe + ext)
      if (existsFile(candidate)) return candidate
    }
  }
  return null
}

/** 扫一个父目录下的子目录，取第一个满足判定的（用于 Eclipse Adoptium 那种带版本号的目录名） */
function findChildDir(parent: string, predicate: (name: string) => boolean): string | null {
  try {
    for (const name of fs.readdirSync(parent)) {
      if (predicate(name)) {
        const full = path.join(parent, name)
        if (existsDir(full)) return full
      }
    }
  } catch {
    // 目录不存在或没权限，直接跳过
  }
  return null
}

/** 开发态找 JDK。顺序与 启动客户端.ps1 保持一致：显式配置 > 常见安装路径 > PATH */
export function resolveJavaExe(): string | null {
  if (app.isPackaged) {
    const bundled = path.join(resourcesRoot, 'jre', 'bin', 'java.exe')
    return existsFile(bundled) ? bundled : null
  }

  const fromHome = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java.exe') : null
  if (existsFile(fromHome)) return fromHome

  const explicit = [
    'E:\\Git_doc\\jdk-21',
    'D:\\tools\\JDK21',
    'C:\\Program Files\\Java\\jdk-21',
    'C:\\Program Files\\Java\\jdk-21.0.13',
  ]
  for (const base of explicit) {
    const candidate = path.join(base, 'bin', 'java.exe')
    if (existsFile(candidate)) return candidate
  }

  // Adoptium 的目录名带小版本号：jdk-21.0.13.9-hotspot
  for (const parent of ['C:\\Program Files\\Eclipse Adoptium', 'C:\\Program Files\\Java']) {
    const dir = findChildDir(parent, (name) => /^jdk-?21/i.test(name))
    if (dir) {
      const candidate = path.join(dir, 'bin', 'java.exe')
      if (existsFile(candidate)) return candidate
    }
  }

  return findInPath('java')
}

/** 找 Node：patchright driver 自己不带 node，得靠外部可执行文件来跑 cli.js */
export function resolveNodeExe(): string | null {
  if (app.isPackaged) {
    const bundled = path.join(resourcesRoot, 'node', 'node.exe')
    return existsFile(bundled) ? bundled : null
  }

  const common = [
    path.join(process.env.ProgramFiles ?? 'C:\\Program Files', 'nodejs', 'node.exe'),
    path.join(process.env['ProgramFiles(x86)'] ?? 'C:\\Program Files (x86)', 'nodejs', 'node.exe'),
    path.join(process.env.LOCALAPPDATA ?? '', 'Programs', 'nodejs', 'node.exe'),
  ]
  for (const candidate of common) {
    if (existsFile(candidate)) return candidate
  }
  return findInPath('node')
}

/** 找后端 jar：开发态扫 build/libs，打包态用重命名后的固定文件名 */
export function resolveJar(): string | null {
  if (app.isPackaged) {
    const bundled = path.join(resourcesRoot, 'offerpilot.jar')
    return existsFile(bundled) ? bundled : null
  }
  const libs = path.join(projectRoot, 'build', 'libs')
  try {
    const jars = fs
      .readdirSync(libs)
      .filter((name) => name.startsWith('offerpilot-') && name.endsWith('.jar'))
      .sort()
    if (jars.length === 0) return null
    return path.join(libs, jars[jars.length - 1])
  } catch {
    return null
  }
}

/** patchright driver 目录，判定标准是里面有 package/cli.js */
export function resolveDriverDir(): string | null {
  const candidates = app.isPackaged
    ? [path.join(resourcesRoot, 'patchright-driver')]
    : [path.join(projectRoot, 'build', 'patchright-driver'), path.join(projectRoot, 'patchright-driver')]

  for (const dir of candidates) {
    if (existsFile(path.join(dir, 'package', 'cli.js'))) return dir
  }
  return null
}

/** 后端进程的 cwd，同时也是所有运行时数据的根 */
export function resolveDataRoot(): string {
  if (!app.isPackaged) return projectRoot
  return path.join(app.getPath('userData'), 'runtime')
}

/** 客户端自身日志（后端自身日志在 <dataRoot>/target/logs/offerpilot.log） */
export function clientLogFile(): string {
  return path.join(app.getPath('userData'), 'logs', 'client.log')
}

/**
 * 无窗口启动器把 npm/tsc/Electron 的控制台输出重定向到这里。
 * 打包后没有启动器脚本，这个文件不会存在，面板里会显示"暂无输出"。
 */
export function launcherLogFile(): string {
  return app.isPackaged
    ? path.join(app.getPath('userData'), 'logs', 'launcher.log')
    : path.join(projectRoot, 'electron', 'launcher.log')
}

/** 后端的日志文件，供托盘「查看后端日志」打开 */
export function backendLogFile(): string {
  return path.join(resolveDataRoot(), 'target', 'logs', 'offerpilot.log')
}

/** 启动前把需要的目录建出来，避免后端因为 cwd 不存在直接失败 */
export function ensureDataDirs(): void {
  const root = resolveDataRoot()
  for (const sub of ['', 'db', 'target', 'target/logs']) {
    fs.mkdirSync(path.join(root, sub), { recursive: true })
  }
  fs.mkdirSync(path.dirname(clientLogFile()), { recursive: true })
}
