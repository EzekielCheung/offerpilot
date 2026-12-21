'use client'

import { useCallback, useEffect, useState } from 'react'
import { BiBuilding, BiBriefcase, BiUserCircle, BiPlus, BiTrash, BiRefresh, BiErrorCircle } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import MessageModal, { MessageModalState } from '@/app/components/MessageModal'
import { API_BASE } from '@/lib/api'

/**
 * 结构化黑名单面板，猎聘与智联共用。
 *
 * <p>为什么不直接把 Boss 那一段复制过来：Boss 页里三个分组一共写了将近 150 行
 * 几乎相同的 JSX，复制到另外两个页面就是三份要同步维护的重复代码。
 * 这里抽成组件，两个平台只传一个 platform 标识。
 *
 * <p>与 Boss 保持同一套数据模型：type 取 company / job / recruiter，
 * 后端统一存在一张表里靠 platform 列区分。
 */

export type BlacklistItem = {
  id: number
  platform?: string
  type: string
  value: string
}

type Props = {
  /**
   * 平台标识，与后端 BlacklistService 的常量一致。
   * <p>{@code 'all'} 表示全局黑名单：一条记录对三个平台同时生效，
   * 在「本地判定」页面维护。</p>
   */
  platform: 'liepin' | 'zhilian' | 'boss' | 'all'
  /** 卡片标题 */
  title?: string
}

/** 三个分组的展示配置：文案、图标、配色一次定义，避免三处各写一遍 */
const GROUPS = [
  {
    type: 'company',
    label: '公司黑名单',
    icon: BiBuilding,
    // 公司与岗位用青绿系（与整体品牌一致），HR 用青色做区分
    textClass: 'text-teal-600 dark:text-teal-400',
    boxClass: 'bg-teal-50 dark:bg-teal-950/20 border-teal-200 dark:border-teal-800',
    empty: '暂无公司黑名单',
  },
  {
    type: 'job',
    label: '岗位黑名单',
    icon: BiBriefcase,
    textClass: 'text-cyan-600 dark:text-cyan-400',
    boxClass: 'bg-cyan-50 dark:bg-cyan-950/20 border-cyan-200 dark:border-cyan-800',
    empty: '暂无岗位黑名单',
  },
  {
    type: 'recruiter',
    label: 'HR 黑名单',
    icon: BiUserCircle,
    textClass: 'text-emerald-600 dark:text-emerald-400',
    boxClass: 'bg-emerald-50 dark:bg-emerald-950/20 border-emerald-200 dark:border-emerald-800',
    empty: '暂无 HR 黑名单',
  },
] as const

export default function BlacklistPanel({ platform, title = '黑名单管理' }: Props) {
  const [items, setItems] = useState<BlacklistItem[]>([])
  /**
   * 列表拉取状态。
   *
   * <p>以前只有一个 loading 布尔，请求失败时既不报错也不保留旧数据，
   * 面板就渲染成「黑名单管理 (0 条)」——和"这个平台确实没有黑名单"长得一模一样。
   * 后端没启动时打开页面，用户会以为同步没生效。所以必须把三态分开。
   */
  const [loadState, setLoadState] = useState<'loading' | 'ready' | 'error'>('loading')
  const [loadError, setLoadError] = useState<string | null>(null)
  const [adding, setAdding] = useState(false)
  const [type, setType] = useState('company')
  const [keyword, setKeyword] = useState('')
  const [modal, setModal] = useState<MessageModalState>(null)

  const fetchList = useCallback(async (silent = false) => {
    if (!silent) setLoadState('loading')
    try {
      // no-store：后端刚启动/刚同步完时，不能拿浏览器缓存里的空列表
      const res = await fetch(`${API_BASE}/api/blacklist/${platform}`, { cache: 'no-store' })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (!data?.success || !Array.isArray(data.data)) {
        throw new Error(data?.message || '接口返回格式异常')
      }
      setItems(data.data)
      setLoadError(null)
      setLoadState('ready')
    } catch (e) {
      console.error('获取黑名单失败:', e)
      setLoadError(e instanceof Error ? e.message : String(e))
      setLoadState('error')
    }
  }, [platform])

  useEffect(() => {
    fetchList()
  }, [fetchList])

  /**
   * 切回标签页/窗口重新获得焦点时静默刷新。
   *
   * <p>黑名单会在任务结束后由后端异步写入，也可能像这次一样在库里直接同步；
   * 页面一直挂着不会自己更新，用户回来看到的还是旧列表。
   */
  useEffect(() => {
    const refreshIfVisible = () => {
      if (document.visibilityState === 'visible') fetchList(true)
    }
    document.addEventListener('visibilitychange', refreshIfVisible)
    window.addEventListener('focus', refreshIfVisible)
    return () => {
      document.removeEventListener('visibilitychange', refreshIfVisible)
      window.removeEventListener('focus', refreshIfVisible)
    }
  }, [fetchList])

  const handleAdd = async () => {
    const value = keyword.trim()
    if (!value || adding) return
    try {
      setAdding(true)
      const res = await fetch(`${API_BASE}/api/blacklist/${platform}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ type, value }),
      })
      const data = await res.json()
      if (data.success) {
        setKeyword('')
        // 静默刷新：刚插进去的那条立刻出现，但不闪骨架屏
        await fetchList(true)
        setModal({ type: 'success', message: '已加入黑名单' })
      } else {
        // 已存在也走这里：提示比静默失败友好
        setModal({ type: 'error', message: data.message || '添加失败' })
      }
    } catch (e) {
      console.error('添加黑名单失败:', e)
      setModal({ type: 'error', message: '添加失败，请重试' })
    } finally {
      setAdding(false)
    }
  }

  const handleDelete = async (id: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/blacklist/${platform}/${id}`, {
        method: 'DELETE',
      })
      const data = await res.json()
      if (data.success) {
        setItems((prev) => prev.filter((it) => it.id !== id))
        setModal({ type: 'success', message: data.message || '已移出黑名单' })
      } else {
        setModal({ type: 'error', message: data.message || '删除失败' })
      }
    } catch (e) {
      console.error('删除黑名单失败:', e)
      setModal({ type: 'error', message: '删除失败，请重试' })
    }
  }

  /**
   * 自动拉黑是任务结束后异步写库的，页面不会自动刷新。
   * 给一个手动刷新按钮，用户跑完任务回到页面能立刻看到新增的公司。
   */
  const handleRefresh = async () => {
    await fetchList()
  }

  // 当前选中的分组与列表：一次只渲染一类，避免三组长列表把页面拉得很长
  const activeGroup = GROUPS.find((g) => g.type === type) ?? GROUPS[0]
  const activeList = items.filter((it) => it.type === type)
  const ActiveIcon = activeGroup.icon

  return (
    <Card className="animate-in fade-in slide-in-from-bottom-7 duration-700">
      <CardHeader className="flex flex-row items-start justify-between gap-4">
        <div className="space-y-1.5">
          <CardTitle className="flex items-center gap-2">
            <BiBuilding className="text-teal-600 dark:text-teal-400" />
            {title}{' '}
            {loadState === 'loading' && items.length === 0
              ? '(加载中…)'
              : loadState === 'error' && items.length === 0
                ? '(加载失败)'
                : `(${items.length} 条)`}
          </CardTitle>
          <CardDescription>
            公司名或岗位名包含任一关键词就跳过投递；任务结束后也会自动把明确拒绝的公司加进来
          </CardDescription>
        </div>
        <Button
          variant="outline"
          size="sm"
          onClick={handleRefresh}
          disabled={loadState === 'loading'}
          className="shrink-0 rounded-md"
        >
          <BiRefresh className="mr-1" />
          {loadState === 'loading' ? '加载中' : '刷新'}
        </Button>
      </CardHeader>

      <CardContent className="space-y-5">
        {/* 类型切换：点哪类就只看哪类，添加也归到当前这一类 */}
        <div className="flex gap-1 rounded-lg bg-slate-100 p-1 dark:bg-white/[0.04]">
          {GROUPS.map((g) => {
            const Icon = g.icon
            const count = items.filter((it) => it.type === g.type).length
            const active = type === g.type
            return (
              <button
                key={g.type}
                type="button"
                onClick={() => setType(g.type)}
                className={`flex flex-1 items-center justify-center gap-1.5 rounded-md px-2 py-2 text-sm transition-colors ${
                  active
                    ? 'bg-white font-medium shadow-sm dark:bg-neutral-800'
                    : 'text-muted-foreground hover:text-foreground'
                }`}
              >
                <Icon className={active ? g.textClass : ''} />
                <span>{g.label.replace('黑名单', '')}</span>
                <span className="rounded-full bg-slate-200 px-1.5 text-xs text-slate-600 dark:bg-neutral-700 dark:text-neutral-300">
                  {count}
                </span>
              </button>
            )
          })}
        </div>

        {/* 添加：类型跟随上面的切换，不再额外放一个下拉 */}
        <div className="flex flex-col sm:flex-row gap-2">
          <Input
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') handleAdd()
            }}
            placeholder={
              type === 'company'
                ? '输入公司名称关键词，如：外包'
                : type === 'job'
                  ? '输入岗位关键词，如：销售'
                  : '输入 HR 职位关键词，如：猎头'
            }
          />
          <Button onClick={handleAdd} disabled={adding || !keyword.trim()} className="whitespace-nowrap">
            <BiPlus className="mr-1" />
            {adding ? '添加中' : '添加'}
          </Button>
        </div>

        {/* 读取失败：必须说清是"没读到"，不是"没有数据" */}
        {loadState === 'error' && items.length === 0 && (
          <div className="space-y-2 rounded-lg border border-rose-200 dark:border-rose-900/60 bg-rose-50 dark:bg-rose-950/20 p-4">
            <p className="flex items-center gap-2 text-sm font-medium text-rose-700 dark:text-rose-300">
              <BiErrorCircle className="shrink-0" />
              黑名单读取失败，当前显示为空并不代表没有数据
            </p>
            <p className="text-xs leading-relaxed text-rose-600/90 dark:text-rose-400/90">
              请求 <code className="font-mono">/api/blacklist/{platform}</code> 失败（{loadError}）。
              通常是后端服务没有启动或刚刚停止，确认服务在运行后点「重试」即可；
              数据本身存在数据库里，不会因为这次请求失败而丢失。
            </p>
            <Button variant="outline" size="sm" onClick={() => fetchList()} className="rounded-md">
              <BiRefresh className="mr-1" /> 重试
            </Button>
          </div>
        )}

        {/* 刷新失败但手里有上一次的数据：保留列表，只提示可能过期 */}
        {loadState === 'error' && items.length > 0 && (
          <p className="text-xs text-amber-600 dark:text-amber-400">
            刷新失败（{loadError}），下面显示的是上次成功加载的 {items.length} 条
          </p>
        )}

        {/* 首次加载的占位：避免在拿到数据前先闪一个「0 条」 */}
        {loadState === 'loading' && items.length === 0 && (
          <div className="space-y-2">
            {[0, 1, 2].map((i) => (
              <div key={i} className="h-10 animate-pulse rounded-lg bg-slate-100 dark:bg-white/[0.04]" />
            ))}
            <p className="text-xs text-muted-foreground">正在读取黑名单…</p>
          </div>
        )}

        {/* 当前类型的列表：只渲染一类，切换上面那排标签即可看其他类 */}
        {(loadState === 'ready' || items.length > 0) && (
          <div className="space-y-2">
            <h3 className="mb-2 flex items-center gap-2 text-sm font-semibold">
              <ActiveIcon className={activeGroup.textClass} />
              <span>
                {activeGroup.label} ({activeList.length})
              </span>
            </h3>
            {activeList.length === 0 ? (
              <div className="rounded-lg border border-dashed border-slate-200 bg-slate-50 py-8 text-center text-muted-foreground dark:border-neutral-800 dark:bg-white/[0.02]">
                <p className="text-xs">{activeGroup.empty}</p>
              </div>
            ) : (
              activeList.map((item) => (
                <div
                  key={item.id}
                  className={`flex items-center justify-between rounded-lg border p-3 ${activeGroup.boxClass}`}
                >
                  <span className="pr-2 text-sm break-all">{item.value}</span>
                  <Button
                    variant="ghost"
                    size="sm"
                    onClick={() => handleDelete(item.id)}
                    className="shrink-0 text-rose-500 hover:bg-rose-50 hover:text-rose-700 dark:hover:bg-rose-950/30"
                    aria-label={`删除 ${item.value}`}
                  >
                    <BiTrash />
                  </Button>
                </div>
              ))
            )}
          </div>
        )}
      </CardContent>
      <MessageModal modal={modal} onClose={() => setModal(null)} />
    </Card>
  )
}
