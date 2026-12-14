'use client'

import { useState, useEffect, useRef } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { BiLogIn, BiLogOut, BiSave, BiBriefcase, BiPlay, BiPause, BiStop, BiMoney, BiBuilding } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { MultiSelect } from '@/components/ui/multi-select'
import { Tabs, TabsList, TabsTrigger, TabsContent } from '@/components/ui/tabs'
import PageHeader from '@/app/components/PageHeader'
import ActiveAccountChip from '@/app/components/ActiveAccountChip'
import BlacklistPanel from '@/app/components/BlacklistPanel'
import { API_BASE } from '@/lib/api'

interface ZhilianConfig {
  id?: number
  keywords?: string
  cityCode?: string
  salary?: string
  experience?: string
  degree?: string
  companySize?: string
  activity?: string
  blacklist?: string
}

/** 逗号串 <-> 选中项数组（多选筛选用） */
function splitValues(v?: string): string[] {
  return (v || '').split(',').map((x) => x.trim()).filter(Boolean)
}
function toggleValue(cur: string | undefined, v: string): string {
  const arr = splitValues(cur)
  const i = arr.indexOf(v)
  if (i >= 0) arr.splice(i, 1)
  else arr.push(v)
  return arr.join(',')
}

/** 多选按钮组 */
function ChipGroup({ label, options, value, onChange, hint }: {
  label: string
  options: string[]
  value?: string
  onChange: (v: string) => void
  hint?: string
}) {
  const selected = splitValues(value)
  return (
    <div className="space-y-2">
      <Label>{label}</Label>
      <div className="flex flex-wrap gap-2 pt-1">
        {options.map((o) => (
          <Button
            key={o}
            type="button"
            size="sm"
            variant={selected.includes(o) ? 'default' : 'outline'}
            onClick={() => onChange(toggleValue(value, o))}
          >
            {o}
          </Button>
        ))}
      </div>
      {hint ? <p className="text-xs text-muted-foreground">{hint}</p> : null}
    </div>
  )
}

/** 与智联搜索页「薪资」下拉一致的档位（sl 参数，单位元/月） */
const ZHILIAN_SALARY_OPTIONS = [
  { name: '4K以下', code: '0000,4000' },
  { name: '4K-6K', code: '4001,6000' },
  { name: '6K-8K', code: '6001,8000' },
  { name: '8K-10K', code: '8001,10000' },
  { name: '10K-15K', code: '10001,15000' },
  { name: '15K-25K', code: '15001,25000' },
  { name: '25K-35K', code: '25001,35000' },
  { name: '35K-50K', code: '35001,50000' },
  { name: '50K以上', code: '50001,9999999' },
]

/** 薪资多选串：用 ; 分隔，避免档位代码内部的逗号被误拆 */
function splitSalaryValues(v?: string): string[] {
  return (v || '').split(';').map((x) => x.trim()).filter(Boolean)
}

/**
 * 把历史自定义值（如 10000,25000）折算成智联平台档位。
 * 只保留平台真实存在的档位，保证页面选项与站点严格对应。
 */
function normalizeZhilianSalary(v?: string): string {
  const values = splitSalaryValues(v)
  const known = new Set(ZHILIAN_SALARY_OPTIONS.map((o) => o.code))
  const out: string[] = []
  for (const item of values) {
    if (known.has(item)) {
      out.push(item)
      continue
    }
    const nums = item
      .split(/[,~\-]/)
      .map((x) => Number(x.replace(/[^0-9]/g, '')))
      .filter((n) => !Number.isNaN(n))
    if (nums.length < 2) continue
    const lo = Math.min(nums[0], nums[1])
    const hi = Math.max(nums[0], nums[1])
    for (const o of ZHILIAN_SALARY_OPTIONS) {
      const [a, b] = o.code.split(',').map(Number)
      if (a < hi && b > lo) {
        out.push(o.code)
      }
    }
  }
  return Array.from(new Set(out)).join(';')
}

interface Option { name: string; code: string }
interface ZhilianOptions { city: Option[] }

export default function ZhilianPage() {
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)
  // 断点续跑：暂停中仍算"运行中"，用这个字段区分按钮显示「暂停」还是「继续」
  const [isPaused, setIsPaused] = useState(false)
  // 启动后的短暂保护期：防止双击「开始投递」时，第二下点在刚切换出来的「停止」上
  const [startGuard, setStartGuard] = useState(false)
  const [checkingLogin, setCheckingLogin] = useState(true)
  const [showLogoutDialog, setShowLogoutDialog] = useState(false)
  const [showSaveDialog, setShowSaveDialog] = useState(false)
  const [saveResult, setSaveResult] = useState<{ success: boolean; message: string } | null>(null)
  const [showLogoutResultDialog, setShowLogoutResultDialog] = useState(false)
  const [logoutResult, setLogoutResult] = useState<{ success: boolean; message: string } | null>(null)
  const [backendAvailable, setBackendAvailable] = useState(true)
  const [loginTip, setLoginTip] = useState<string | null>(null)
  // 提示条自动消失的定时器句柄：组件卸载时必须清掉，否则会在已卸载组件上 setState
  const loginTipTimerRef = useRef<number | null>(null)

  const [config, setConfig] = useState<ZhilianConfig>({ keywords: '', cityCode: '', salary: '', experience: '', degree: '', companySize: '', activity: '', blacklist: '' })
  const [options, setOptions] = useState<ZhilianOptions>({ city: [] })
  const [loadingConfig, setLoadingConfig] = useState(true)

  const handleLogin = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/zhilian/login`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      setLoginTip(data?.message || '已在浏览器打开登录页，请扫码')
    } catch (e) {
      setLoginTip('打开登录页失败，请检查后端是否在运行')
    }
    if (loginTipTimerRef.current !== null) {
      window.clearTimeout(loginTipTimerRef.current)
    }
    loginTipTimerRef.current = window.setTimeout(() => {
      setLoginTip(null)
      loginTipTimerRef.current = null
    }, 8000)
  }

  // 组件卸载时清理提示条定时器，避免卸载后 setState 警告
  useEffect(() => {
    return () => {
      if (loginTipTimerRef.current !== null) {
        window.clearTimeout(loginTipTimerRef.current)
        loginTipTimerRef.current = null
      }
    }
  }, [])

  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
      console.warn('[智联招聘] EventSource 不可用，无法连接SSE')
      setCheckingLogin(false)
      return
    }

    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      onOpen: () => console.log('[智联招聘 SSE] 连接已打开'),
      onError: (e, attempt, delay) => {
        console.warn(`[智联招聘 SSE] 连接错误，第${attempt}次重连，延迟 ${delay}ms`, e)
        setCheckingLogin(false)
      },
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              console.log('[智联招聘 SSE] connected事件数据:', data)
              console.log('[智联招聘 SSE] zhilianLoggedIn状态:', data.zhilianLoggedIn)
              setIsLoggedIn(data.zhilianLoggedIn || false)
              setCheckingLogin(false)
            } catch (error) {
              console.error('[智联招聘 SSE] 解析连接消息失败:', error)
            }
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              console.log('[智联招聘 SSE] login-status事件数据:', data)
              if (data.platform === 'zhilian') {
                console.log('[智联招聘 SSE] 智联登录状态变更:', data.isLoggedIn)
                setIsLoggedIn(data.isLoggedIn)
                setCheckingLogin(false)
              }
            } catch (error) {
              console.error('[智联招聘 SSE] 解析登录状态消息失败:', error)
            }
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => client.close()
  }, [])

  // 与猎聘一致的关键词解析/序列化
  const parseKeywordsFromDb = (raw?: string): string => {
    if (!raw) return ''
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr)) return arr.filter(Boolean).join(', ')
      } catch (e) {
        console.warn('[智联] 解析关键词JSON失败，使用原值:', e)
      }
    }
    return t.replace(/，/g, ',')
  }

  const serializeKeywordsForDb = (display?: string): string => {
    const raw = (display || '').trim()
    if (!raw) return '[]'
    const norm = raw.replace(/，/g, ',')
    const tokens = norm
      .split(',')
      .map((s) => s.trim())
      .filter((s) => s.length > 0)
    return JSON.stringify(tokens)
  }

  const fetchAllData = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/zhilian/config`)
      const data = await res.json()
      if (data.config) {
        const normalized = { ...data.config }
        normalized.keywords = parseKeywordsFromDb(data.config.keywords)
        // 历史自定义薪资值折算成平台档位，保证页面选项与站点严格对应
        normalized.salary = normalizeZhilianSalary(data.config.salary)
        setConfig(normalized)
      }
      if (data.options) setOptions(data.options)
    } catch (e) {
      console.error('[智联] 获取配置失败:', e)
    } finally {
      setLoadingConfig(false)
    }
  }

  useEffect(() => { fetchAllData() }, [])

  // 同步后端投递任务状态：让「停止投递」按钮在页面刷新后仍能正确显示
  const syncDeliveryStatus = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/zhilian/status`)
      const data = await response.json()
      if (data && typeof data.isRunning === 'boolean') {
        setIsDelivering(data.isRunning)
      }
      // 断点续跑：同步暂停态，页面刷新后按钮也能正确显示「继续投递」
      setIsPaused(data?.paused === true)
      // 上次任务是被进程重启打断的：明确告诉用户，别让它无声地变回「开始投递」
      if (data?.interrupted) {
        setLoginTip('上次任务被进程重启打断，未正常收尾')
      }
    } catch (error) {
      console.warn('[智联] 同步投递状态失败:', error)
    }
  }

  // 页面加载时同步一次，并周期性轮询保持状态准确
  // 页面切到后台时暂停轮询（省资源、少打扰后端），回到前台立刻补一次
  useEffect(() => {
    syncDeliveryStatus()
    let timer = window.setInterval(syncDeliveryStatus, 5000)

    const handleVisibility = () => {
      if (document.hidden) {
        window.clearInterval(timer)
      } else {
        syncDeliveryStatus()
        window.clearInterval(timer)
        timer = window.setInterval(syncDeliveryStatus, 5000)
      }
    }
    document.addEventListener('visibilitychange', handleVisibility)

    return () => {
      document.removeEventListener('visibilitychange', handleVisibility)
      window.clearInterval(timer)
    }
  }, [])

  // 探测后端可用性
  useEffect(() => {
    (async () => {
      try {
        const res = await fetch(`${API_BASE}/api/zhilian/config`, { method: 'GET' })
        const ok = !!res && res.ok
        setBackendAvailable(ok)
        if (ok) {
          await fetchAllData()
        } else {
          setLoadingConfig(false)
        }
      } catch (e) {
        setBackendAvailable(false)
        setLoadingConfig(false)
      }
    })()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  // 城市多选：cityCode 存逗号分隔的城市码，"0" 表示不限（全国）
  const toggleCity = (code: string) => {
    setConfig((c) => {
      const current = (c.cityCode || '').split(',').map((x) => x.trim()).filter(Boolean)
      if (code === '0') {
        return { ...c, cityCode: '0' }
      }
      const withoutAll = current.filter((x) => x !== '0')
      const next = withoutAll.includes(code)
        ? withoutAll.filter((x) => x !== code)
        : [...withoutAll, code]
      return { ...c, cityCode: next.length ? next.join(',') : '0' }
    })
  }

  const handleStartDelivery = async () => {
    try {
      setIsDelivering(true)
      setIsPaused(false)
      setStartGuard(true)
      window.setTimeout(() => setStartGuard(false), 2500)
      const response = await fetch(`${API_BASE}/api/zhilian/start`, { method: 'POST' })
      const data = await response.json()
      if (!data.success) setIsDelivering(false)
    } catch (error) {
      setIsDelivering(false)
    }
  }

  const handlePauseDelivery = async () => {
    if (startGuard) return
    try {
      setIsPaused(true)
      const response = await fetch(`${API_BASE}/api/zhilian/pause`, { method: 'POST' })
      const data = await response.json()
      if (!data.success) setIsPaused(false)
    } catch (error) {
      setIsPaused(false)
    }
  }

  const handleResumeDelivery = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/zhilian/resume`, { method: 'POST' })
      const data = await response.json()
      if (data.success) setIsPaused(false)
    } catch (error) {}
  }

  const handleStopDelivery = async () => {
    // 刚点完「开始投递」的 2.5 秒内不响应，避免双击误停
    if (startGuard) return
    try {
      setIsPaused(false)
      const response = await fetch(`${API_BASE}/api/zhilian/stop`, { method: 'POST' })
      const data = await response.json()
      if (data.success) setIsDelivering(false)
    } catch (error) {}
  }

  const triggerLogout = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/zhilian/logout`, { method: 'POST' })
      const data = await response.json()
      setIsLoggedIn(false)
      setLogoutResult({ success: data.success, message: data.success ? '已退出登录，Cookie已清空。' : data.message })
      setShowLogoutResultDialog(true)
    } catch (error) {
      setLogoutResult({ success: false, message: '退出登录失败：网络或服务异常。' })
      setShowLogoutResultDialog(true)
    }
  }

  const handleSaveCookie = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/cookie/save?platform=zhilian`, { method: 'POST' })
      const data = await response.json()
      setSaveResult({ success: data.success, message: data.success ? '配置保存成功。' : data.message })
      setShowSaveDialog(true)
    } catch (error) {
      setSaveResult({ success: false, message: '配置保存失败：网络或服务异常。' })
      setShowSaveDialog(true)
    }
  }

  const handleSaveConfig = async () => {
    try {
      const payload = {
        ...config,
        salary: normalizeZhilianSalary(config.salary),
        keywords: serializeKeywordsForDb(config.keywords),
      }
      const response = await fetch(`${API_BASE}/api/zhilian/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (response.ok) {
        try { await fetch(`${API_BASE}/api/cookie/save?platform=zhilian`, { method: 'POST' }) } catch {}
        await fetchAllData()
        setSaveResult({ success: true, message: '保存成功，配置已更新。' })
      } else {
        setSaveResult({ success: false, message: '保存失败：后端返回异常状态。' })
      }
      setShowSaveDialog(true)
    } catch (error) {
      console.error('[智联] 保存配置失败:', error)
      setSaveResult({ success: false, message: '保存失败：网络或服务异常。' })
      setShowSaveDialog(true)
    }
  }

  const selectedSalaries = splitSalaryValues(normalizeZhilianSalary(config.salary))
  const salaryOptions = ZHILIAN_SALARY_OPTIONS

  return (
    <div className="space-y-8">
      <PageHeader
        icon={<BiBriefcase className="text-2xl" />}
        title="智联招聘配置"
        subtitle="配置智联招聘平台的求职参数"
        iconClass="text-emerald-600 dark:text-emerald-300"
        accentBgClass="bg-emerald-500/10 ring-1 ring-emerald-500/20"
        actions={
          <div className="flex items-center gap-2">
            {checkingLogin ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 检查登录中...
              </Button>
            ) : !isLoggedIn ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 请先登录智联招聘
              </Button>
            ) : isDelivering ? (
              <>
                {/* 断点续跑：暂停/继续与停止并列 */}
                {isPaused ? (
                  <Button onClick={handleResumeDelivery} size="sm" className="rounded-full bg-gradient-to-r from-teal-500 to-green-500 hover:from-teal-600 hover:to-green-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                    <BiPlay className="mr-1" /> 继续投递
                  </Button>
                ) : (
                  <Button onClick={handlePauseDelivery} size="sm" disabled={startGuard} className="rounded-full bg-gradient-to-r from-amber-500 to-orange-500 hover:from-amber-600 hover:to-orange-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                    <BiPause className="mr-1" /> 暂停投递
                  </Button>
                )}
                <Button onClick={handleStopDelivery} size="sm" disabled={startGuard} className="rounded-full bg-gradient-to-r from-red-500 to-rose-600 hover:from-red-600 hover:to-rose-700 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                  <BiStop className="mr-1" /> {startGuard ? '启动中...' : '停止投递'}
                </Button>
              </>
            ) : (
              <Button onClick={handleStartDelivery} size="sm" className="rounded-full bg-gradient-to-r from-teal-500 to-green-500 hover:from-teal-600 hover:to-green-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                <BiPlay className="mr-1" /> 开始投递
              </Button>
            )}
            {!isLoggedIn && (
              <Button onClick={handleLogin} size="sm" className="rounded-full bg-gradient-to-r from-amber-500 to-orange-500 hover:from-amber-600 hover:to-orange-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                <BiLogIn className="mr-1" /> 登录
              </Button>
            )}
            {isLoggedIn && (
              <Button onClick={() => setShowLogoutDialog(true)} size="sm" className="rounded-full bg-gradient-to-r from-red-500 to-pink-500 hover:from-red-600 hover:to-pink-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                <BiLogOut className="mr-1" /> 退出登录
              </Button>
            )}
            <Button onClick={handleSaveConfig} size="sm" className="rounded-md bg-teal-600 hover:bg-teal-700 text-white px-4 font-medium shadow-sm transition-colors duration-200">
              <BiSave className="mr-1" /> 保存配置
            </Button>
          </div>
        }
      />

      <ActiveAccountChip platform="zhilian" />

      <Tabs defaultValue="config" className="w-full">
        <TabsList className="w-full justify-start rounded-xl border-slate-200 bg-white/60 p-1.5 dark:border-white/10 dark:bg-white/5">
          <TabsTrigger value="config" className="flex-1 text-xs sm:text-sm">搜索配置</TabsTrigger>
          <TabsTrigger value="salary" className="flex-1 text-xs sm:text-sm">薪资与经验</TabsTrigger>
          <TabsTrigger value="company" className="flex-1 text-xs sm:text-sm">公司要求</TabsTrigger>
        </TabsList>

        <TabsContent value="config" className="space-y-6 mt-4">
          <Card className="animate-in fade-in slide-in-from-bottom-5 duration-700">
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiBriefcase className="text-primary" />
                搜索配置
              </CardTitle>
              <CardDescription>设置职位搜索关键词和目标城市</CardDescription>
            </CardHeader>
            <CardContent>
              {loadingConfig && <p className="mb-3 text-sm text-muted-foreground">配置加载中...</p>}
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <div className="space-y-2">
                  <Label>搜索关键词（逗号分隔）</Label>
                  <Input
                    placeholder="如：Java, 后端, Spring"
                    value={config.keywords || ''}
                    onChange={(e) => setConfig((c) => ({ ...c, keywords: e.target.value }))}
                  />
                </div>
                <div className="space-y-2 md:col-span-2">
                  <Label>城市（可多选）</Label>
                  <div className="flex flex-wrap gap-2 max-h-40 overflow-auto rounded-lg border border-input p-3">
                    {options.city.map((o) => {
                      const picked = (config.cityCode || '').split(',').map((x) => x.trim()).filter(Boolean)
                      const active = o.code === '0' ? picked.length === 0 || picked.includes('0') : picked.includes(o.code)
                      return (
                        <button
                          key={o.code}
                          type="button"
                          onClick={() => toggleCity(o.code)}
                          className={
                            'rounded-full px-3 py-1 text-xs transition-colors border ' +
                            (active
                              ? 'bg-teal-500 text-white border-teal-500'
                              : 'bg-transparent text-muted-foreground border-input hover:border-teal-400')
                          }
                        >
                          {o.name}
                        </button>
                      )
                    })}
                  </div>
                  <p className="text-xs text-muted-foreground">
                    选多个城市时，每个城市各跑一轮关键词；选「不限」= 全国，只跑一轮
                  </p>
                </div>
              </div>
            </CardContent>
          </Card>
        </TabsContent>

        <TabsContent value="salary" className="space-y-6 mt-4">
          <Card className="animate-in fade-in slide-in-from-bottom-6 duration-700">
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiMoney className="text-primary" />
                薪资与经验
              </CardTitle>
              <CardDescription>选择平台薪资档位与工作年限</CardDescription>
            </CardHeader>
            <CardContent>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <div className="space-y-2">
                  <Label>薪资档位（可多选）</Label>
                  <MultiSelect
                    options={salaryOptions}
                    selected={selectedSalaries}
                    onChange={(v) => setConfig((c) => ({ ...c, salary: v.join(';') }))}
                    placeholder="选择薪资档位"
                  />
                  <p className="text-xs text-muted-foreground">
                    与智联搜索页「薪资」档位严格对应（月薪，单位元），可多选；每个档位会单独展开搜索组合，
                    不选 = 不按薪资筛。这里只决定搜索筛选条件，不决定是否投递；投递只看「本地判定」的期望薪资（k/月）。
                  </p>
                </div>
                <div className="md:col-span-2 space-y-2">
                  <ChipGroup
                    label="工作年限（可多选）"
                    options={['经验不限', '1年以下', '1-3年', '3-5年', '5-10年', '10年以上']}
                    value={config.experience}
                    onChange={(v) => setConfig((c) => ({ ...c, experience: v }))}
                    hint="可多选；「经验不限」对应 URL 的 we=-1，可与具体年限叠加（如 经验不限+1-3年 = we=-1,0103）"
                  />
                </div>
              </div>
            </CardContent>
          </Card>
        </TabsContent>

        <TabsContent value="company" className="space-y-6 mt-4">
          <Card className="animate-in fade-in slide-in-from-bottom-7 duration-700">
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiBuilding className="text-primary" />
                公司要求
              </CardTitle>
              <CardDescription>设置目标公司的学历要求与规模</CardDescription>
            </CardHeader>
            <CardContent>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <div className="md:col-span-2 space-y-2">
                  <ChipGroup
                    label="学历要求（可多选）"
                    options={['不限', '大专', '本科', '硕士', '中专/中技', '高中', '初中及以下']}
                    value={config.degree}
                    onChange={(v) => setConfig((c) => ({ ...c, degree: v }))}
                    hint="与智联站点的学历筛选一致；「不限」= 搜索时不限制学历（不带 el 参数）"
                  />
                </div>
                <div className="md:col-span-2 space-y-2">
                  <ChipGroup
                    label="公司人数（可多选）"
                    options={['20人以下', '20-99人', '100-299人', '300-499人', '500-999人', '1000-9999人', '10000人以上']}
                    value={config.companySize}
                    onChange={(v) => setConfig((c) => ({ ...c, companySize: v }))}
                    hint="不选 = 不限"
                  />
                </div>
                {/* 2026-12-09 移除：智联站点没有活跃度筛选参数，配置了也不进搜索 URL。
                    活跃度统一在「本地判定」页面配置，由前端在投递前逐条判定。 */}
              </div>
            </CardContent>
          </Card>
        </TabsContent>

      </Tabs>

      {/* 退出确认弹框 */}
      {showLogoutDialog && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40">
          <Card className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border-0">
            <CardHeader className="pb-2">
              <CardTitle className="text-lg flex items-center gap-2">
                <BiLogOut className="text-red-500" /> 确认退出登录
              </CardTitle>
            </CardHeader>
            <CardContent>
              <p className="text-sm text-muted-foreground mb-4">退出后将清除Cookie并切换为未登录状态。</p>
              <div className="flex justify-end gap-2">
                <Button variant="ghost" onClick={() => setShowLogoutDialog(false)} className="rounded-full px-4">取消</Button>
                <Button onClick={async () => { await triggerLogout(); setShowLogoutDialog(false) }} className="rounded-full bg-gradient-to-r from-red-500 to-rose-600 text-white px-4">确认退出</Button>
              </div>
            </CardContent>
          </Card>
        </div>
      )}

      {/* 退出登录结果弹框 */}
      {loginTip && (
        <div className="fixed bottom-6 left-1/2 -translate-x-1/2 z-50 rounded-full bg-neutral-900/90 text-white text-sm px-5 py-2.5 shadow-xl">
          {loginTip}
        </div>
      )}

      {showLogoutResultDialog && logoutResult && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30">
          <Card className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border-0">
            <CardHeader className="pb-2">
              <CardTitle className="text-lg flex items-center gap-2">
                <BiLogOut className={logoutResult.success ? 'text-green-500' : 'text-red-500'} />
                {logoutResult.success ? '退出登录成功' : '退出登录失败'}
              </CardTitle>
            </CardHeader>
            <CardContent>
              <p className="text-sm text-muted-foreground mb-4">{logoutResult.message}</p>
              <Button onClick={() => setShowLogoutResultDialog(false)} className={`rounded-full px-4 ${logoutResult.success ? 'bg-green-500' : 'bg-red-500'} text-white`}>知道了</Button>
            </CardContent>
          </Card>
        </div>
      )}

      {/* 保存Cookie结果弹框 */}
      {showSaveDialog && saveResult && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30">
          <Card className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border-0">
            <CardHeader className="pb-2">
              <CardTitle className="text-lg flex items-center gap-2">
                <BiSave className={saveResult.success ? 'text-green-500' : 'text-red-500'} />
                {saveResult.success ? '保存成功' : '保存失败'}
              </CardTitle>
            </CardHeader>
            <CardContent>
              <p className="text-sm text-muted-foreground mb-4">{saveResult.message}</p>
              <Button onClick={() => setShowSaveDialog(false)} className={`rounded-full px-4 ${saveResult.success ? 'bg-green-500' : 'bg-red-500'} text-white`}>知道了</Button>
            </CardContent>
          </Card>
        </div>
      )}
    </div>
  )
}
