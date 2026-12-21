'use client'

import { useEffect } from 'react'
import { BiCheckCircle, BiErrorCircle, BiInfoCircle } from 'react-icons/bi'
import { Button } from '@/components/ui/button'

export type MessageModalState = {
  type: 'success' | 'error' | 'info'
  title?: string
  message: string
} | null

/**
 * 操作结果弹窗：成功 / 失败 / 提示统一以居中弹窗展示，点击「我知道了」或遮罩关闭。
 */
export default function MessageModal({
  modal,
  onClose,
}: {
  modal: MessageModalState
  onClose: () => void
}) {
  useEffect(() => {
    if (!modal) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [modal, onClose])

  if (!modal) return null
  const isError = modal.type === 'error'
  const isSuccess = modal.type === 'success'
  const title = modal.title || (isError ? '操作失败' : isSuccess ? '操作成功' : '提示')
  return (
    <div
      className="fixed inset-0 z-[100] flex items-center justify-center bg-black/40 px-4"
      role="dialog"
      aria-modal="true"
      onClick={onClose}
    >
      <div
        className="w-full max-w-sm rounded-2xl border border-slate-200 bg-white p-5 shadow-2xl dark:border-white/10 dark:bg-[#121A1D]"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start gap-3">
          <span
            className={`mt-0.5 text-2xl ${
              isError ? 'text-rose-500' : isSuccess ? 'text-emerald-500' : 'text-sky-500'
            }`}
          >
            {isError ? <BiErrorCircle /> : isSuccess ? <BiCheckCircle /> : <BiInfoCircle />}
          </span>
          <div className="min-w-0 flex-1">
            <h3 className="text-base font-semibold text-slate-900 dark:text-slate-100">{title}</h3>
            <p className="mt-2 whitespace-pre-wrap break-words text-sm text-slate-600 dark:text-slate-300">
              {modal.message}
            </p>
          </div>
        </div>
        <div className="mt-5 flex justify-end">
          <Button size="sm" onClick={onClose}>我知道了</Button>
        </div>
      </div>
    </div>
  )
}
