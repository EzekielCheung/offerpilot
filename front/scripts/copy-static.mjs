// 构建 Next.js 静态产物，并同步复制到 offerpilot-py/static
// 用法：node scripts/copy-static.mjs
import { cpSync, existsSync, mkdirSync, rmSync, readdirSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = dirname(fileURLToPath(import.meta.url))
const frontDir = resolve(__dirname, '..')
const outDir = resolve(frontDir, 'out')
const targetDir = resolve(frontDir, '..', 'static')

if (!existsSync(outDir)) {
  console.error('未找到 out/ 目录，请先执行 next build')
  process.exit(1)
}
rmSync(targetDir, { recursive: true, force: true })
mkdirSync(targetDir, { recursive: true })
cpSync(outDir, targetDir, { recursive: true })
console.log('已复制静态产物到', targetDir)
console.log('文件数量:', readdirSync(targetDir).length)
