'use client'

import { useState, useEffect, useRef } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { BiSearch, BiSave, BiLogIn, BiTargetLock, BiMap, BiMoney, BiTime, BiBarChart, BiPlay, BiPause, BiStop, BiLogOut, BiBuilding } from 'react-icons/bi'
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

/**
 * 多选工具：配置里统一用逗号分隔的字符串存储，读写都走这两个函数。
 */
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

/** 与猎聘搜索页「薪资」下拉一致的固定档位（salaryCode，单位万/年） */
const LIEPIN_SALARY_OPTIONS = [
  { name: '10万以下', code: '1' },
  { name: '10-15万', code: '2' },
  { name: '16-20万', code: '3' },
  { name: '21-30万', code: '4' },
  { name: '31-50万', code: '5' },
  { name: '51-100万', code: '6' },
  { name: '100万以上', code: '7' },
]

interface LiepinConfig {
  id?: number
  keywords?: string
  city?: string
  salaryCode?: string
  experience?: string
  degree?: string
  companySize?: string
  activity?: string
  blacklist?: string
}

interface LiepinOption {
  id: number
  type: string
  name: string
  code: string
}

interface LiepinOptions {
  city: LiepinOption[]
}

export default function LiepinPage() {
  const [loginTip, setLoginTip] = useState<string | null>(null)
  // 提示条自动消失的定时器句柄：组件卸载时必须清掉，否则会在已卸载组件上 setState
  const loginTipTimerRef = useRef<number | null>(null)
  const [config, setConfig] = useState<LiepinConfig>({
    keywords: '',
    city: '',
    salaryCode: '',
    experience: '',
    degree: '',
    companySize: '',
    activity: '',
    blacklist: '',
  })
  // 薪资多选：固定档位存 salaryCode（1..7），自定义区间存「下限$上限」（万/年）
  const [selectedSalary, setSelectedSalary] = useState<string[]>([])
  const [customSalaryMin, setCustomSalaryMin] = useState('')
  const [customSalaryMax, setCustomSalaryMax] = useState('')
  const [options, setOptions] = useState<LiepinOptions>({
    city: [],
  })
  const [loading, setLoading] = useState(true)
  const [showSaveDialog, setShowSaveDialog] = useState(false)
  const [saveResult, setSaveResult] = useState<{ success: boolean; message: string } | null>(null)
  const [isCustomCity, setIsCustomCity] = useState(false) // 是否手动输入城市
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)
  // 断点续跑：暂停中仍算"运行中"，用这个字段区分按钮显示「暂停」还是「继续」
  const [isPaused, setIsPaused] = useState(false)
  // 第三态：上一轮任务已经自己跑完了（不是被停的）。
  // 没有这个状态时，"跑完"和"被停"都只是 isDelivering=false，
  // 按钮一律翻成「开始投递」，用户分不清，就会觉得"又被取消了"。
  const [lastRunDone, setLastRunDone] = useState<{ natural: boolean; reason: string } | null>(null)
  // 启动后的短暂保护期：防止双击「开始投递」时，第二下点在刚切换出来的「停止」上
  const [startGuard, setStartGuard] = useState(false)
  const [checkingLogin, setCheckingLogin] = useState(true)
  const [showLogoutDialog, setShowLogoutDialog] = useState(false)
  const [showLogoutResultDialog, setShowLogoutResultDialog] = useState(false)
  const [logoutResult, setLogoutResult] = useState<{ success: boolean; message: string } | null>(null)

  const handleLogin = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/liepin/login`, { method: 'POST' })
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
    fetchAllData()

    // 确保在客户端环境且 EventSource 可用
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
      console.warn('EventSource 不可用，无法连接SSE')
      setCheckingLogin(false)
      return
    }

    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      onOpen: () => {
        console.log('[SSE] 连接已打开')
      },
      onError: (e, attempt, delay) => {
        console.warn(`[SSE] 连接错误，准备第${attempt}次重连，延迟 ${delay}ms`, e)
        setCheckingLogin(false)
      },
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              setIsLoggedIn(data.liepinLoggedIn || false)
              setCheckingLogin(false)
            } catch (error) {
              console.error('[SSE] 解析连接消息失败:', error)
            }
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              if (data.platform === 'liepin') {
                setIsLoggedIn(data.isLoggedIn)
                setCheckingLogin(false)
              }
            } catch (error) {
              console.error('[SSE] 解析登录状态消息失败:', error)
            }
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => {
      client.close()
    }
  }, [])

  // 将数据库中的 JSON 数组字符串转换为逗号分隔的可读字符串
  const parseKeywordsFromDb = (raw?: string): string => {
    if (!raw) return ''
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr)) return arr.filter(Boolean).join(', ')
      } catch (e) {
        console.warn('解析关键词JSON失败，使用原值:', e)
      }
    }
    // 兼容逗号或中文逗号分隔的原始字符串
    return t.replace(/，/g, ',')
  }

  // 将输入的逗号分隔字符串转换为 JSON 数组字符串保存到数据库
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
      const response = await fetch(`${API_BASE}/api/liepin/config`)
      const data = await response.json()

      console.log('Fetched liepin data:', data)

      if (data.config) {
        const normalized = { ...data.config }
        normalized.keywords = parseKeywordsFromDb(data.config.keywords)
        // 兼容旧文案：智联的「今日活跃」等同猎聘「一天以内」，归一化后界面才能如实反映实际生效的活跃度筛选
        if (normalized.activity) {
          normalized.activity = splitValues(normalized.activity)
            .map((v: string) => (v === '今日活跃' ? '一天以内' : v))
            .join(',')
        }
        setConfig(normalized)
        // 薪资：固定档位码（1..7）回显到多选；自定义区间单独回显到两个输入框
        const salaryCode = String(normalized.salaryCode || '')
        const salaryValues = salaryCode.split(';').map((s) => s.trim()).filter(Boolean)
        setSelectedSalary(salaryValues.filter((v) => /^[1-7]$/.test(v)))
        const customSalary = salaryValues.find((v) => v.includes('$'))
        if (customSalary) {
          const [lo, hi] = customSalary.split('$')
          setCustomSalaryMin(lo || '')
          setCustomSalaryMax(hi || '')
        } else {
          setCustomSalaryMin('')
          setCustomSalaryMax('')
        }
        // 检查当前城市是否都在选项列表中（多选：逐个判断，任一不在就切到手动输入模式）
        if (data.options?.city && data.config.city) {
          const tokens = splitValues(data.config.city)
          const cityExists = tokens.every((t: string) =>
            data.options.city.some((c: LiepinOption) => c.name === t || c.code === t)
          )
          setIsCustomCity(tokens.length > 0 && !cityExists)
        }
      }
      if (data.options) {
        setOptions(data.options)
      }
    } catch (error) {
      console.error('Failed to fetch liepin data:', error)
    } finally {
      setLoading(false)
    }
  }

  // 同步后端投递任务状态：让「停止投递」按钮在页面刷新后仍能正确显示
  const syncDeliveryStatus = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/liepin/status`)
      const data = await response.json()
      if (data && typeof data.isRunning === 'boolean') {
        setIsDelivering(data.isRunning)
        // 断点续跑：同步暂停态，页面刷新后按钮也能正确显示「继续投递」
        setIsPaused(data?.paused === true)
        // 运行中不显示"上一轮跑完"的提示，避免两条信息互相打断
        if (data.isRunning) {
          setLastRunDone(null)
        } else if (data.lastRunFinishedNaturally) {
          // 自然跑完（含"0 投递但扫了一批"）：让按钮旁边挂一条说明，
          // 一眼能分清"这轮跑完了"和"有人点了停止"。
          // 只认最近 15 分钟内的收尾：昨天的"跑完了"挂在按钮上只会造成噪音。
          const finishedAt = Number(data.lastRunFinishedAt) || 0
          const fresh = finishedAt > 0 && Date.now() - finishedAt < 15 * 60 * 1000
          setLastRunDone(fresh ? { natural: true, reason: data.lastRunReason || '' } : null)
        } else if (data.lastRunStoppedByUser) {
          const finishedAt = Number(data.lastRunFinishedAt) || 0
          const fresh = finishedAt > 0 && Date.now() - finishedAt < 15 * 60 * 1000
          setLastRunDone(fresh ? { natural: false, reason: data.lastRunReason || '' } : null)
        } else {
          setLastRunDone(null)
        }
      }
      // 上次任务是被进程重启打断的：明确告诉用户，别让它无声地变回「开始投递」
      if (data?.interrupted) {
        setLoginTip('上次任务被进程重启打断，未正常收尾')
      }
    } catch (error) {
      console.warn('Failed to sync liepin delivery status:', error)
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

  // 城市多选：「全国」是超集，选了它就不再叠加其它城市
  const updateCitySelection = (v: string) => {
    const arr = splitValues(v)
    setConfig({ ...config, city: arr.includes('全国') ? '全国' : arr.join(',') })
    setIsCustomCity(false)
  }

  const handleSave = async () => {
    try {
      // 多选固定档位 + 可选自定义区间，统一用 ; 分隔存进 salaryCode
      const salaryValues = [...selectedSalary]
      if (customSalaryMin.trim() && customSalaryMax.trim()) {
        salaryValues.push(`${customSalaryMin.trim()}$${customSalaryMax.trim()}`)
      }
      const salaryCode = salaryValues.join(';')
      const payload = { ...config, salaryCode, keywords: serializeKeywordsForDb(config.keywords) }
      const response = await fetch(`${API_BASE}/api/liepin/config`, {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(payload),
      })

      if (response.ok) {
        // 统一保存 Cookie（Liepin）
        try {
          await fetch(`${API_BASE}/api/cookie/save?platform=liepin`, { method: 'POST' })
        } catch (e) {
          console.warn('保存 Cookie 失败（Liepin）:', e)
        }

        fetchAllData()
        setSaveResult({ success: true, message: '保存成功，配置与Cookie已更新。' })
        setShowSaveDialog(true)
      } else {
        console.warn('保存失败：后端返回非 2xx 状态')
        setSaveResult({ success: false, message: '保存失败：后端返回异常状态。' })
        setShowSaveDialog(true)
      }
    } catch (error) {
      console.error('Failed to save config:', error)
      setSaveResult({ success: false, message: '保存失败：网络或服务异常。' })
      setShowSaveDialog(true)
    }
  }

  const handleStartDelivery = async () => {
    try {
      setIsDelivering(true)
      setIsPaused(false)
      // 点了开始就把"上轮跑完了"的标记清掉：新一轮已经在跑，旧的结论不该留着
      setLastRunDone(null)
      setStartGuard(true)
      window.setTimeout(() => setStartGuard(false), 2500)
      const response = await fetch(`${API_BASE}/api/liepin/start`, {
        method: 'POST',
      })
      const data = await response.json()

      if (data.success) {
        // 启动成功：不弹框
      } else {
        // 启动失败：不弹框
        console.warn('启动失败：', data.message)
        setIsDelivering(false)
      }
    } catch (error) {
      console.error('Failed to start delivery:', error)
      // 启动失败：不弹框
      setIsDelivering(false)
    }
  }

  const handlePauseDelivery = async () => {
    if (startGuard) return
    try {
      setIsPaused(true)
      const response = await fetch(`${API_BASE}/api/liepin/pause`, { method: 'POST' })
      const data = await response.json()
      if (!data.success) {
        setIsPaused(false)
        console.warn('暂停失败：', data.message)
      }
    } catch (error) {
      setIsPaused(false)
      console.error('Failed to pause delivery:', error)
    }
  }

  const handleResumeDelivery = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/liepin/resume`, { method: 'POST' })
      const data = await response.json()
      if (data.success) {
        setIsPaused(false)
      } else {
        console.warn('恢复失败：', data.message)
      }
    } catch (error) {
      console.error('Failed to resume delivery:', error)
    }
  }

  const handleStopDelivery = async () => {
    // 刚点完「开始投递」的 2.5 秒内不响应，避免双击误停
    if (startGuard) return
    try {
      setIsPaused(false)
      const response = await fetch(`${API_BASE}/api/liepin/stop`, {
        method: 'POST',
      })
      const data = await response.json()

      if (data.success) {
        // 停止成功：不弹框
        setIsDelivering(false)
      } else {
        // 停止失败：不弹框
        console.warn('停止失败：', data.message)
      }
    } catch (error) {
      console.error('Failed to stop delivery:', error)
      // 停止失败：不弹框
    }
  }

  const triggerLogout = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/liepin/logout`, { method: 'POST' })
      const data = await response.json()
      if (data.success) {
        setIsLoggedIn(false)
        setIsDelivering(false)
        console.info('已退出登录，数据库Cookie已置空')
        setLogoutResult({ success: true, message: '已退出登录，Cookie已清空。' })
        setShowLogoutResultDialog(true)
      } else {
        console.warn('退出登录失败：', data.message)
        setLogoutResult({ success: false, message: `退出登录失败：${data.message || '服务返回异常。'}` })
        setShowLogoutResultDialog(true)
      }
    } catch (error) {
      console.error('Failed to logout:', error)
      setLogoutResult({ success: false, message: '退出登录失败：网络或服务异常。' })
      setShowLogoutResultDialog(true)
    }
  }

  if (loading) {
    return <div className="flex items-center justify-center h-screen">加载中...</div>
  }

  return (
    <div className="space-y-8">
      <PageHeader
        icon={<BiSearch className="text-2xl" />}
        title="猎聘配置"
        subtitle="配置猎聘平台的求职参数"
        iconClass="text-cyan-600 dark:text-cyan-300"
        accentBgClass="bg-cyan-500/10 ring-1 ring-cyan-500/20"
        actions={
          <div className="flex items-center gap-2">
            {/* 第三态：上一轮自己跑完了。把它挂在按钮左边，而不是替换按钮——
                替换会让用户没法立刻再开一轮，多一步点击。这里只做"说明"，
                按钮本身仍然是可用的「开始投递」。 */}
            {!isDelivering && lastRunDone?.natural && (
              <span
                className="inline-flex items-center gap-1.5 rounded-full border border-emerald-200 bg-emerald-50 px-3 py-1 text-xs font-normal text-emerald-700"
                title={lastRunDone.reason}
              >
                <span className="h-1.5 w-1.5 rounded-full bg-emerald-500" />
                {lastRunDone.reason && lastRunDone.reason.includes('无新岗位')
                  ? '上轮已跑完，无新岗位'
                  : '上轮已自然跑完'}
              </span>
            )}
            {!isDelivering && lastRunDone && !lastRunDone.natural && (
              <span
                className="inline-flex items-center gap-1.5 rounded-full border border-amber-200 bg-amber-50 px-3 py-1 text-xs font-normal text-amber-700"
                title={lastRunDone.reason}
              >
                <span className="h-1.5 w-1.5 rounded-full bg-amber-500" />
                上轮为手动停止
              </span>
            )}
            {checkingLogin ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 检查登录中...
              </Button>
            ) : !isLoggedIn ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 请先登录猎聘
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
            <Button onClick={handleSave} size="sm" className="rounded-md bg-teal-600 hover:bg-teal-700 text-white px-4 font-medium shadow-sm transition-colors duration-200">
              <BiSave className="mr-1" /> 保存配置
            </Button>
          </div>
        }
      />

      <ActiveAccountChip platform="liepin" />

      <Tabs defaultValue="config" className="w-full">
        <TabsList className="w-full justify-start rounded-xl border-slate-200 bg-white/60 p-1.5 dark:border-white/10 dark:bg-white/5">
          <TabsTrigger value="config" className="flex-1 text-xs sm:text-sm">搜索配置</TabsTrigger>
          <TabsTrigger value="salary" className="flex-1 text-xs sm:text-sm">薪资与经验</TabsTrigger>
          <TabsTrigger value="company" className="flex-1 text-xs sm:text-sm">公司要求</TabsTrigger>
        </TabsList>

        <TabsContent value="config" className="space-y-6 mt-4">
        {/* 搜索配置 */}
        <Card className="animate-in fade-in slide-in-from-bottom-5 duration-700">
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <BiSearch className="text-primary" />
              搜索配置
            </CardTitle>
            <CardDescription>设置职位搜索关键词和筛选条件</CardDescription>
          </CardHeader>
          <CardContent>
            <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
              <div className="space-y-2">
                <Label htmlFor="keywords">搜索关键词</Label>
                <Input
                  id="keywords"
                  value={config.keywords || ''}
                  onChange={(e) => setConfig({ ...config, keywords: e.target.value })}
                  placeholder="例如：大模型, Python, Golang"
                />
                <p className="text-xs text-muted-foreground">关键词可多选，使用英文逗号分隔，例如：大模型, Python, Golang</p>
              </div>

              <div className="space-y-2 md:col-span-2">
                <div className="flex items-center justify-between">
                  <Label>工作城市（可多选）</Label>
                  <div className="flex items-center gap-3">
                    <span className="text-xs text-muted-foreground">
                      已选 {splitValues(config.city).length} 个
                    </span>
                    <button
                      type="button"
                      onClick={() => {
                        setIsCustomCity(!isCustomCity)
                        if (!isCustomCity) {
                          // 切换到手动输入时，清空当前值
                          setConfig({ ...config, city: '' })
                        }
                      }}
                      className="text-xs text-primary hover:underline"
                    >
                      {isCustomCity ? '从列表选择' : '手动输入'}
                    </button>
                  </div>
                </div>
                {isCustomCity ? (
                  <Input
                    id="city"
                    value={config.city || ''}
                    onChange={(e) => setConfig({ ...config, city: e.target.value })}
                    placeholder="城市码或城市名，多个用逗号分隔，例如：410,050020"
                  />
                ) : (
                  <div className="flex flex-wrap gap-2 pt-1">
                    {options.city.map((city) => {
                      const active = splitValues(config.city).includes(city.name)
                      return (
                        <Button
                          key={city.id}
                          type="button"
                          size="sm"
                          variant={active ? 'default' : 'outline'}
                          onClick={() => updateCitySelection(toggleValue(config.city, city.name))}
                        >
                          {city.name}
                        </Button>
                      )
                    })}
                  </div>
                )}
                <p className="text-xs text-muted-foreground">
                  {isCustomCity
                    ? '手动输入城市码或城市名，多个用逗号分隔（例如：410代表全国）'
                    : '可多选：每个城市各跑一轮关键词；选「全国」= 不限，只跑一轮'}
                </p>
              </div>
            </div>
          </CardContent>
        </Card>
        </TabsContent>

        <TabsContent value="company" className="space-y-6 mt-4">
        {/* 公司要求 */}
        <Card className="animate-in fade-in slide-in-from-bottom-5 duration-700">
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <BiBuilding className="text-primary" />
              公司要求
            </CardTitle>
            <CardDescription>
              筛选项支持多选，选中任意一档即命中；全不选表示不限
            </CardDescription>
          </CardHeader>
          <CardContent>
            <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
              <ChipGroup
                label="学历要求"
                options={['不限', '博士', '硕士', '本科', '大专', '中专/中技', '高中', '初中及以下']}
                value={config.degree}
                onChange={(v) => setConfig({ ...config, degree: v })}
                hint="与猎聘站点的学历下拉一致；「不限」= 搜索时不限制学历（不带 eduLevel 参数）"
              />

              <ChipGroup
                label="公司人数"
                options={['1-49人', '50-99人', '100-499人', '500-999人', '1000-2000人', '2000-5000人', '5000-10000人', '10000人以上']}
                value={config.companySize}
                onChange={(v) => setConfig({ ...config, companySize: v })}
                hint="可多选；全不选表示不限"
              />

              <ChipGroup
                label="招聘者活跃度"
                options={['不限', '一天以内', '三天以内', '一周以内', '一个月以内']}
                value={config.activity}
                onChange={(v) => setConfig({ ...config, activity: v })}
                hint="与猎聘网站「招聘者活跃」一一对应；选「不限」= 不按活跃度筛（URL 不带 pubTime），可与其他档位同时勾选但不限优先"
              />
            </div>
          </CardContent>
        </Card>
        </TabsContent>

        <TabsContent value="salary" className="space-y-6 mt-4">
        {/* 薪资与经验 */}
        <Card className="animate-in fade-in slide-in-from-bottom-6 duration-700">
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <BiMoney className="text-primary" />
              薪资与经验
            </CardTitle>
            <CardDescription>选择平台薪资档位与工作年限</CardDescription>
          </CardHeader>
          <CardContent>
            <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
              <div className="space-y-2">
                <Label>薪资档位（可多选）</Label>
                <MultiSelect
                  options={LIEPIN_SALARY_OPTIONS}
                  selected={selectedSalary}
                  onChange={setSelectedSalary}
                  placeholder="选择薪资档位"
                />
                <div className="flex items-center gap-2 pt-1">
                  <span className="whitespace-nowrap text-xs text-muted-foreground">自定义</span>
                  <Input
                    type="number"
                    min={0}
                    placeholder="下限（万/年）"
                    value={customSalaryMin}
                    onChange={(e) => setCustomSalaryMin(e.target.value)}
                    className="max-w-[140px]"
                  />
                  <span className="text-muted-foreground">—</span>
                  <Input
                    type="number"
                    min={0}
                    placeholder="上限（万/年）"
                    value={customSalaryMax}
                    onChange={(e) => setCustomSalaryMax(e.target.value)}
                    className="max-w-[140px]"
                  />
                  <span className="text-xs text-muted-foreground">万/年</span>
                </div>
                <p className="text-xs text-muted-foreground">
                  与猎聘搜索页「薪资」档位严格对应（年薪，单位万），可多选；每个档位会单独展开搜索组合，
                  不选 = 不按薪资筛。这里只决定搜索筛选条件，不决定是否投递；投递只看「本地判定」的期望薪资（k/月）。
                </p>
              </div>
              <ChipGroup
                label="工作年限"
                options={['不限', '应届生', '1年以内', '1-3年', '3-5年', '5-10年', '10年以上']}
                value={config.experience}
                onChange={(v) => setConfig({ ...config, experience: v })}
                hint="可多选；「不限」与具体年限可同时勾选，让经验不限的岗位也纳入（选「不限」时该项不加到搜索 URL）"
              />
            </div>
          </CardContent>
        </Card>
        </TabsContent>

      </Tabs>

      {/* 退出确认弹框 */}
      {showLogoutDialog && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40">
          <div className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border border-gray-200 dark:border-neutral-800 animate-in fade-in zoom-in-95">
            <Card className="border-0">
              <CardHeader className="pb-2">
                <CardTitle className="text-lg flex items-center gap-2">
                  <BiLogOut className="text-red-500" />
                  确认退出登录
                </CardTitle>
              </CardHeader>
              <CardContent className="pt-0">
                <p className="text-sm text-muted-foreground mb-4">退出后将清除Cookie并切换为未登录状态。</p>
                <div className="flex justify-end gap-2">
                  <Button
                    variant="ghost"
                    onClick={() => setShowLogoutDialog(false)}
                    className="rounded-full px-4"
                  >
                    取消
                  </Button>
                  <Button
                    onClick={async () => {
                      await triggerLogout()
                      setShowLogoutDialog(false)
                    }}
                    className="rounded-full bg-gradient-to-r from-red-500 to-rose-600 hover:from-red-600 hover:to-rose-700 text-white px-4"
                  >
                    确认退出
                  </Button>
                </div>
              </CardContent>
            </Card>
          </div>
        </div>
      )}

      {/* 退出登录结果弹框 */}
      {loginTip && (
        <div className="fixed bottom-6 left-1/2 -translate-x-1/2 z-50 rounded-full bg-neutral-900/90 text-white text-sm px-5 py-2.5 shadow-xl">
          {loginTip}
        </div>
      )}

      {showLogoutResultDialog && logoutResult && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30" role="dialog" aria-modal="true">
          <div className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border border-gray-200 dark:border-neutral-800 animate-in fade-in zoom-in-95">
            <Card className="border-0">
              <CardHeader className="pb-2">
                <CardTitle className="text-lg flex items-center gap-2">
                  <BiLogOut className={logoutResult.success ? 'text-green-500' : 'text-red-500'} />
                  {logoutResult.success ? '退出登录成功' : '退出登录失败'}
                </CardTitle>
              </CardHeader>
              <CardContent className="pt-0">
                <p className="text-sm text-muted-foreground mb-4">{logoutResult.message}</p>
                <div className="flex justify-end gap-2">
                  <Button
                    onClick={() => setShowLogoutResultDialog(false)}
                    className={`rounded-full px-4 ${logoutResult.success ? 'bg-gradient-to-r from-green-500 to-emerald-600 hover:from-green-600 hover:to-emerald-700 text-white' : 'bg-gradient-to-r from-red-500 to-rose-600 hover:from-red-600 hover:to-rose-700 text-white'}`}
                  >
                    知道了
                  </Button>
                </div>
              </CardContent>
            </Card>
          </div>
        </div>
      )}

      {/* 保存结果弹框 */}
      {showSaveDialog && saveResult && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30" role="dialog" aria-modal="true">
          <div className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border border-gray-200 dark:border-neutral-800 animate-in fade-in zoom-in-95">
            <Card className="border-0">
              <CardHeader className="pb-2">
                <CardTitle className="text-lg flex items-center gap-2">
                  <BiSave className={saveResult.success ? 'text-green-500' : 'text-red-500'} />
                  {saveResult.success ? '保存成功' : '保存失败'}
                </CardTitle>
              </CardHeader>
              <CardContent className="pt-0">
                <p className="text-sm text-muted-foreground mb-4">{saveResult.message}</p>
                <div className="flex justify-end gap-2">
                  <Button
                    onClick={() => setShowSaveDialog(false)}
                    className={`rounded-full px-4 ${saveResult.success ? 'bg-gradient-to-r from-green-500 to-emerald-600 hover:from-green-600 hover:to-emerald-700 text-white' : 'bg-gradient-to-r from-red-500 to-rose-600 hover:from-red-600 hover:to-rose-700 text-white'}`}
                  >
                    知道了
                  </Button>
                </div>
              </CardContent>
            </Card>
          </div>
        </div>
      )}
    </div>
  )
}
