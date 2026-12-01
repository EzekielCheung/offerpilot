'use client'

import { useCallback, useEffect, useState } from 'react'
import { BiBuilding, BiBriefcase, BiUserCircle, BiPlus, BiTrash, BiRefresh } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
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
  /** 平台标识，与后端 BlacklistService 的常量一致 */
  platform: 'liepin' | 'zhilian'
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
  const [loading, setLoading] = useState(true)
  const [adding, setAdding] = useState(false)
  const [type, setType] = useState('company')
  const [keyword, setKeyword] = useState('')
  const [error, setError] = useState<string | null>(null)

  const fetchList = useCallback(async () => {
    try {
      setLoading(true)
      const res = await fetch(`${API_BASE}/api/blacklist/${platform}`)
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (data.success && Array.isArray(data.data)) {
        setItems(data.data)
        setError(null)
      }
    } catch (e) {
      console.error('获取黑名单失败:', e)
      setError('黑名单加载失败，请检查后端服务')
    } finally {
      setLoading(false)
    }
  }, [platform])

  useEffect(() => {
    fetchList()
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
        await fetchList()
      } else {
        // 已存在也走这里：提示比静默失败友好
        setError(data.message || '添加失败')
        setTimeout(() => setError(null), 3000)
      }
    } catch (e) {
      console.error('添加黑名单失败:', e)
      setError('添加失败，请重试')
      setTimeout(() => setError(null), 3000)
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
      }
    } catch (e) {
      console.error('删除黑名单失败:', e)
    }
  }

  /**
   * 自动拉黑是任务结束后异步写库的，页面不会自动刷新。
   * 给一个手动刷新按钮，用户跑完任务回到页面能立刻看到新增的公司。
   */
  const handleRefresh = async () => {
    await fetchList()
  }

  return (
    <Card className="animate-in fade-in slide-in-from-bottom-7 duration-700">
      <CardHeader className="flex flex-row items-start justify-between gap-4">
        <div className="space-y-1.5">
          <CardTitle className="flex items-center gap-2">
            <BiBuilding className="text-teal-600 dark:text-teal-400" />
            {title} ({items.length} 条)
          </CardTitle>
          <CardDescription>
            公司名或岗位名包含任一关键词就跳过投递；任务结束后也会自动把明确拒绝的公司加进来
          </CardDescription>
        </div>
        <Button
          variant="outline"
          size="sm"
          onClick={handleRefresh}
          disabled={loading}
          className="shrink-0 rounded-md"
        >
          <BiRefresh className="mr-1" />
          {loading ? '加载中' : '刷新'}
        </Button>
      </CardHeader>

      <CardContent className="space-y-6">
        {/* 添加：类型 + 关键词 */}
        <div className="flex flex-col sm:flex-row gap-2">
          <select
            value={type}
            onChange={(e) => setType(e.target.value)}
            className="h-10 rounded-md border border-slate-200 dark:border-neutral-700 bg-white dark:bg-neutral-900 px-3 text-sm sm:w-32"
          >
            <option value="company">公司</option>
            <option value="job">岗位</option>
            <option value="recruiter">HR</option>
          </select>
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

        {error && (
          <p className="text-xs text-rose-600 dark:text-rose-400">{error}</p>
        )}

        {/* 三个分组 */}
        <div className="space-y-6">
          {GROUPS.map((group) => {
            const Icon = group.icon
            const list = items.filter((it) => it.type === group.type)
            return (
              <div key={group.type}>
                <h3 className="text-sm font-semibold mb-3 flex items-center gap-2">
                  <Icon className={group.textClass} />
                  <span>
                    {group.label} ({list.length})
                  </span>
                </h3>
                <div className="space-y-2">
                  {list.length === 0 ? (
                    <div className="text-center py-4 text-muted-foreground bg-slate-50 dark:bg-white/[0.02] rounded-lg border border-dashed border-slate-200 dark:border-neutral-800">
                      <p className="text-xs">{group.empty}</p>
                    </div>
                  ) : (
                    list.map((item) => (
                      <div
                        key={item.id}
                        className={`flex items-center justify-between p-3 rounded-lg border ${group.boxClass}`}
                      >
                        <span className="text-sm break-all pr-2">{item.value}</span>
                        <Button
                          variant="ghost"
                          size="sm"
                          onClick={() => handleDelete(item.id)}
                          className="shrink-0 text-rose-500 hover:text-rose-700 hover:bg-rose-50 dark:hover:bg-rose-950/30"
                          aria-label={`删除 ${item.value}`}
                        >
                          <BiTrash />
                        </Button>
                      </div>
                    ))
                  )}
                </div>
              </div>
            )
          })}
        </div>
      </CardContent>
    </Card>
  )
}
