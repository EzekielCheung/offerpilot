/**
 * 客户端全局常量。
 *
 * 端口不能随便改：后端 application.yaml 里写死 9527，前端构建产物里的
 * API_BASE 也在构建时被烤成 http://localhost:9527。客户端只是复用它们，
 * 所以这里保持一致，改端口要三处一起改。
 */

/**
 * 后端监听端口。
 *
 * 不做成可配置项：application.yaml 里写死 9527，前端产物里的 API_BASE 更是在构建时
 * 就被烤成 http://localhost:9527。这里如果允许环境变量覆盖，页面会去连一个没人监听的端口，
 * 表现是"界面能打开但所有按钮都没反应"，比端口写死更难排查。
 */
export const BACKEND_PORT = 9527

/** 健康检查走 IPv4 回环，避免 localhost 被解析到 ::1 后连不上只监听 IPv4 的 Tomcat */
export const BACKEND_HEALTH_URL = `http://127.0.0.1:${BACKEND_PORT}/actuator/health`

/**
 * 窗口加载的地址必须用 localhost，不能用 127.0.0.1。
 *
 * 前端产物里的接口地址是 http://localhost:9527，如果窗口加载 127.0.0.1，
 * 页面源就变成 127.0.0.1，所有接口请求都成了跨域（host 不同即跨域），
 * 需要后端开 CORS 才能用。用 localhost 加载则页面与接口同源，少一层依赖。
 */
export const PAGE_URL = `http://localhost:${BACKEND_PORT}`

/** 直接落在 Boss 页，根路径要客户端跳转，会闪一下空白 */
export const PAGE_PATH = '/boss'

export const APP_TITLE = 'OfferPilot 职航'

/**
 * Electron 内嵌页面的 CDP 调试端口。
 *
 * 重构后三个平台页面跑在 Electron 的 WebContentsView 里，Java 后端通过
 * connectOverCDP 连上来接管这些页面（原来是一个平台一个独立 Edge 进程）。
 * 固定端口，Java 侧有同名常量，改这里必须两边一起改。
 */
export const CDP_PORT = 9333

/**
 * 伪装成真实 Edge 的 UA。
 *
 * Electron 默认 UA 里带 "Electron/33.x"，Boss 在页面加载阶段就查这个字段：
 * 实测默认 UA 直接被弹 _security_check=1，换成下面这个就只跳正常登录页。
 */
export const EDGE_USER_AGENT =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) ' +
  'Chrome/145.0.3790.0 Safari/537.36 Edg/145.0.0.0'

/** 三个平台在内嵌视图里的落地页 */
export const PLATFORM_URLS: Record<string, string> = {
  boss: 'https://www.zhipin.com/web/geek/jobs',
  liepin: 'https://www.liepin.com/',
  zhilian: 'https://www.zhaopin.com/',
}

/** 后端就绪最长等待时间：首次启动要初始化三个浏览器上下文，留足余量 */
export const BACKEND_READY_TIMEOUT_MS = 180_000

/** 健康检查轮询间隔 */
export const HEALTH_POLL_INTERVAL_MS = 500
