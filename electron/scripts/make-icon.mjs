/**
 * 用 Electron 自己把 assets/icon.svg 栅格化成 512x512 PNG。
 *
 * 项目里没有安装 sharp / canvas 这类图形库，为了一个图标引一坨原生依赖不值当；
 * 而 Electron 本来就能渲染 SVG —— 开一个离屏窗口把 SVG 画出来再截屏，
 * 得到的 PNG 交给 electron-builder，它会自动转成 .ico。
 *
 * 用法：
 *   npx electron scripts/make-icon.mjs
 */
import { app, BrowserWindow } from 'electron'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const root = path.resolve(here, '..')
const SIZE = 512

app.disableHardwareAcceleration()

app.whenReady().then(async () => {
  const svg = fs.readFileSync(path.join(root, 'assets', 'icon.svg'), 'utf8')
  const scaled = svg
    .replace('<svg', `<svg width="${SIZE}" height="${SIZE}"`)
    .replace('viewBox="0 0 48 48"', 'viewBox="0 0 48 48" preserveAspectRatio="xMidYMid meet"')

  const win = new BrowserWindow({
    width: SIZE,
    height: SIZE,
    show: false,
    frame: false,
    transparent: true,
    backgroundColor: '#00000000',
    webPreferences: { offscreen: false },
  })

  const html = `<!doctype html><html><body style="margin:0;background:transparent;overflow:hidden">${scaled}</body></html>`
  await win.loadURL(`data:text/html;charset=utf-8,${encodeURIComponent(html)}`)
  await new Promise((resolve) => setTimeout(resolve, 400))

  const image = await win.webContents.capturePage({ x: 0, y: 0, width: SIZE, height: SIZE })
  const png = image.toPNG()
  const out = path.join(root, 'assets', 'icon.png')
  fs.writeFileSync(out, png)
  console.log(`[icon] 已生成 ${out} (${(png.length / 1024).toFixed(1)} KB)`)

  app.exit(0)
})
