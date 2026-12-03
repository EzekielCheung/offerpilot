'use client'

import { useState, useEffect, useRef, useCallback } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { createPortal } from 'react-dom'
import { BiBriefcase, BiSave, BiSearch, BiMap, BiMoney, BiBuilding, BiTime, BiBarChart, BiTrash, BiPlus, BiPlay, BiPause, BiStop, BiLogOut, BiLogIn, BiX } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Tabs, TabsList, TabsTrigger, TabsContent } from '@/components/ui/tabs'
import PageHeader from '@/app/components/PageHeader'
import ActiveAccountChip from '@/app/components/ActiveAccountChip'
import { API_BASE } from '@/lib/api'

interface BossConfig {
  id?: number
  debugger?: number
  waitTime?: number
  keywords?: string
  cityCode?: string
  industry?: string
  jobType?: string
  experience?: string
  degree?: string
  salary?: string
  scale?: string
  stage?: string
  sayHi?: string
  allowRepeatChat?: number
  repeatChatMessages?: string
  filterDeadHr?: number
  deadStatus?: string
}

interface BossOption {
  id: number
  type: string
  name: string
  code: string
  // 可选的排序字段（来自后端/数据库），用于前端排序显示
  sort_order?: number
  sortOrder?: number
}

interface BossOptions {
  city: BossOption[]
  industry: BossOption[]
  experience: BossOption[]
  jobType: BossOption[]
  salary: BossOption[]
  degree: BossOption[]
  scale: BossOption[]
  stage: BossOption[]
}

interface BlacklistItem {
  id: number
  value: string
  type: string
}

export default function BossPage() {
  const [config, setConfig] = useState<BossConfig>({
    keywords: '',
    cityCode: '',
    industry: '',
    jobType: '',
    experience: '',
    degree: '',
    salary: '',
    scale: '',
    stage: '',
    allowRepeatChat: 0,
    filterDeadHr: 0,
  })
  // 关键词显示用（无括号无引号，逗号分隔）
  const [keywordsDisplay, setKeywordsDisplay] = useState<string>('')
  // 多选选中的代码集合（按括号列表保存）
  const [selectedCity, setSelectedCity] = useState<string[]>(['0'])
  // 城市多选的搜索过滤词（城市选项有 370+ 条，直接铺开会很难找）
  const [cityQuery, setCityQuery] = useState('')
  const [selectedIndustry, setSelectedIndustry] = useState<string[]>([])
  const [selectedExperience, setSelectedExperience] = useState<string[]>([])
  const [selectedDegree, setSelectedDegree] = useState<string[]>([])
  const [selectedScale, setSelectedScale] = useState<string[]>([])
  const [selectedStage, setSelectedStage] = useState<string[]>([])
  const [selectedSalary, setSelectedSalary] = useState<string[]>([])
  const [options, setOptions] = useState<BossOptions>({
    city: [],
    industry: [],
    experience: [],
    jobType: [],
    salary: [],
    degree: [],
    scale: [],
    stage: [],
  })
  const [blacklist, setBlacklist] = useState<BlacklistItem[]>([])
  const [newBlacklistKeyword, setNewBlacklistKeyword] = useState('')
  const [blacklistType, setBlacklistType] = useState('company') // 默认为公司
  const [loading, setLoading] = useState(true)
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [loginTip, setLoginTip] = useState<string | null>(null)
  // 提示条自动消失的定时器句柄：组件卸载时必须清掉，否则会在已卸载组件上 setState
  const loginTipTimerRef = useRef<number | null>(null)
  const [isDelivering, setIsDelivering] = useState(false)
  // 断点续跑：暂停中仍算"运行中"（isDelivering=true），用这个字段单独区分按钮该显示「暂停」还是「继续」
  const [isPaused, setIsPaused] = useState(false)
  // 账号级封禁冷却：后端 /api/boss/status 早就返回了 banned / banRemainingMs / banReason，
  // 但前端一直没消费 —— 结果 403 收尾后按钮无声变回「开始投递」，用户不知道为什么，
  // 反复点开始（实测 13:18~13:35 连点 5 次全被拒）。这里把状态显式渲染出来。
  const [banRemainingMs, setBanRemainingMs] = useState(0)
  const [banReason, setBanReason] = useState('')
  const [checkingLogin, setCheckingLogin] = useState(true)
  const [showLogoutDialog, setShowLogoutDialog] = useState(false)
  const [showSaveDialog, setShowSaveDialog] = useState(false)
  // title 可选：这个弹框既用于保存结果，也用于投递启动失败等提示
  const [saveResult, setSaveResult] = useState<{ success: boolean; message: string; title?: string } | null>(null)
  const [showLogoutResultDialog, setShowLogoutResultDialog] = useState(false)
  const [logoutResult, setLogoutResult] = useState<{ success: boolean; message: string } | null>(null)
  // 简历文件（PDF 或图片）。Boss 聊天窗口的「发简历」弹层支持 PDF，附件简历走这个文件。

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
              setIsLoggedIn(data.bossLoggedIn || false)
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
              if (data.platform === 'boss') {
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

  const fetchAllData = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/boss/config`)
      const data = await response.json()

      console.log('Fetched data:', data)
      console.log('Blacklist:', data.blacklist)

      if (data.config) {
        // 规范化职位类型：后端可能返回单值或括号列表，此处取第一个值用于下拉回显
        const normalizeJobType = (raw?: string): string => {
          if (!raw) return ''
          const list = parseListString(raw)
          if (list.length > 0) return list[0]
          return raw
        }
        setConfig({
          ...data.config,
          allowRepeatChat: data.config.allowRepeatChat ?? 0,
          repeatChatMessages: data.config.repeatChatMessages ?? '',
          jobType: normalizeJobType(data.config.jobType),
        })
        // 将后端存储的关键词（可能是 JSON 数组或括号列表）转为展示用逗号分隔文本
        const toDisplayKeywords = (raw?: string): string => {
          if (!raw) return ''
          const s = raw.trim()
          // 尝试作为 JSON 数组解析
          if (s.startsWith('[') && s.endsWith(']')) {
            try {
              const arr = JSON.parse(s)
              if (Array.isArray(arr)) {
                return arr.map((v) => String(v).trim()).filter((v) => v.length > 0).join(', ')
              }
            } catch (_) {
              // 非严格 JSON，如 [a,b]，走拆括号与逗号分隔
              const inner = s.slice(1, -1)
              return inner
                .split(',')
                .map((v) => v.trim().replace(/^"|"$/g, ''))
                .filter((v) => v.length > 0)
                .join(', ')
            }
          }
          // 普通文本：直接返回，去掉多余空格
          return s
        }
        setKeywordsDisplay(toDisplayKeywords(data.config.keywords))
        // 解析括号列表为数组
        setSelectedIndustry(parseListString(data.config.industry))
        setSelectedExperience(parseListString(data.config.experience))
        setSelectedDegree(parseListString(data.config.degree))
        setSelectedScale(parseListString(data.config.scale))
        setSelectedStage(parseListString(data.config.stage))
        setSelectedSalary(parseListString(data.config.salary))
      }
      if (data.options) {
        // 按 sort_order 或固定名称顺序排序；都没有时按名称兜底
        const CITY_ORDER = [
          // 顶层：全国 + 一线（北上广深）
          '全国','北京','上海','广州','深圳',
          // 准一线（图片顺序，从上到下）
          '杭州','成都','南京',
          '武汉','苏州','重庆','天津',
          '长沙','青岛','宁波','无锡',
          '西安','郑州','合肥','厦门','东莞',
          // 二线（图片顺序）
          '济南','福州','佛山','昆明','大连','沈阳','常州','哈尔滨','南昌','泉州',
          '南通','烟台','温州','贵阳','南宁','石家庄','长春','嘉兴','珠海','太原',
          '绍兴','金华','潍坊','徐州','惠州','台州','扬州','中山','乌鲁木齐','兰州',
          // 省会补充（图片底部出现的省会/直辖市）
          '海口','呼和浩特','银川'
        ]
        const orderMap = new Map<string, number>(CITY_ORDER.map((n, i) => [n, i + 1]))
        // 城市排序：仅在后端提供 sortOrder 时按其排序；否则保留后端返回顺序
        const cityList = data.options.city || []
        const cityHasOrder = cityList.some((o: BossOption) => o.sortOrder != null || o.sort_order != null)
        let sortedCity = cityHasOrder
          ? [...cityList]
              .map((o, idx) => ({ o, idx }))
              .sort((a, b) => {
                const ar = a.o.sortOrder ?? a.o.sort_order
                const br = b.o.sortOrder ?? b.o.sort_order
                if (ar == null && br == null) return a.idx - b.idx // 都无排序，保持原序
                if (ar == null) return 1 // 无排序的排在已排序之后，保持原序
                if (br == null) return -1
                if (ar !== br) return ar - br
                return a.idx - b.idx // 稳定排序
              })
              .map(({ o }) => o)
          : cityList

        // 兜底：如果后端未返回『不限』（code='0'），前端补充一个，确保可选
        const hasUnlimitedCity = sortedCity.some((c: BossOption) => c.code === '0' || c.name === '不限')
        if (!hasUnlimitedCity) {
          sortedCity = [{ id: -1, type: 'city', name: '不限', code: '0', sortOrder: 0 }, ...sortedCity]
        }

        // 行业排序：仅在后端提供 sortOrder 时按其排序；否则保留后端返回顺序
        const industryList = data.options.industry || []
        const industryHasOrder = industryList.some((o: BossOption) => o.sortOrder != null || o.sort_order != null)
        const sortedIndustry = industryHasOrder
          ? [...industryList]
              .map((o, idx) => ({ o, idx }))
              .sort((a, b) => {
                const ar = a.o.sortOrder ?? a.o.sort_order
                const br = b.o.sortOrder ?? b.o.sort_order
                if (ar == null && br == null) return a.idx - b.idx
                if (ar == null) return 1
                if (br == null) return -1
                if (ar !== br) return ar - br
                return a.idx - b.idx
              })
              .map(({ o }) => o)
          : industryList

        setOptions({
          ...data.options,
          city: sortedCity,
          industry: sortedIndustry,
        })

        // 将配置中的中文值映射为代码，用于UI显示与选择匹配
        const toCodes = (opts: BossOption[], items: string[]) => {
          const codeSet = new Set(opts.map(o => o.code))
          return items.map(it => {
            if (codeSet.has(it)) return it
            const byName = opts.find(o => o.name === it)
            return byName ? byName.code : it
          })
        }

        // 城市：支持多选，中文名/代码都统一成 code 回显；空值 = 不限（code 0）
        const cityCodes = toCodes(sortedCity, parseListString(data.config?.cityCode))
        setSelectedCity(cityCodes.length > 0 ? cityCodes : ['0'])

        // 职位类型：若当前为中文名，转换为对应的 code 以在下拉中回显
        const currentJobTypeRaw = data.config?.jobType || ''
        const currentJobTypeHead = (() => {
          const list = parseListString(currentJobTypeRaw)
          return list.length > 0 ? list[0] : currentJobTypeRaw
        })()
        const jobTypeMatchByCode = (data.options.jobType || []).find((t: BossOption) => t.code === currentJobTypeHead)
        const jobTypeMatchByName = (data.options.jobType || []).find((t: BossOption) => t.name === currentJobTypeHead)
        const normalizedJobType = jobTypeMatchByCode ? jobTypeMatchByCode.code : (jobTypeMatchByName ? jobTypeMatchByName.code : '')
        setConfig(prev => ({ ...prev, jobType: normalizedJobType }))

        // HR活跃过滤开关：后端为 0/1，前端直接回显为数字
        const normalizedFilterDeadHr = (data.config?.filterDeadHr ?? 0)
        setConfig(prev => ({ ...prev, filterDeadHr: normalizedFilterDeadHr }))

        // 其它多选选项：将中文名称转换为代码以匹配 MultiSelect 的 selected
        setSelectedIndustry(toCodes(data.options.industry || [], parseListString(data.config?.industry)))
        setSelectedExperience(toCodes(data.options.experience || [], parseListString(data.config?.experience)))
        setSelectedDegree(toCodes(data.options.degree || [], parseListString(data.config?.degree)))
        setSelectedScale(toCodes(data.options.scale || [], parseListString(data.config?.scale)))
        setSelectedStage(toCodes(data.options.stage || [], parseListString(data.config?.stage)))
        setSelectedSalary(toCodes(data.options.salary || [], parseListString(data.config?.salary)))
      }
      if (data.blacklist) {
        // 兼容处理：将type为'boss'的旧数据视为'company'
        const normalizedBlacklist = data.blacklist.map((item: BlacklistItem) => ({
          ...item,
          type: item.type === 'boss' ? 'company' : item.type
        }))
        console.log('Normalized blacklist:', normalizedBlacklist)
        setBlacklist(normalizedBlacklist)
      }
    } catch (error) {
      console.error('Failed to fetch data:', error)
    } finally {
      setLoading(false)
    }
  }

  // 同步后端投递任务状态：让「停止投递」按钮在页面刷新后仍能正确显示
  const syncDeliveryStatus = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/boss/status`)
      const data = await response.json()
      if (data && typeof data.isRunning === 'boolean') {
        setIsDelivering(data.isRunning)
      }
      // 断点续跑：同步暂停态，页面刷新后按钮也能正确显示「继续投递」
      setIsPaused(data?.paused === true)
      // 封禁冷却：用后端给的实时剩余毫秒，5 秒轮询一次自然就是倒计时。
      // 只在 banned=true 时采信，避免后端字段缺失时把 0 当成解封。
      const remaining = Number(data?.banRemainingMs) || 0
      setBanRemainingMs(data?.banned ? remaining : 0)
      setBanReason(data?.banned ? (data.banReason || '') : '')
      // 上次任务是被进程重启打断的：明确告诉用户，别让它无声地变回「开始投递」
      if (data?.interrupted) {
        setLoginTip('上次任务被进程重启打断，未正常收尾')
      }
    } catch (error) {
      // 后端不可用时静默忽略，避免页面加载报错
      console.warn('Failed to sync boss delivery status:', error)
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

  // 工具：解析括号列表字符串为数组，如 "[a,b]" 或 "a,b"
  const parseListString = (raw?: string): string[] => {
    if (!raw) return []
    let s = raw.trim()
    if (s.startsWith('[') && s.endsWith(']')) {
      s = s.slice(1, -1)
    }
    if (!s) return []
    return s
      .split(',')
      .map(v => v.trim().replace(/^"|"$/g, ''))
      .filter(v => v.length > 0)
  }

  // 工具：将数组转为括号列表字符串
  const toBracketList = (list: string[]): string => {
    if (!list || list.length === 0) return ''
    return `[${list.join(',')}]`
  }

  // 城市多选：'0' 表示不限（全国）。选「不限」会清掉其它城市；
  // 取消最后一个城市时自动回到「不限」，避免出现一个城市都没选、任务空跑。
  const toggleCityCode = (code: string) => {
    setSelectedCity((cur) => {
      if (code === '0') return ['0']
      const withoutAll = cur.filter((c) => c !== '0')
      const next = withoutAll.includes(code)
        ? withoutAll.filter((c) => c !== code)
        : [...withoutAll, code]
      return next.length > 0 ? next : ['0']
    })
  }

  const handleSave = async (silent: boolean = false, overrides?: Partial<BossConfig>) => {
    try {
      // 组装要保存的负载：多选使用括号列表
      const payload: BossConfig = {
        ...config,
        // 覆盖字段（用于失焦时使用当前控件值，避免异步状态滞后）
        ...(overrides || {}),
        // 关键词：前端发送逗号分隔的纯文本，后端统一组装为 JSON 列表
        keywords: keywordsDisplay,
        cityCode: toBracketList(selectedCity.length > 0 ? selectedCity : ['0']),
        industry: toBracketList(selectedIndustry),
        experience: toBracketList(selectedExperience),
        degree: toBracketList(selectedDegree),
        scale: toBracketList(selectedScale),
        stage: toBracketList(selectedStage),
        salary: toBracketList(selectedSalary),
      }
      const response = await fetch(`${API_BASE}/api/boss/config`, {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(payload),
      })

      if (response.ok) {
        // 统一保存 Cookie（Boss）
        try {
          await fetch(`${API_BASE}/api/cookie/save?platform=boss`, { method: 'POST' })
        } catch (e) {
          console.warn('保存 Cookie 失败（Boss）:', e)
        }

        fetchAllData()
        if (!silent) {
          setSaveResult({ success: true, message: '保存成功，配置与Cookie已更新。' })
          setShowSaveDialog(true)
        }
      } else {
        // 保存失败：不弹框，记录日志
        console.warn('保存失败：后端返回非 2xx 状态')
        if (!silent) {
          setSaveResult({ success: false, message: '保存失败：后端返回异常状态。' })
          setShowSaveDialog(true)
        }
      }
    } catch (error) {
      console.error('Failed to save config:', error)
      // 保存失败：不弹框
      if (!silent) {
        setSaveResult({ success: false, message: '保存失败：网络或服务异常。' })
        setShowSaveDialog(true)
      }
    }
  }

  const handleAddBlacklist = async () => {
    if (!newBlacklistKeyword.trim()) {
      // 输入为空：不弹框，直接返回
      return
    }

    try {
      const response = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({
          value: newBlacklistKeyword,
          type: blacklistType, // 使用选中的类型
        }),
      })

      if (response.ok) {
        setNewBlacklistKeyword('')
        fetchAllData()
      } else {
        // 添加失败：不弹框
        console.warn('添加黑名单失败：后端返回非 2xx 状态')
      }
    } catch (error) {
      console.error('Failed to add blacklist:', error)
      // 添加失败：不弹框
    }
  }

  const handleDeleteBlacklist = async (id: number) => {
    try {
      const response = await fetch(`${API_BASE}/api/boss/config/blacklist/${id}`, {
        method: 'DELETE',
      })

      if (response.ok) {
        fetchAllData()
      } else {
        // 删除失败：不弹框
        console.warn('删除黑名单失败：后端返回非 2xx 状态')
      }
    } catch (error) {
      console.error('Failed to delete blacklist:', error)
      // 删除失败：不弹框
    }
  }

  const handleStartDelivery = async () => {
    try {
      setIsDelivering(true)
      setIsPaused(false)
      const response = await fetch(`${API_BASE}/api/boss/start`, {
        method: 'POST',
      })
      const data = await response.json()

      if (data.success) {
        // 启动成功：不弹框，进度通过 SSE 推送
      } else {
        // 启动失败必须让用户看见。
        // 之前这里只写 console.warn，后端返回"请先登录"或"任务已在运行中"时，
        // 界面上一点反应都没有，看着就像按钮坏了。
        console.warn('启动失败：', data.message)
        setSaveResult({ success: false, title: '启动失败', message: data.message || '启动投递失败，请查看后端日志' })
        setShowSaveDialog(true)
        setIsDelivering(false)
      }
    } catch (error) {
      console.error('Failed to start delivery:', error)
      setSaveResult({
        success: false,
        title: '启动失败',
        message: `无法连接后端服务（${API_BASE}），请确认服务已启动`,
      })
      setShowSaveDialog(true)
      setIsDelivering(false)
    }
  }

  const handlePauseDelivery = async () => {
    try {
      setIsPaused(true)
      const response = await fetch(`${API_BASE}/api/boss/pause`, { method: 'POST' })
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
      const response = await fetch(`${API_BASE}/api/boss/resume`, { method: 'POST' })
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
    try {
      setIsPaused(false)
      const response = await fetch(`${API_BASE}/api/boss/stop`, {
        method: 'POST',
      })
      const data = await response.json()

      if (data.success) {
        // 停止成功：不弹框
        setIsDelivering(false)
      } else {
        // 停止失败：也要将状态设置为未投递（因为可能任务已经结束）
        console.warn('停止失败：', data.message)
        setIsDelivering(false)
      }
    } catch (error) {
      console.error('Failed to stop delivery:', error)
      // 停止失败：也要将状态设置为未投递
      setIsDelivering(false)
    }
  }

  const handleLogin = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/boss/login`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      setLoginTip(data?.message || '已在浏览器打开Boss登录页，请扫码')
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

  const triggerLogout = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/boss/logout`, { method: 'POST' })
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

  // 封禁倒计时的展示文案：5 秒轮询刷新一次 banRemainingMs，精度足够
  const cooldownText = (() => {
    const totalMin = Math.ceil(banRemainingMs / 60000)
    const h = Math.floor(totalMin / 60)
    const m = totalMin % 60
    return h > 0 ? `${h} 小时 ${m} 分` : `${m} 分钟`
  })()

  // 手动解除封禁冷却：封禁记录按平台记、不认账号，用户换号后需要这个入口。
  // 清完立刻把本地状态归零，避免还要等下一次 5 秒轮询。
  const handleClearBan = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/boss/clear-ban`, { method: 'POST' })
      const data = await response.json()
      if (data?.success) {
        setBanRemainingMs(0)
        setBanReason('')
        setLoginTip('已解除封禁冷却，可以重新开始投递')
      } else {
        setSaveResult({ success: false, title: '解除封禁失败', message: data?.message || '未知错误' })
      }
    } catch (error) {
      setSaveResult({ success: false, title: '解除封禁失败', message: String(error) })
    }
  }

  return (
    <div className="space-y-8">
      <PageHeader
        icon={<BiBriefcase className="text-2xl" />}
        title="Boss直聘配置"
        subtitle="配置Boss直聘平台的求职参数"
        iconClass="text-teal-600 dark:text-teal-300"
        accentBgClass="bg-teal-500/10 ring-1 ring-teal-500/20"
        actions={
          <div className="flex items-center gap-2">
            {checkingLogin ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 检查登录中...
              </Button>
            ) : !isLoggedIn ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 请先登录Boss
              </Button>
            ) : banRemainingMs > 0 ? (
              // 封禁优先于 isDelivering：点「开始」时前端会乐观置 true，
              // 但后端拒绝启动，5 秒后轮询又翻回来，会出现"闪一下"的假象。
              // 这里直接禁点并显示解封倒计时，用户不必再反复试。
              <Button size="sm" disabled title={banReason || '账号被站点限制访问'}
                className="rounded-full bg-gray-400 text-white cursor-not-allowed px-4 shadow">
                <BiStop className="mr-1" /> 账号封禁 · {cooldownText}后解封
              </Button>
            ) : isDelivering ? (
              <>
                {/* 断点续跑：暂停/继续与停止并列；暂停时任务仍在运行，只是停在检查点等待 */}
                {isPaused ? (
                  <Button onClick={handleResumeDelivery} size="sm" className="rounded-full bg-gradient-to-r from-teal-500 to-green-500 hover:from-teal-600 hover:to-green-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                    <BiPlay className="mr-1" /> 继续投递
                  </Button>
                ) : (
                  <Button onClick={handlePauseDelivery} size="sm" className="rounded-full bg-gradient-to-r from-amber-500 to-orange-500 hover:from-amber-600 hover:to-orange-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                    <BiPause className="mr-1" /> 暂停投递
                  </Button>
                )}
                <Button onClick={handleStopDelivery} size="sm" className="rounded-full bg-gradient-to-r from-red-500 to-rose-600 hover:from-red-600 hover:to-rose-700 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                  <BiStop className="mr-1" /> 停止投递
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
            <Button onClick={() => handleSave(false)} size="sm" className="rounded-md bg-teal-600 hover:bg-teal-700 text-white px-4 font-medium shadow-sm transition-colors duration-200">
              <BiSave className="mr-1" /> 保存配置
            </Button>
          </div>
        }
      />

      <ActiveAccountChip platform="boss" />

      {/* 封禁期间常驻提示：解释按钮为什么是灰的，避免用户反复点「开始投递」 */}
      {banRemainingMs > 0 && (
        <div className="rounded-lg border border-amber-400/60 bg-amber-50 px-4 py-3 text-sm text-amber-900 dark:bg-amber-950/30 dark:text-amber-200">
          <div className="font-medium">Boss 账号已被站点限制访问（403）</div>
          <div className="mt-1">
            约 {cooldownText}后自动解除，期间不会发起任何投递。请勿反复点击开始 ——
            冷却期内继续请求只会加重风控标记。
          </div>
          <div className="mt-2 flex flex-wrap items-center gap-3">
            <Button onClick={handleClearBan} size="sm"
              className="rounded-full bg-amber-600 px-3 text-white shadow-sm transition-colors hover:bg-amber-700">
              我已更换账号 · 解除封禁
            </Button>
            <span className="text-xs opacity-75">
              仅当确实换了新账号时点，否则同一个号重投会立刻再撞 403。
            </span>
          </div>
          {banReason && (
            <div className="mt-1 break-all text-xs opacity-75">原因：{banReason}</div>
          )}
        </div>
      )}

      <Tabs defaultValue="config" className="w-full">
        <TabsList className="w-full justify-start rounded-xl border-slate-200 bg-white/60 p-1.5 dark:border-white/10 dark:bg-white/5">
          <TabsTrigger value="config" className="flex-1 text-xs sm:text-sm">搜索配置</TabsTrigger>
          <TabsTrigger value="salary" className="flex-1 text-xs sm:text-sm">薪资与经验</TabsTrigger>
          <TabsTrigger value="company" className="flex-1 text-xs sm:text-sm">公司要求</TabsTrigger>
          <TabsTrigger value="blacklist" className="flex-1 text-xs sm:text-sm">黑名单管理</TabsTrigger>
        </TabsList>

        <TabsContent value="config" className="space-y-6 mt-4">
          {/* 搜索配置 */}
          <Card className="animate-in fade-in slide-in-from-bottom-5 duration-700">
            <CardHeader>
              <CardTitle className="flex items-center gap-2">
                <BiSearch className="text-primary" />
                搜索配置
              </CardTitle>
              <CardDescription>设置职位搜索关键词和目标城市</CardDescription>
            </CardHeader>
            <CardContent>
              <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
                <div className="space-y-2">
                  <Label htmlFor="keywords">搜索关键词</Label>
                  <Input
                    id="keywords"
                    value={keywordsDisplay}
                    onChange={(e) => setKeywordsDisplay(e.target.value)}
                    placeholder="例如：Java开发工程师"
                  />
                  <p className="text-xs text-muted-foreground">职位搜索的关键词</p>
                </div>

                <div className="space-y-2 md:col-span-3">
                  <div className="flex items-center justify-between">
                    <Label>工作城市（可多选）</Label>
                    <span className="text-xs text-muted-foreground">
                      已选 {selectedCity.includes('0') ? '不限' : selectedCity.length + ' 个'}
                    </span>
                  </div>
                  <Input
                    value={cityQuery}
                    onChange={(e) => setCityQuery(e.target.value)}
                    placeholder="搜索城市，例如：北京 / 杭州"
                  />
                  <div className="flex flex-wrap gap-2 max-h-56 overflow-auto rounded-lg border border-input p-3">
                    {options.city
                      .filter((c) => !cityQuery.trim() || c.name.includes(cityQuery.trim()))
                      .map((city) => {
                        const active = selectedCity.includes(city.code)
                        return (
                          <button
                            key={city.id}
                            type="button"
                            onClick={() => toggleCityCode(city.code)}
                            className={
                              'rounded-full px-3 py-1 text-xs transition-colors border ' +
                              (active
                                ? 'bg-teal-500 text-white border-teal-500'
                                : 'bg-transparent text-muted-foreground border-input hover:border-teal-400')
                            }
                          >
                            {city.name}
                          </button>
                        )
                      })}
                  </div>
                  <p className="text-xs text-muted-foreground">
                    可多选：每个城市各跑一轮关键词；选「不限」= 全国，只跑一轮
                  </p>
                </div>

              <div className="space-y-2">
                <Label htmlFor="jobType">职位类型</Label>
                <Select
                  id="jobType"
                  value={config.jobType || ''}
                  onChange={(e) => setConfig({ ...config, jobType: e.target.value })}
                >
                  {options.jobType.map((type) => (
                    <option key={type.id} value={type.code}>
                      {type.name}
                    </option>
                  ))}
                </Select>
                <p className="text-xs text-muted-foreground">选择职位类型</p>
              </div>

              <div className="space-y-2">
                <Label>公司行业</Label>
                <MultiSelect
                  options={options.industry}
                  selected={selectedIndustry}
                    onChange={setSelectedIndustry}
                    placeholder="选择公司行业"
                  />
                  <p className="text-xs text-muted-foreground">可多选</p>
                </div>
              
              {/* HR活跃过滤开关 */}
              <div className="space-y-2">
                <Label htmlFor="filterDeadHr">HR活跃过滤</Label>
                <Select
                  id="filterDeadHr"
                  value={String(config.filterDeadHr ?? 0)}
                  onChange={(e) => setConfig({ ...config, filterDeadHr: Number(e.target.value) })}
                >
                  <option value="0">关闭</option>
                  <option value="1">开启</option>
                </Select>
                <p className="text-xs text-muted-foreground">开启后只保留活跃状态为「今日 / 一日内 / 三日内」的HR，其余一律过滤，但仍保存数据。</p>
              </div>
              </div>
            </CardContent>
        </Card>
        </TabsContent>

        <TabsContent value="salary" className="space-y-6 mt-4">
        {/* 薪资和经验 */}
        <Card className="animate-in fade-in slide-in-from-bottom-6 duration-700">
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <BiMoney className="text-primary" />
              薪资与经验要求
            </CardTitle>
            <CardDescription>设置薪资待遇和工作经验要求</CardDescription>
          </CardHeader>
          <CardContent>
            <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
              <div className="space-y-2">
                <Label>薪资待遇</Label>
                <MultiSelect
                  options={options.salary}
                  selected={selectedSalary}
                  onChange={setSelectedSalary}
                  placeholder="选择薪资待遇"
                />
                <p className="text-xs text-muted-foreground">选项来源：字典表 type=salary（可多选）</p>
              </div>
              <div className="space-y-2">
                <Label>工作经验</Label>
                <MultiSelect
                  options={options.experience}
                  selected={selectedExperience}
                  onChange={setSelectedExperience}
                  placeholder="选择工作经验"
                />
              </div>
            </div>
          </CardContent>
        </Card>
        </TabsContent>

        <TabsContent value="company" className="space-y-6 mt-4">
        {/* 公司要求 */}
        <Card className="animate-in fade-in slide-in-from-bottom-7 duration-700">
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <BiBuilding className="text-primary" />
              公司要求
            </CardTitle>
            <CardDescription>设置目标公司的规模和融资阶段</CardDescription>
          </CardHeader>
          <CardContent>
            <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
              <div className="space-y-2">
                <Label>学历要求</Label>
                <MultiSelect
                  options={options.degree}
                  selected={selectedDegree}
                  onChange={setSelectedDegree}
                  placeholder="选择学历要求"
                />
              </div>

              <div className="space-y-2">
                <Label>公司规模</Label>
                <MultiSelect
                  options={options.scale}
                  selected={selectedScale}
                  onChange={setSelectedScale}
                  placeholder="选择公司规模"
                />
              </div>

              <div className="space-y-2">
                <Label>融资阶段</Label>
                <MultiSelect
                  options={options.stage}
                  selected={selectedStage}
                  onChange={setSelectedStage}
                  placeholder="选择融资阶段"
                />
              </div>
            </div>
          </CardContent>
        </Card>
        </TabsContent>

        <TabsContent value="blacklist" className="space-y-6 mt-4">
        {/* 黑名单管理 */}
        <Card className="animate-in fade-in slide-in-from-bottom-8 duration-700">
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <BiSearch className="text-primary" />
              黑名单管理 ({blacklist.length} 条)
            </CardTitle>
            <CardDescription>添加或删除不想投递的公司、职位或HR</CardDescription>
          </CardHeader>
          <CardContent>
            <div className="space-y-6">
              {/* 添加黑名单 */}
              <div className="flex gap-2">
                <Select
                  value={blacklistType}
                  onChange={(e) => setBlacklistType(e.target.value)}
                  className="w-32"
                >
                  <option value="company">公司</option>
                  <option value="job">岗位</option>
                  <option value="recruiter">HR</option>
                </Select>
                <Input
                  value={newBlacklistKeyword}
                  onChange={(e) => setNewBlacklistKeyword(e.target.value)}
                  placeholder={`输入${blacklistType === 'company' ? '公司名称' : blacklistType === 'job' ? '岗位关键词' : 'HR职位'}关键词`}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') {
                      handleAddBlacklist()
                    }
                  }}
                />
                <Button onClick={handleAddBlacklist} className="whitespace-nowrap">
                  <BiPlus />
                  添加
                </Button>
              </div>

              {/* 黑名单列表 - 按类型分组显示 */}
              <div className="space-y-6">
                {/* 公司黑名单 */}
                <div>
                  <h3 className="text-sm font-semibold mb-3 flex items-center gap-2">
                    <BiBuilding className="text-orange-500" />
                    <span>公司黑名单 ({blacklist.filter(item => item.type === 'company').length})</span>
                  </h3>
                  <div className="space-y-2">
                    {blacklist.filter(item => item.type === 'company').length === 0 ? (
                      <div className="text-center py-4 text-muted-foreground bg-muted/30 rounded-lg">
                        <p className="text-xs">暂无公司黑名单</p>
                      </div>
                    ) : (
                      blacklist.filter(item => item.type === 'company').map((item) => (
                        <div
                          key={item.id}
                          className="flex items-center justify-between p-3 bg-orange-50 dark:bg-orange-950/20 rounded-lg border border-orange-200 dark:border-orange-800"
                        >
                          <span className="text-sm">{item.value}</span>
                          <Button
                            variant="ghost"
                            size="sm"
                            onClick={() => handleDeleteBlacklist(item.id)}
                            className="text-red-500 hover:text-red-700 hover:bg-red-50"
                          >
                            <BiTrash />
                          </Button>
                        </div>
                      ))
                    )}
                  </div>
                </div>

                {/* 岗位黑名单 */}
                <div>
                  <h3 className="text-sm font-semibold mb-3 flex items-center gap-2">
                    <BiBriefcase className="text-teal-600 dark:text-teal-400" />
                    <span>岗位黑名单 ({blacklist.filter(item => item.type === 'job').length})</span>
                  </h3>
                  <div className="space-y-2">
                    {blacklist.filter(item => item.type === 'job').length === 0 ? (
                      <div className="text-center py-4 text-muted-foreground bg-muted/30 rounded-lg">
                        <p className="text-xs">暂无岗位黑名单</p>
                      </div>
                    ) : (
                      blacklist.filter(item => item.type === 'job').map((item) => (
                        <div
                          key={item.id}
                          className="flex items-center justify-between p-3 bg-teal-50 dark:bg-teal-950/20 rounded-lg border border-teal-200 dark:border-teal-800"
                        >
                          <span className="text-sm">{item.value}</span>
                          <Button
                            variant="ghost"
                            size="sm"
                            onClick={() => handleDeleteBlacklist(item.id)}
                            className="text-red-500 hover:text-red-700 hover:bg-red-50"
                          >
                            <BiTrash />
                          </Button>
                        </div>
                      ))
                    )}
                  </div>
                </div>

                {/* HR黑名单 */}
                <div>
                  <h3 className="text-sm font-semibold mb-3 flex items-center gap-2">
                    <BiSearch className="text-green-500" />
                    <span>HR黑名单 ({blacklist.filter(item => item.type === 'recruiter').length})</span>
                  </h3>
                  <div className="space-y-2">
                    {blacklist.filter(item => item.type === 'recruiter').length === 0 ? (
                      <div className="text-center py-4 text-muted-foreground bg-muted/30 rounded-lg">
                        <p className="text-xs">暂无HR黑名单</p>
                      </div>
                    ) : (
                      blacklist.filter(item => item.type === 'recruiter').map((item) => (
                        <div
                          key={item.id}
                          className="flex items-center justify-between p-3 bg-green-50 dark:bg-green-950/20 rounded-lg border border-green-200 dark:border-green-800"
                        >
                          <span className="text-sm">{item.value}</span>
                          <Button
                            variant="ghost"
                            size="sm"
                            onClick={() => handleDeleteBlacklist(item.id)}
                            className="text-red-500 hover:text-red-700 hover:bg-red-50"
                          >
                            <BiTrash />
                          </Button>
                        </div>
                      ))
                    )}
                  </div>
                </div>
              </div>
            </div>
          </CardContent>
        </Card>

        
        </TabsContent>
      </Tabs>

      {/* 统计卡片已移除 */}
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

      {/* 登录提示条 */}
      {loginTip && (
        <div className="fixed bottom-6 left-1/2 -translate-x-1/2 z-50 rounded-full bg-neutral-900/90 text-white text-sm px-5 py-2.5 shadow-xl">
          {loginTip}
        </div>
      )}

      {/* 退出登录结果弹框 */}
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
                  {saveResult.title ?? (saveResult.success ? '保存成功' : '保存失败')}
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

// 多选下拉组件（简单版），按代码选择并显示名称
function MultiSelect({
  options,
  selected,
  onChange,
  placeholder,
  onClose,
}: {
  options: BossOption[]
  selected: string[]
  onChange: (v: string[]) => void
  placeholder?: string
  onClose?: () => void
}) {
  const [open, setOpen] = useState(false)
  const [mounted, setMounted] = useState(false)
  const wrapperRef = useRef<HTMLDivElement>(null)
  const buttonRef = useRef<HTMLButtonElement>(null)
  const dropdownRef = useRef<HTMLDivElement>(null)
  const [dropdownPosition, setDropdownPosition] = useState({ top: 0, left: 0, width: 0 })

  // 确保组件已挂载（解决 SSR 问题）
  useEffect(() => {
    setMounted(true)
  }, [])

  // 计算下拉框位置
  const updatePosition = useCallback(() => {
    if (buttonRef.current) {
      const rect = buttonRef.current.getBoundingClientRect()
      setDropdownPosition({
        top: rect.bottom + 8,
        left: rect.left,
        width: rect.width,
      })
    }
  }, [])

  // 打开时计算位置
  useEffect(() => {
    if (open) {
      updatePosition()
      // 监听滚动和窗口大小变化，更新位置
      const handleUpdate = () => updatePosition()
      window.addEventListener('scroll', handleUpdate, true)
      window.addEventListener('resize', handleUpdate)
      return () => {
        window.removeEventListener('scroll', handleUpdate, true)
        window.removeEventListener('resize', handleUpdate)
      }
    }
  }, [open, updatePosition])

  // 点击组件外部或焦点移出时关闭下拉
  useEffect(() => {
    const handleOutsideClick = (e: MouseEvent) => {
      if (!open) return
      const target = e.target as Node
      // 检查点击是否在按钮或下拉框内
      const clickedButton = wrapperRef.current?.contains(target)
      const clickedDropdown = dropdownRef.current?.contains(target)

      console.log('[MultiSelect] 外部点击检测', {
        clickedButton,
        clickedDropdown,
        targetElement: (target as HTMLElement)?.tagName,
        targetClass: (target as HTMLElement)?.className
      })

      if (!clickedButton && !clickedDropdown) {
        console.log('[MultiSelect] 检测到外部点击，关闭下拉框')
        setOpen(false)
        onClose?.()
      } else {
        console.log('[MultiSelect] 点击在组件内部，保持打开')
      }
    }
    const handleEscape = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        console.log('[MultiSelect] ESC 键关闭')
        setOpen(false)
        onClose?.()
      }
    }

    if (open) {
      console.log('[MultiSelect] 下拉框打开，注册监听器')
      // 使用 setTimeout 确保 DOM 已更新
      setTimeout(() => {
        document.addEventListener('mousedown', handleOutsideClick)
        document.addEventListener('keydown', handleEscape)
      }, 0)
    }

    return () => {
      if (open) {
        console.log('[MultiSelect] 移除监听器')
      }
      document.removeEventListener('mousedown', handleOutsideClick)
      document.removeEventListener('keydown', handleEscape)
    }
  }, [open, onClose])

  const toggle = (code: string) => {
    console.log('[MultiSelect] toggle 被调用', { code, currentSelected: selected })
    if (selected.includes(code)) {
      const newSelected = selected.filter((c) => c !== code)
      console.log('[MultiSelect] 取消选择，新值:', newSelected)
      onChange(newSelected)
    } else {
      const newSelected = [...selected, code]
      console.log('[MultiSelect] 添加选择，新值:', newSelected)
      onChange(newSelected)
    }
  }

  const selectedNames = options
    .filter((o) => selected.includes(o.code))
    .map((o) => o.name)

  return (
    <div className="relative" ref={wrapperRef}>
      <button
        ref={buttonRef}
        type="button"
        onClick={() => { const next = !open; setOpen(next); if (!next) onClose?.() }}
        className="flex h-10 w-full items-center justify-between rounded-full border border-white/20 bg-white/10 px-4 py-2 text-sm shadow-[inset_0_1px_0_rgba(255,255,255,.25)] transition-all duration-200 hover:bg-white/15 hover:shadow-md focus:outline-none focus:ring-2 focus:ring-cyan-400/40 focus:ring-offset-0"
      >
        <span className="truncate text-sm">
          {selectedNames.length > 0 ? selectedNames.join('，') : (placeholder || '请选择')}
        </span>
        <span className={`ml-2 text-xs text-muted-foreground transition-transform duration-200 ${open ? 'rotate-180' : ''}`}>▼</span>
      </button>
      {open && mounted && createPortal(
        <div
          ref={dropdownRef}
          className="dropdown-panel p-2"
          style={{
            top: `${dropdownPosition.top}px`,
            left: `${dropdownPosition.left}px`,
            width: `${dropdownPosition.width}px`,
          }}
        >
          <div className="flex flex-col gap-2">
            {options.map((opt) => {
              const checked = selected.includes(opt.code)
              return (
                <div
                  key={opt.id}
                  className={`group inline-flex items-center justify-between gap-3 rounded-full px-3 py-2 cursor-pointer transition-all border ${checked ? 'border-teal-300/60 bg-gradient-to-r from-teal-500/12 to-cyan-500/12 text-teal-900 dark:text-teal-200 shadow' : 'border-white/20 bg-white/8 text-foreground hover:bg-white/12'}`}
                  onClick={(e) => {
                    console.log('[MultiSelect] div 被点击', {
                      optionCode: opt.code,
                      optionName: opt.name,
                      currentChecked: checked
                    })
                    toggle(opt.code)
                  }}
                >
                  <span className="flex items-center gap-3">
                    <span className={`inline-flex h-4 w-4 items-center justify-center rounded-md border border-white/30 bg-white/10 shadow-inner transition-all ${checked ? 'bg-teal-400/60 border-teal-300/80' : ''}`}></span>
                    <span className="text-sm truncate">{opt.name}</span>
                  </span>
                </div>
              )
            })}
          </div>
        </div>,
        document.body
      )}
    </div>
  )
}
