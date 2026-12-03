'use client'

import { useCallback, useEffect, useState } from 'react'
import { BiPlus, BiRefresh, BiTrash, BiLogIn, BiLogOut, BiSave, BiCheckCircle, BiGroup, BiErrorCircle } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Tabs, TabsList, TabsTrigger, TabsContent } from '@/components/ui/tabs'
import PageHeader from '@/app/components/PageHeader'
import { API_BASE } from '@/lib/api'

interface Account {
  id: number
  platform: string
  name: string
  remark: string
  active: boolean
  status: string
  hasCookie: boolean
  banRemainingMs: number
  banReason: string
  lastUsedAt: number
  updatedAt: string
}

interface Result {
  success: boolean
  message: string
}

const PLATFORMS = [
  { id: 'boss', label: 'Boss直聘' },
  { id: 'liepin', label: '猎聘' },
  { id: 'zhilian', label: '智联招聘' },
]

function formatTime(ms: number) {
  if (!ms) return '—'
  const min = Math.ceil(ms / 60000)
  if (min < 60) return `${min} 分钟`
  const h = Math.floor(min / 60)
  return `${h} 小时 ${min % 60} 分`
}

/** 每个平台一份独立表单，避免三个平台的输入框共用一个 state */
function AddAccountForm({ platform, label, busy, onAdd }: {
  platform: string
  label: string
  busy: boolean
  onAdd: (name: string, remark: string, cookieValue: string) => void
}) {
  const [name, setName] = useState('')
  const [remark, setRemark] = useState('')
  const [cookie, setCookie] = useState('')

  return (
    <div className="grid gap-3 rounded-lg border border-dashed border-slate-300 dark:border-white/15 p-3 md:grid-cols-2">
      <div>
        <Label>账号名称</Label>
        <Input value={name} onChange={(e) => setName(e.target.value)} placeholder="如：主号 / 副号" className="mt-1" />
      </div>
      <div>
        <Label>备注</Label>
        <Input value={remark} onChange={(e) => setRemark(e.target.value)} placeholder="可选" className="mt-1" />
      </div>
      <div className="md:col-span-2">
        <Label>已有 Cookie JSON（可选，留空则新建后扫码登录）</Label>
        <Input value={cookie} onChange={(e) => setCookie(e.target.value)}
          placeholder='[{"name":"...","value":"...","domain":"..."}]' className="mt-1" />
      </div>
      <div className="md:col-span-2">
        <Button size="sm" disabled={busy || !name.trim()} onClick={() => {
          onAdd(name, remark, cookie)
          setName('')
          setRemark('')
          setCookie('')
        }}>
          <BiPlus className="mr-1" /> 添加到{label}
        </Button>
      </div>
    </div>
  )
}

export default function AccountsPage() {
  const [accounts, setAccounts] = useState<Account[]>([])
  const [result, setResult] = useState<Result | null>(null)
  const [busy, setBusy] = useState(false)

  const load = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/accounts`)
      const data = await res.json()
      if (data.success) setAccounts(data.data || [])
    } catch {
      // 轮询失败保留上一次数据，避免页面闪空白
    }
  }, [])

  useEffect(() => {
    load()
    const timer = setInterval(load, 10000)
    return () => clearInterval(timer)
  }, [load])

  const call = async (path: string, options?: RequestInit) => {
    setBusy(true)
    setResult(null)
    try {
      const res = await fetch(`${API_BASE}${path}`, options)
      const data = await res.json()
      setResult({ success: !!data.success, message: data.message || (data.success ? '操作成功' : '操作失败') })
      await load()
    } catch (e) {
      setResult({ success: false, message: String(e) })
    } finally {
      setBusy(false)
    }
  }

  const create = async (platform: string, name: string, remark: string, cookieValue: string) => {
    await call('/api/accounts', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ platform, name, remark, cookieValue: cookieValue || undefined }),
    })
  }

  return (
    <div className="space-y-8">
      <PageHeader
        icon={<BiGroup className="text-2xl" />}
        title="账号管理"
        subtitle="同平台可保存多个账号，切换后从该账号的断点继续投递"
        iconClass="text-teal-600 dark:text-teal-300"
        accentBgClass="bg-teal-500/10 ring-1 ring-teal-500/20"
        actions={
          <Button size="sm" variant="outline" onClick={load} className="rounded-full px-4">
            <BiRefresh className="mr-1" /> 刷新
          </Button>
        }
      />

      <div className="rounded-lg border border-amber-300 bg-amber-50 px-4 py-3 text-xs text-amber-900 leading-relaxed dark:border-amber-500/30 dark:bg-amber-500/10 dark:text-amber-200">
        多账号在同一 IP 下切换属于高风险操作：平台可能按 IP 与行为关联账号。请错开时段、降低频率，
        被封的账号等冷却结束再用；系统不会在被封后自动切到下一个账号。
      </div>

      {result && (
        <div className={`flex items-center gap-2 rounded-lg border px-4 py-3 text-sm ${
          result.success
            ? 'border-teal-300 bg-teal-50 text-teal-900 dark:border-teal-500/30 dark:bg-teal-500/10 dark:text-teal-200'
            : 'border-rose-300 bg-rose-50 text-rose-900 dark:border-rose-500/30 dark:bg-rose-500/10 dark:text-rose-200'
        }`}>
          {result.success ? <BiCheckCircle /> : <BiErrorCircle />}
          <span>{result.message}</span>
        </div>
      )}

      <Tabs defaultValue="boss" className="w-full">
        <TabsList className="w-full justify-start rounded-xl border-slate-200 bg-white/60 p-1.5 dark:border-white/10 dark:bg-white/5">
          {PLATFORMS.map((p) => (
            <TabsTrigger key={p.id} value={p.id} className="flex-1 text-xs sm:text-sm">
              {p.label}
            </TabsTrigger>
          ))}
        </TabsList>

        {PLATFORMS.map((platform) => {
        const list = accounts.filter((a) => a.platform === platform.id)
        return (
          <TabsContent key={platform.id} value={platform.id} className="mt-4">
          <Card className="bg-white/60 dark:bg-[#121A1D]/80">
            <CardHeader className="pb-3">
              <CardTitle className="flex items-center justify-between text-base">
                <span>{platform.label}</span>
                <span className="text-xs font-normal text-slate-400">{list.length} 个账号</span>
              </CardTitle>
            </CardHeader>
            <CardContent className="space-y-3">
              {list.length === 0 && (
                <p className="text-xs text-slate-400">暂无账号，请在下方添加。</p>
              )}
              {list.map((account) => (
                <div
                  key={account.id}
                  className={`rounded-lg border px-4 py-3 ${
                    account.active
                      ? 'border-teal-500/40 bg-teal-500/5'
                      : 'border-slate-200 dark:border-white/10 bg-white/40 dark:bg-white/[0.02]'
                  }`}
                >
                  <div className="flex flex-wrap items-center gap-x-3 gap-y-2">
                    <span className="font-semibold text-base text-slate-900 dark:text-white">{account.name}</span>
                    {account.active && (
                      <span className="rounded-full bg-teal-600 px-2.5 py-1 text-xs font-semibold text-white dark:bg-teal-500">当前账号</span>
                    )}
                    <span className="text-xs font-medium text-slate-700 dark:text-slate-200">
                      {account.status === 'logged_in' ? '已登录' : account.status === 'logged_out' ? '未登录' : '状态未知'}
                    </span>
                    <span className="text-xs font-medium text-slate-700 dark:text-slate-200">
                      {account.hasCookie ? '登录态已保存' : '无登录态'}
                    </span>
                    {account.banRemainingMs > 0 && (
                      <span className="rounded-full bg-rose-600 px-2.5 py-1 text-xs font-semibold text-white">
                        封禁剩余 {formatTime(account.banRemainingMs)}
                      </span>
                    )}
                  </div>
                  {account.remark && <p className="mt-1.5 text-xs text-slate-600 dark:text-slate-300">{account.remark}</p>}
                  <div className="mt-3 flex flex-wrap gap-2">
                    {!account.active && (
                      <Button size="sm" disabled={busy} onClick={() => call(`/api/accounts/${account.id}/activate`, { method: 'POST' })}>
                        切换为当前
                      </Button>
                    )}
                    <Button size="sm" variant="outline" disabled={busy} onClick={() => call(`/api/accounts/${account.id}/login`, { method: 'POST' })}>
                      <BiLogIn className="mr-1" /> 扫码登录
                    </Button>
                    {account.active && (
                      <>
                        <Button size="sm" variant="outline" disabled={busy} onClick={() => call(`/api/accounts/${account.id}/save-cookie`, { method: 'POST' })}>
                          <BiSave className="mr-1" /> 保存登录态
                        </Button>
                        <Button size="sm" variant="outline" disabled={busy} onClick={() => call(`/api/accounts/${account.id}/logout`, { method: 'POST' })}>
                          <BiLogOut className="mr-1" /> 退出登录
                        </Button>
                      </>
                    )}
                    <Button size="sm" variant="destructive" disabled={busy} onClick={() => call(`/api/accounts/${account.id}`, { method: 'DELETE' })}>
                      <BiTrash className="mr-1" /> 删除
                    </Button>
                  </div>
                </div>
              ))}

              <AddAccountForm
                platform={platform.id}
                label={platform.label}
                busy={busy}
                onAdd={(name, remark, cookieValue) => create(platform.id, name, remark, cookieValue)}
              />
            </CardContent>
          </Card>
          </TabsContent>
        )
        })}
      </Tabs>
    </div>
  )
}
