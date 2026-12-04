'use client'

import Link from 'next/link'
import { usePathname } from 'next/navigation'
import { useEffect, useState } from 'react'
import { BiBriefcase, BiSearch, BiUserCircle, BiMoon, BiSun, BiGroup, BiTerminal } from 'react-icons/bi'
import { motion } from 'framer-motion'
import { useTheme } from 'next-themes'
import { API_BASE } from '@/lib/api'
import BrandMark from './BrandMark'

/**
 * 桌面客户端注入的桥接 API。浏览器版没有这个对象，
 * 所以「控制台」按钮只在客户端里出现——它看的是客户端启动器的输出。
 */
declare global {
  interface Window {
    offerpilot?: {
      isDesktop?: boolean
      openLauncherLog?: () => void
    }
  }
}

/**
 * 顶部导航条。
 * 相比左侧大侧栏：内容区拿到全宽，横向排布的平台切换在宽屏下更容易扫读；
 * 平台项之间用竖分隔线分组，弱化层级感。
 */
const NAV_ITEMS = [
  { href: '/boss', icon: BiBriefcase, label: 'Boss直聘' },
  { href: '/liepin', icon: BiSearch, label: '猎聘' },
  { href: '/zhilian', icon: BiUserCircle, label: '智联招聘' },
  { href: '/accounts', icon: BiGroup, label: '账号管理' },
]

export default function TopNav() {
  const pathname = usePathname()
  const { theme, setTheme } = useTheme()
  const [mounted, setMounted] = useState(false)
  const [isDesktop, setIsDesktop] = useState(false)
  const [health, setHealth] = useState<'up' | 'degraded' | 'down' | 'unknown'>('unknown')

  useEffect(() => {
    setMounted(true)
    // 桥接对象是预加载脚本注入的，服务端渲染时拿不到，必须等客户端挂载后再判断
    setIsDesktop(typeof window !== 'undefined' && !!window.offerpilot?.isDesktop)
  }, [])

  useEffect(() => {
    let interval: NodeJS.Timeout | null = null
    const check = async () => {
      const baseUrl = process.env.API_BASE_URL || `${API_BASE}`
      const controller = new AbortController()
      const timeout = setTimeout(() => controller.abort(), 3000)
      try {
        let res = await fetch(`${baseUrl}/api/health`, { signal: controller.signal })
        if (res.status === 404) {
          res = await fetch(`${baseUrl}/actuator/health`, { signal: controller.signal })
        }
        if (!res.ok) throw new Error(`status ${res.status}`)
        const data = await res.json()
        const statusRaw = (data.status || data.state || '').toString().toUpperCase()
        if (statusRaw === 'UP' || statusRaw === 'HEALTHY') setHealth('up')
        else if (statusRaw === 'DEGRADED' || statusRaw === 'WARN') setHealth('degraded')
        else setHealth('down')
      } catch {
        setHealth('unknown')
      } finally {
        clearTimeout(timeout)
      }
    }
    check()
    interval = setInterval(check, 30000)
    return () => {
      if (interval) clearInterval(interval)
    }
  }, [])

  const healthDot = {
    up: 'bg-teal-400',
    degraded: 'bg-amber-400',
    down: 'bg-rose-500',
    unknown: 'bg-slate-500',
  }[health]

  return (
    <header className="sticky top-0 z-50 bg-[#0F1719]/95 dark:bg-[#0A1012]/95 backdrop-blur-md border-b border-teal-500/15">
      <div className="flex items-center gap-2 h-16 px-6">
        {/* 品牌 */}
        <Link href="/boss" className="flex items-center gap-2.5 shrink-0 mr-2">
          <BrandMark size={32} />
          <div className="hidden sm:block">
            <span className="text-[15px] font-semibold text-white leading-none tracking-tight">
              OfferPilot
            </span>
            <span className="ml-1.5 text-[11px] text-teal-300/70 tracking-[0.15em]">职航</span>
          </div>
        </Link>

        {/* 分隔 */}
        <span className="hidden sm:block h-6 w-px bg-white/10 mr-1" />

        {/* 导航项 */}
        <nav className="flex items-center gap-1 overflow-x-auto no-scrollbar">
          {NAV_ITEMS.map((item, index) => {
            const Icon = item.icon
            const isActive = pathname === item.href
            return (
              <motion.div
                key={item.href}
                initial={{ opacity: 0, y: -6 }}
                animate={{ opacity: 1, y: 0 }}
                transition={{ delay: 0.04 * index + 0.1, duration: 0.25 }}
              >
                <Link
                  href={item.href}
                  className={`
                    relative flex items-center gap-1.5 px-3 py-2 rounded-md text-[13px] whitespace-nowrap transition-colors duration-200
                    ${isActive
                      ? 'text-white bg-teal-400/10'
                      : 'text-slate-400 hover:text-slate-200 hover:bg-white/[0.04]'
                    }
                  `}
                >
                  <Icon className={`text-base ${isActive ? 'text-teal-300' : ''}`} />
                  <span className={isActive ? 'font-medium' : ''}>{item.label}</span>
                  {isActive && (
                    <span className="absolute left-3 right-3 -bottom-[5px] h-0.5 rounded bg-teal-400" />
                  )}
                </Link>
              </motion.div>
            )
          })}
          {isDesktop && (
            <motion.div
              initial={{ opacity: 0, y: -6 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ delay: 0.04 * NAV_ITEMS.length + 0.1, duration: 0.25 }}
            >
              <button
                onClick={() => window.offerpilot?.openLauncherLog?.()}
                title="查看启动器控制台输出"
                className="relative flex items-center gap-1.5 px-3 py-2 rounded-md text-[13px] whitespace-nowrap transition-colors duration-200 text-slate-400 hover:text-slate-200 hover:bg-white/[0.04]"
              >
                <BiTerminal className="text-base" />
                <span>控制台</span>
              </button>
            </motion.div>
          )}
        </nav>

        {/* 右侧：状态 + 主题 */}
        <div className="ml-auto flex items-center gap-3 shrink-0">
          <div className="hidden md:flex items-center gap-1.5 rounded-md bg-white/[0.04] px-2.5 py-1.5">
            <span className={`w-1.5 h-1.5 rounded-full ${healthDot} ${health === 'up' ? 'animate-pulse' : ''}`} />
            <span className="text-[11px] text-slate-300">
              {health === 'up' ? '服务在线' : health === 'degraded' ? '服务降级' : health === 'down' ? '服务异常' : '未连接'}
            </span>
          </div>
          {mounted && (
            <button
              onClick={() => setTheme(theme === 'dark' ? 'light' : 'dark')}
              aria-label="切换主题"
              className="p-2 rounded-md border border-white/10 hover:border-teal-400/40 hover:bg-teal-400/5 text-slate-300 transition-colors duration-200"
            >
              {theme === 'dark' ? <BiSun className="text-base" /> : <BiMoon className="text-base" />}
            </button>
          )}
        </div>
      </div>
    </header>
  )
}
