/**
 * 构建后处理：把 src/renderer 下的静态文件拷到 dist。
 * tsc 只处理 .ts，splash.html 这种资源得自己搬。
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const root = path.resolve(here, '..')
const from = path.join(root, 'src', 'renderer')
const to = path.join(root, 'dist', 'renderer')

fs.mkdirSync(to, { recursive: true })
for (const entry of fs.readdirSync(from)) {
  fs.copyFileSync(path.join(from, entry), path.join(to, entry))
}
console.log(`[copy-assets] ${fs.readdirSync(to).length} 个文件已复制到 dist/renderer`)
