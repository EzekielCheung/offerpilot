'use client'

import { useCallback, useEffect, useState } from 'react'
import { BiBriefcase, BiSearch, BiUserCircle, BiBarChartAlt2, BiRadioCircle } from 'react-icons/bi'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { API_BASE } from '@/lib/api'

/**
 * 顶部仪表盘：左边"投递数量"，右边"当前状态"。
 *
 * <p>数据来自 `/api/stats/overview`（一次请求拿三平台），每 5 秒轮询一次。
 * 之所以不做成 SSE：数量统计是跨表聚合，本来就不是实时的，5 秒足够；
 * 而状态框里的"最后一条动作"由后端内存快照提供，跟着 SSE 一起更新。</p>
 *
 * <p>两个框都做成"拿不到数据也不崩"：接口失败时保留上一次的数字，
 * 只在卡片右下角标一句统计不可用 —— 统计挂掉不该让整个投递页白屏。</p>
 */

type PlatformStats = {
  name: string
  isRunning: boolean
  lastRunState?: string
  lastRunStartedAt?: number
  lastRunFinishedAt?: number
  lastRunReason?: string
  activity?: { type: string; message: string; at: number } | null
}

type Overview = {
  today: { total: number; byPlatform: Record<string, number> }
  total: { total: number; byPlatform: Record<string, number> }
  platforms: Record<string, PlatformStats>
  running: boolean
  timestamp: number
}

/** 平台展示配置：图标与强调色跟各平台页保持一致（Boss 青绿 / 猎聘 青 / 智联 翠绿） */
const PLATFORM_ORDER = [
  { id: 'boss', label: 'Boss直聘', icon: BiBriefcase, accent: 'text-teal-600 dark:text-teal-400', dot: 'bg-teal-500' },
  { id: 'liepin', label: '猎聘', icon: BiSearch, accent: 'text-cyan-600 dark:text-cyan-400', dot: 'bg-cyan-500' },
  { id: 'zhilian', label: '智联招聘', icon: BiUserCircle, accent: 'text-emerald-600 dark:text-emerald-400', dot: 'bg-emerald-500' },
]

/** 落库状态 → 中文；running 单独处理（它来自内存 isRunning，不是落库状态） */
const STATE_TEXT: Record<string, string> = {
  running: '投递中',
  stopped: '已手动停止',
  finished: '已完成',
  interrupted: '被中断',
}

function relativeTime(at?: number) {
  if (!at) return ''
  const diff = Date.now() - at
  if (diff < 0) return '刚刚'
  const seconds = Math.floor(diff / 1000)
  if (seconds < 10) return '刚刚'
  if (seconds < 60) return `${seconds} 秒前`
  const minutes = Math.floor(seconds / 60)
  if (minutes < 60) return `${minutes} 分钟前`
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return `${hours} 小时前`
  return `${Math.floor(hours / 24)} 天前`
}

export default function DeliveryOverview() {
  const [data, setData] = useState<Overview | null>(null)
  const [failed, setFailed] = useState(false)

  const load = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/stats/overview`, { cache: 'no-store' })
      if (!res.ok) throw new Error(`status ${res.status}`)
      const json = (await res.json()) as Overview
      setData(json)
      setFailed(false)
    } catch {
      // 保持旧数据，仅标记不可用：投递在跑的时候统计接口偶尔超时很正常
      setFailed(true)
    }
  }, [])

  useEffect(() => {
    load()
    let timer = window.setInterval(load, 5000)
    const onVisibility = () => {
      if (document.hidden) {
        window.clearInterval(timer)
      } else {
        load()
        window.clearInterval(timer)
        timer = window.setInterval(load, 5000)
      }
    }
    document.addEventListener('visibilitychange', onVisibility)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', onVisibility)
    }
  }, [load])

  const today = data?.today
  const total = data?.total
  const runningCount = data
    ? PLATFORM_ORDER.filter((p) => data.platforms?.[p.id]?.isRunning).length
    : 0

  // 接口还没上线（例如后端是旧版本）时整块不渲染：宁可没有，也不要显示一排 0
  // 和"未运行"去误导人。拿到过一次数据后即使后续刷新失败也继续显示旧值。
  if (!data && failed) return null

  return (
    <section className="mb-6 grid gap-4 lg:grid-cols-[minmax(0,0.85fr)_minmax(0,1.15fr)]">
      {/* 左：投递数量 */}
      <Card className="overflow-hidden border-slate-200/80 dark:border-white/[0.08]">
        <CardHeader className="pb-3">
          <CardTitle className="flex items-center gap-2 text-base">
            <BiBarChartAlt2 className="text-teal-600 dark:text-teal-400" />
            投递数量
            <span className="ml-1 rounded bg-slate-100 px-1.5 py-0.5 text-[10px] font-normal text-slate-500 dark:bg-white/[0.06] dark:text-slate-400">
              仅本工具
            </span>
            <span className="ml-auto text-[11px] font-normal text-slate-400 dark:text-slate-500">
              {failed ? '统计不可用，显示上次结果' : '每 5 秒刷新'}
            </span>
          </CardTitle>
        </CardHeader>
        <CardContent className="pt-0">
          <div className="flex items-end gap-2">
            <span className="text-4xl font-semibold leading-none tracking-tight text-slate-900 dark:text-slate-50">
              {(today?.total ?? 0).toLocaleString('zh-CN')}
            </span>
            <span className="pb-0.5 text-sm text-slate-500 dark:text-slate-400">份 · 今日</span>
            <span className="ml-auto pb-0.5 text-xs text-slate-400 dark:text-slate-500">
              累计 {(total?.total ?? 0).toLocaleString('zh-CN')} 份
            </span>
          </div>
          {/* 这句是给数对不上的时候看的：Boss 客户端显示的「今日已沟通 N 位」是账号口径，
              含手机 App 手动投递/一键投递，而这里只统计本工具真正发出去的那部分。 */}
          <p className="mt-1.5 text-[11px] leading-relaxed text-slate-400 dark:text-slate-500">
            只统计本工具发出的投递，不含手机 App 手动投递；与 Boss 客户端「已沟通 N 位」口径不同
          </p>

          <div className="mt-4 space-y-2">
            {PLATFORM_ORDER.map((platform) => {
              const Icon = platform.icon
              const count = today?.byPlatform?.[platform.id] ?? 0
              const all = total?.byPlatform?.[platform.id] ?? 0
              return (
                <div key={platform.id} className="flex items-center gap-2 text-sm">
                  <Icon className={`text-base ${platform.accent}`} />
                  <span className="text-slate-600 dark:text-slate-300">{platform.label}</span>
                  <span className="ml-auto font-medium tabular-nums text-slate-900 dark:text-slate-100">
                    {count}
                  </span>
                  <span className="w-14 text-right text-[11px] tabular-nums text-slate-400 dark:text-slate-500">
                    共 {all}
                  </span>
                </div>
              )
            })}
          </div>
        </CardContent>
      </Card>

      {/* 右：当前状态 */}
      <Card className="overflow-hidden border-slate-200/80 dark:border-white/[0.08]">
        <CardHeader className="pb-3">
          <CardTitle className="flex items-center gap-2 text-base">
            <BiRadioCircle className={runningCount > 0 ? 'text-teal-600 dark:text-teal-400' : 'text-slate-400'} />
            投递状态
            <span
              className={`ml-auto flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-[11px] font-normal ${
                runningCount > 0
                  ? 'bg-teal-50 text-teal-700 dark:bg-teal-500/10 dark:text-teal-300'
                  : 'bg-slate-100 text-slate-500 dark:bg-white/[0.06] dark:text-slate-400'
              }`}
            >
              <span
                className={`h-1.5 w-1.5 rounded-full ${runningCount > 0 ? 'animate-pulse bg-teal-500' : 'bg-slate-400'}`}
              />
              {runningCount > 0 ? `${runningCount} 个平台运行中` : '全部空闲'}
            </span>
          </CardTitle>
        </CardHeader>
        <CardContent className="space-y-2.5 pt-0">
          {PLATFORM_ORDER.map((platform) => {
            const stats = data?.platforms?.[platform.id]
            const isRunning = !!stats?.isRunning
            // 运行中优先展示"刚做了什么"；停止时展示"上次为什么停"，并带上落库状态
            const detail = isRunning
              ? stats?.activity?.message || stats?.lastRunReason || '正在启动…'
              : stats?.lastRunReason || stats?.activity?.message || '暂无运行记录'
            const stateText = isRunning
              ? '投递中'
              : stats?.lastRunState
                ? STATE_TEXT[stats.lastRunState] || stats.lastRunState
                : '未运行'
            const at = isRunning ? stats?.activity?.at : stats?.lastRunFinishedAt
            const isWarning =
              !isRunning && (stats?.lastRunState === 'interrupted' || /失败|封禁|403/.test(detail || ''))

            return (
              <div
                key={platform.id}
                className="rounded-lg border border-slate-200/70 bg-slate-50/60 px-3 py-2 dark:border-white/[0.06] dark:bg-white/[0.02]"
              >
                <div className="flex items-center gap-2 text-sm">
                  <span
                    className={`h-1.5 w-1.5 shrink-0 rounded-full ${
                      isRunning ? `${platform.dot} animate-pulse` : 'bg-slate-300 dark:bg-slate-600'
                    }`}
                  />
                  <span className="font-medium text-slate-700 dark:text-slate-200">{platform.label}</span>
                  <span
                    className={`rounded px-1.5 py-0.5 text-[11px] ${
                      isRunning
                        ? 'bg-teal-50 text-teal-700 dark:bg-teal-500/10 dark:text-teal-300'
                        : isWarning
                          ? 'bg-amber-50 text-amber-700 dark:bg-amber-500/10 dark:text-amber-300'
                          : 'bg-slate-100 text-slate-500 dark:bg-white/[0.06] dark:text-slate-400'
                    }`}
                  >
                    {stateText}
                  </span>
                  <span className="ml-auto text-[11px] text-slate-400 dark:text-slate-500">
                    {relativeTime(at)}
                  </span>
                </div>
                <p
                  className={`mt-1 line-clamp-1 pl-3.5 text-xs ${
                    isRunning
                      ? 'text-slate-600 dark:text-slate-300'
                      : 'text-slate-500 dark:text-slate-400'
                  }`}
                  title={detail}
                >
                  {detail}
                </p>
              </div>
            )
          })}
          {!data && (
            <p className="pt-1 text-xs text-slate-400 dark:text-slate-500">
              正在读取投递统计…
            </p>
          )}
          {/* 状态框里的是「最近一次运行」的收尾文案，那句"发起 N 个聊天"只算当次运行，
              和上方按日期聚合的今日数量天然不是同一个数，不写清楚容易被当成统计 bug。 */}
          <p className="pt-1 text-[11px] leading-relaxed text-slate-400 dark:text-slate-500">
            此处为最近一次运行的收尾结果，「发起 N 个聊天」只算当次运行，与上方今日累计口径不同
          </p>
        </CardContent>
      </Card>
    </section>
  )
}
