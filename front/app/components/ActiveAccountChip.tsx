'use client'

import { useEffect, useState } from 'react'
import Link from 'next/link'
import { BiUserCircle } from 'react-icons/bi'
import { API_BASE } from '@/lib/api'

interface ActiveAccount {
  id: number
  name: string
  platform: string
  status: string
  banRemainingMs: number
}

/**
 * 平台页页头的「当前账号」标记。
 * 多账号后按钮和进度都属于激活账号，不显示出来的话用户很容易以为切号没生效。
 */
export default function ActiveAccountChip({ platform }: { platform: string }) {
  const [account, setAccount] = useState<ActiveAccount | null>(null)

  useEffect(() => {
    let alive = true
    const load = async () => {
      try {
        const res = await fetch(`${API_BASE}/api/accounts/active?platform=${platform}`)
        const data = await res.json()
        if (alive && data.success && data.data?.id) setAccount(data.data)
      } catch {
        // 账号接口不可用时保持静默，不影响平台页其他功能
      }
    }
    load()
    const timer = setInterval(load, 10000)
    return () => {
      alive = false
      clearInterval(timer)
    }
  }, [platform])

  const banned = !!account && account.banRemainingMs > 0

  return (
    <Link
      href="/accounts"
      title="点击前往账号管理"
      className="inline-flex items-center gap-2 rounded-full border border-teal-500/40 bg-teal-500/10 px-3.5 py-1.5 text-sm font-medium text-teal-800 hover:bg-teal-500/20 transition-colors dark:border-teal-400/40 dark:bg-teal-400/10 dark:text-teal-200"
    >
      <BiUserCircle className="text-base" />
      <span>当前账号：{account ? account.name : '加载中…'}</span>
      {banned && <span className="ml-1 rounded bg-rose-500/20 px-1.5 py-0.5 text-xs text-rose-700 dark:text-rose-300">封禁中</span>}
    </Link>
  )
}
