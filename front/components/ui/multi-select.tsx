'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { cn } from '@/lib/utils'
import { computeDropdownPosition, type DropdownPosition } from '@/lib/dropdown-position'

export interface MultiSelectOption {
  id?: number | string
  name: string
  code: string
}

/**
 * 多选下拉：按代码选择，按钮上展示名称。
 * 三个平台统一使用这一套交互（Boss / 猎聘 / 智联），避免各写一份样式和逻辑。
 */
export function MultiSelect({
  options,
  selected,
  onChange,
  placeholder,
  className,
}: {
  options: MultiSelectOption[]
  selected: string[]
  onChange: (v: string[]) => void
  placeholder?: string
  className?: string
}) {
  const [open, setOpen] = useState(false)
  const [mounted, setMounted] = useState(false)
  const wrapperRef = useRef<HTMLDivElement>(null)
  const buttonRef = useRef<HTMLButtonElement>(null)
  const dropdownRef = useRef<HTMLDivElement>(null)
  const [dropdownPosition, setDropdownPosition] = useState<DropdownPosition>({
    placement: 'down', top: 0, left: 0, width: 0, maxHeight: 320,
  })

  useEffect(() => {
    setMounted(true)
  }, [])

  const updatePosition = useCallback(() => {
    if (buttonRef.current) {
      setDropdownPosition(computeDropdownPosition(buttonRef.current))
    }
  }, [])

  useEffect(() => {
    if (!open) {
      return
    }
    updatePosition()
    const handleUpdate = () => updatePosition()
    window.addEventListener('scroll', handleUpdate, true)
    window.addEventListener('resize', handleUpdate)
    return () => {
      window.removeEventListener('scroll', handleUpdate, true)
      window.removeEventListener('resize', handleUpdate)
    }
  }, [open, updatePosition])

  useEffect(() => {
    if (!open) {
      return
    }
    const handleOutsideClick = (e: MouseEvent) => {
      const target = e.target as Node
      const clickedButton = wrapperRef.current?.contains(target)
      const clickedDropdown = dropdownRef.current?.contains(target)
      if (!clickedButton && !clickedDropdown) {
        setOpen(false)
      }
    }
    const handleEscape = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpen(false)
      }
    }
    // setTimeout 确保下拉框 DOM 已挂载，避免打开瞬间被判定为外部点击
    const timer = window.setTimeout(() => {
      document.addEventListener('mousedown', handleOutsideClick)
      document.addEventListener('keydown', handleEscape)
    }, 0)
    return () => {
      window.clearTimeout(timer)
      document.removeEventListener('mousedown', handleOutsideClick)
      document.removeEventListener('keydown', handleEscape)
    }
  }, [open])

  const toggle = (code: string) => {
    if (selected.includes(code)) {
      onChange(selected.filter((c) => c !== code))
    } else {
      onChange([...selected, code])
    }
  }

  const selectedNames = options.filter((o) => selected.includes(o.code)).map((o) => o.name)

  return (
    <div className={cn('relative', className)} ref={wrapperRef}>
      <button
        ref={buttonRef}
        type="button"
        onClick={() => setOpen((v) => !v)}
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
          style={
            dropdownPosition.placement === 'up'
              ? {
                  bottom: `${dropdownPosition.bottom}px`,
                  left: `${dropdownPosition.left}px`,
                  width: `${dropdownPosition.width}px`,
                  maxHeight: `${dropdownPosition.maxHeight}px`,
                }
              : {
                  top: `${dropdownPosition.top}px`,
                  left: `${dropdownPosition.left}px`,
                  width: `${dropdownPosition.width}px`,
                  maxHeight: `${dropdownPosition.maxHeight}px`,
                }
          }
        >
          <div className="flex flex-col gap-2">
            {options.map((opt) => {
              const checked = selected.includes(opt.code)
              return (
                <div
                  key={opt.id ?? opt.code}
                  className={`group inline-flex cursor-pointer items-center justify-between gap-3 rounded-full border px-3 py-2 transition-all ${
                    checked
                      ? 'border-teal-300/60 bg-gradient-to-r from-teal-500/12 to-cyan-500/12 text-teal-900 shadow dark:text-teal-200'
                      : 'border-white/20 bg-white/8 text-foreground hover:bg-white/12'
                  }`}
                  onClick={() => toggle(opt.code)}
                >
                  <span className="flex items-center gap-3">
                    <span className={`inline-flex h-4 w-4 items-center justify-center rounded-md border border-white/30 bg-white/10 shadow-inner transition-all ${checked ? 'border-teal-300/80 bg-teal-400/60' : ''}`}></span>
                    <span className="truncate text-sm">{opt.name}</span>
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
