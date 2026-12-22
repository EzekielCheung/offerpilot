'use client'

import { useCallback, useEffect, useState } from 'react'
import {
  BiSolidInbox, BiRefresh, BiCheckCircle, BiXCircle, BiErrorCircle, BiLinkExternal, BiRefresh as BiRecalc,
} from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import PageHeader from '@/app/components/PageHeader'
import MessageModal, { MessageModalState } from '@/app/components/MessageModal'
import { API_BASE } from '@/lib/api'

interface PendingItem {
  id: number
  platform: string
  jobKey: string
  jobTitle: string
  companyName: string
  salary: string
  location: string
  experience: string
  degree: string
  jobUrl: string
  jdText: string
  bgeScore: number | null
  llmScore: number | null
  finalScore: number | null
  decision: string
  status: string
  reasons: string[]
  matchedSkills: string[]
  missingSkills: string[]
  matchedChunks: { section?: string; snippet?: string; score?: number }[]
  suggestedGreeting: string
  llmUsed: boolean
  fallbackReason: string
  errorMessage: string
  updatedAt?: string
}

interface Summary {
  pendingTotal: number
  byStatus: Record<string, number>
  byPlatform: Record<string, Record<string, number>>
}

const PLATFORM_LABEL: Record<string, string> = {
  boss: 'Boss直聘',
  liepin: '猎聘',
  zhilian: '智联招聘',
}

const STATUS_LABEL: Record<string, string> = {
  pending: '待确认',
  queued: '排队中',
  delivering: '投递中',
  delivered: '已投递',
  rejected: '已忽略',
  failed: '投递失败',
}

const STATUS_STYLE: Record<string, string> = {
  pending: 'bg-amber-500/10 text-amber-600 dark:text-amber-300',
  queued: 'bg-sky-500/10 text-sky-600 dark:text-sky-300',
  delivering: 'bg-sky-500/10 text-sky-600 dark:text-sky-300',
  delivered: 'bg-emerald-500/10 text-emerald-600 dark:text-emerald-300',
  rejected: 'bg-slate-500/10 text-slate-500 dark:text-slate-400',
  failed: 'bg-rose-500/10 text-rose-600 dark:text-rose-300',
}

const STATUS_OPTIONS = [
  { id: '', label: '进行中' },
  { id: 'pending', label: '待确认' },
  { id: 'queued', label: '排队中' },
  { id: 'delivering', label: '投递中' },
  { id: 'failed', label: '投递失败' },
  { id: 'delivered', label: '已投递' },
  { id: 'rejected', label: '已忽略' },
  { id: 'all', label: '全部' },
]

const PLATFORM_OPTIONS = [
  { id: '', label: '全部平台' },
  { id: 'boss', label: 'Boss直聘' },
  { id: 'liepin', label: '猎聘' },
  { id: 'zhilian', label: '智联招聘' },
]

function formatScore(value: number | null | undefined) {
  if (value === null || value === undefined) return '—'
  return typeof value === 'number' ? value.toFixed(1) : String(value)
}

export default function PendingPage() {
  const [items, setItems] = useState<PendingItem[]>([])
  const [total, setTotal] = useState(0)
  const [summary, setSummary] = useState<Summary | null>(null)
  const [platform, setPlatform] = useState('')
  const [status, setStatus] = useState('')
  const [keyword, setKeyword] = useState('')
  const [page, setPage] = useState(1)
  const [pageSize] = useState(10)
  const [selected, setSelected] = useState<number[]>([])
  const [busy, setBusy] = useState(false)
  const [modal, setModal] = useState<MessageModalState>(null)

  const flash = (msg: string, isError = false) => {
    setModal({ type: isError ? 'error' : 'success', message: msg })
  }

  const load = useCallback(async () => {
    try {
      const qs = new URLSearchParams()
      if (platform) qs.set('platform', platform)
      if (status) qs.set('status', status)
      if (keyword.trim()) qs.set('keyword', keyword.trim())
      qs.set('page', String(page))
      qs.set('pageSize', String(pageSize))
      const res = await fetch(`${API_BASE}/api/pending?${qs.toString()}`)
      if (!res.ok) return
      const data = await res.json()
      setItems(data.items || [])
      setTotal(data.total || 0)
      const sres = await fetch(`${API_BASE}/api/pending/summary`)
      if (sres.ok) setSummary(await sres.json())
    } catch {
      // 轮询失败保留上一次数据
    }
  }, [platform, status, keyword, page, pageSize])

  useEffect(() => {
    load()
  }, [load])

  useEffect(() => {
    const timer = setInterval(load, 5000)
    return () => clearInterval(timer)
  }, [load])

  const act = async (id: number, action: 'approve' | 'reject' | 'retry' | 'recompute') => {
    setBusy(true)
    try {
      const res = await fetch(`${API_BASE}/api/pending/${id}/${action}`, { method: 'POST' })
      const data = await res.json()
      if (!res.ok || data.success === false) throw new Error(data.message || '操作失败')
      // 忽略岗位后静默刷新列表，不再弹出结果提示框；失败时仍用弹窗提示原因
      if (action !== 'reject') {
        flash(data.message || '操作成功')
      }
      await load()
    } catch (e) {
      flash(e instanceof Error ? e.message : '操作失败', true)
    } finally {
      setBusy(false)
    }
  }

  const batch = async (action: 'approve' | 'reject') => {
    if (selected.length === 0) return
    setBusy(true)
    try {
      const res = await fetch(`${API_BASE}/api/pending/batch`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ action, ids: selected }),
      })
      const data = await res.json()
      if (!res.ok) throw new Error(data.message || '批量操作失败')
      // 批量忽略同样静默刷新，不弹结果提示框
      if (action !== 'reject') {
        flash(data.message || '批量操作完成')
      }
      setSelected([])
      await load()
    } catch (e) {
      flash(e instanceof Error ? e.message : '批量操作失败', true)
    } finally {
      setBusy(false)
    }
  }

  const toggleSelect = (id: number) => {
    setSelected((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const totalPages = Math.max(1, Math.ceil(total / pageSize))

  return (
    <div>
      <PageHeader
        icon={<BiSolidInbox />}
        title="待投递区"
        subtitle="AI 匹配分未达到自动投递阈值、但高于跳过阈值的岗位会汇总在这里，由你确认后立即投递"
        actions={
          <Button variant="outline" size="sm" onClick={load}>
            <BiRefresh className="mr-1" /> 刷新
          </Button>
        }
      />

      <MessageModal modal={modal} onClose={() => setModal(null)} />

      <div className="mb-4 grid gap-3 sm:grid-cols-4">
        <Card>
          <CardContent className="pt-4">
            <div className="text-xs text-muted-foreground">待处理总数</div>
            <div className="mt-1 text-2xl font-semibold">{summary?.pendingTotal ?? 0}</div>
          </CardContent>
        </Card>
        <Card>
          <CardContent className="pt-4">
            <div className="text-xs text-muted-foreground">待确认</div>
            <div className="mt-1 text-2xl font-semibold">{summary?.byStatus?.pending ?? 0}</div>
          </CardContent>
        </Card>
        <Card>
          <CardContent className="pt-4">
            <div className="text-xs text-muted-foreground">排队 / 投递中</div>
            <div className="mt-1 text-2xl font-semibold">{(summary?.byStatus?.queued ?? 0) + (summary?.byStatus?.delivering ?? 0)}</div>
          </CardContent>
        </Card>
        <Card>
          <CardContent className="pt-4">
            <div className="text-xs text-muted-foreground">投递失败</div>
            <div className="mt-1 text-2xl font-semibold">{summary?.byStatus?.failed ?? 0}</div>
          </CardContent>
        </Card>
      </div>

      <Card className="mb-4">
        <CardContent className="pt-4">
          <div className="flex flex-wrap items-center gap-2">
            <div className="flex flex-wrap gap-1">
              {PLATFORM_OPTIONS.map((o) => (
                <Button key={o.id} size="sm" variant={platform === o.id ? 'default' : 'outline'}
                  onClick={() => { setPlatform(o.id); setPage(1) }}>
                  {o.label}
                </Button>
              ))}
            </div>
            <span className="mx-1 h-5 w-px bg-slate-200 dark:bg-white/10" />
            <div className="flex flex-wrap gap-1">
              {STATUS_OPTIONS.map((o) => (
                <Button key={o.id} size="sm" variant={status === o.id ? 'default' : 'outline'}
                  onClick={() => { setStatus(o.id); setPage(1) }}>
                  {o.label}
                </Button>
              ))}
            </div>
            <div className="ml-auto flex items-center gap-2">
              <Input value={keyword} onChange={(e) => setKeyword(e.target.value)}
                onKeyDown={(e) => { if (e.key === 'Enter') { setPage(1); load() } }}
                placeholder="搜索岗位 / 公司" className="w-44" />
              <Button size="sm" variant="outline" disabled={busy || selected.length === 0}
                onClick={() => batch('approve')}>
                批量确认（{selected.length}）
              </Button>
              <Button size="sm" variant="outline" disabled={busy || selected.length === 0}
                onClick={() => batch('reject')}>
                批量忽略
              </Button>
            </div>
          </div>
        </CardContent>
      </Card>

      <div className="space-y-3">
        {items.length === 0 && (
          <Card>
            <CardContent className="py-10 text-center text-sm text-muted-foreground">
              当前没有待投递岗位
            </CardContent>
          </Card>
        )}
        {items.map((item) => (
          <Card key={item.id}>
            <CardContent className="pt-4 space-y-3">
              <div className="flex items-start gap-3">
                <input type="checkbox" className="mt-1" checked={selected.includes(item.id)}
                  onChange={() => toggleSelect(item.id)} />
                <div className="min-w-0 flex-1">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-sm font-semibold">{item.jobTitle || '未命名岗位'}</span>
                    <span className="rounded bg-teal-500/10 px-1.5 py-0.5 text-[11px] text-teal-600 dark:text-teal-300">
                      {PLATFORM_LABEL[item.platform] || item.platform}
                    </span>
                    <span className={`rounded px-1.5 py-0.5 text-[11px] ${STATUS_STYLE[item.status] || ''}`}>
                      {STATUS_LABEL[item.status] || item.status}
                    </span>
                    {item.llmUsed ? (
                      <span className="rounded bg-violet-500/10 px-1.5 py-0.5 text-[11px] text-violet-600 dark:text-violet-300">
                        LLM 精排
                      </span>
                    ) : (
                      <span className="rounded bg-slate-500/10 px-1.5 py-0.5 text-[11px] text-slate-500 dark:text-slate-400">
                        仅 BGE
                      </span>
                    )}
                  </div>
                  <div className="mt-1 text-sm text-slate-600 dark:text-slate-300">
                    {item.companyName || '未知公司'}
                    {item.salary ? ` · ${item.salary}` : ''}
                    {item.location ? ` · ${item.location}` : ''}
                    {item.experience ? ` · ${item.experience}` : ''}
                    {item.degree ? ` · ${item.degree}` : ''}
                  </div>
                </div>
                <div className="shrink-0 text-right">
                  <div className="text-2xl font-semibold text-teal-600 dark:text-teal-300">
                    {formatScore(item.finalScore)}
                  </div>
                  <div className="text-[11px] text-muted-foreground">
                    BGE {formatScore(item.bgeScore === null ? null : (item.bgeScore || 0) * 100)} · LLM {formatScore(item.llmScore)}
                  </div>
                </div>
              </div>

              {item.reasons.length > 0 && (
                <ul className="list-disc space-y-0.5 pl-5 text-xs text-slate-600 dark:text-slate-300">
                  {item.reasons.map((r, idx) => <li key={idx}>{r}</li>)}
                </ul>
              )}
              {(item.matchedSkills.length > 0 || item.missingSkills.length > 0) && (
                <div className="flex flex-wrap gap-1.5 text-[11px]">
                  {item.matchedSkills.map((s, idx) => (
                    <span key={`m-${idx}`} className="rounded bg-emerald-500/10 px-1.5 py-0.5 text-emerald-600 dark:text-emerald-300">
                      命中：{s}
                    </span>
                  ))}
                  {item.missingSkills.map((s, idx) => (
                    <span key={`x-${idx}`} className="rounded bg-amber-500/10 px-1.5 py-0.5 text-amber-600 dark:text-amber-300">
                      缺失：{s}
                    </span>
                  ))}
                </div>
              )}
              {item.errorMessage && (
                <div className="rounded bg-rose-500/10 px-2 py-1 text-xs text-rose-600 dark:text-rose-300">
                  {item.errorMessage}
                </div>
              )}
              {item.suggestedGreeting && (
                <div className="rounded bg-slate-500/5 px-2 py-1.5 text-xs">
                  <span className="text-muted-foreground">建议招呼语：</span>{item.suggestedGreeting}
                </div>
              )}
              <details className="rounded border border-slate-200/70 dark:border-white/10 p-2 text-xs">
                <summary className="cursor-pointer text-slate-500 dark:text-slate-400">
                  查看岗位 JD 与匹配片段
                </summary>
                <div className="mt-2 whitespace-pre-wrap max-h-56 overflow-auto text-slate-600 dark:text-slate-300">
                  {item.jdText || '（无 JD 文本）'}
                </div>
                {item.matchedChunks.length > 0 && (
                  <div className="mt-2 space-y-1">
                    <div className="font-medium text-slate-500">最相关的简历片段</div>
                    {item.matchedChunks.map((c, idx) => (
                      <div key={idx} className="rounded bg-slate-500/5 p-1.5">
                        <span className="text-muted-foreground">[{c.section || '简历'}] </span>
                        {c.snippet}
                      </div>
                    ))}
                  </div>
                )}
              </details>

              <div className="flex flex-wrap items-center gap-2">
                {(item.status === 'pending' || item.status === 'failed' || item.status === 'rejected') && (
                  <Button size="sm" disabled={busy} onClick={() => act(item.id, item.status === 'failed' || item.status === 'rejected' ? 'retry' : 'approve')}>
                    <BiCheckCircle className="mr-1" /> {item.status === 'failed' || item.status === 'rejected' ? '重新确认投递' : '确认投递'}
                  </Button>
                )}
                {item.status === 'pending' && (
                  <Button size="sm" variant="outline" disabled={busy} onClick={() => act(item.id, 'reject')}>
                    <BiXCircle className="mr-1" /> 忽略
                  </Button>
                )}
                {(item.status === 'pending' || item.status === 'failed' || item.status === 'rejected') && (
                  <Button size="sm" variant="outline" disabled={busy} onClick={() => act(item.id, 'recompute')}>
                    <BiRecalc className="mr-1" /> 重新计算
                  </Button>
                )}
                {item.jobUrl && (
                  <a href={item.jobUrl} target="_blank" rel="noreferrer"
                    className="ml-auto inline-flex items-center gap-1 text-xs text-teal-600 dark:text-teal-300 hover:underline">
                    <BiLinkExternal /> 打开原岗位
                  </a>
                )}
              </div>
            </CardContent>
          </Card>
        ))}
      </div>

      {totalPages > 1 && (
        <div className="mt-4 flex items-center justify-center gap-2 text-sm">
          <Button size="sm" variant="outline" disabled={page <= 1} onClick={() => setPage(page - 1)}>上一页</Button>
          <span className="text-muted-foreground">第 {page} / {totalPages} 页（共 {total} 条）</span>
          <Button size="sm" variant="outline" disabled={page >= totalPages} onClick={() => setPage(page + 1)}>下一页</Button>
        </div>
      )}
    </div>
  )
}
