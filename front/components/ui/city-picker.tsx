'use client'

import { useEffect, useMemo, useState } from 'react'
import { Input } from '@/components/ui/input'

export interface CityPickerOption {
  id?: number | string
  name: string
  code: string
}

/** 默认只展示热门城市 + 已选城市 + 搜索过的城市，避免一次铺开几百个城市 */
export const HOT_CITY_NAMES = [
  '北京', '上海', '广州', '深圳', '杭州', '成都', '南京', '武汉',
  '西安', '苏州', '重庆', '天津', '长沙', '郑州', '青岛', '合肥',
]

const RECENT_CITY_STORAGE_KEY = 'offerpilot.recentCities.v1'
const MAX_RECENT_CITIES = 10

function readRecentCities(): string[] {
  if (typeof window === 'undefined') {
    return []
  }
  try {
    const raw = window.localStorage.getItem(RECENT_CITY_STORAGE_KEY)
    if (!raw) {
      return []
    }
    const parsed = JSON.parse(raw)
    if (!Array.isArray(parsed)) {
      return []
    }
    return parsed.filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
  } catch {
    return []
  }
}

function writeRecentCities(names: string[]): void {
  if (typeof window === 'undefined') {
    return
  }
  try {
    window.localStorage.setItem(RECENT_CITY_STORAGE_KEY, JSON.stringify(names))
  } catch {
    // localStorage 不可用时忽略，不影响本次会话内的城市选择
  }
}

export function CityPicker({
  options,
  isActive,
  onToggle,
  searchPlaceholder = '搜索城市，例如：北京 / 杭州',
  hint = '可多选：每个城市各跑一轮关键词；选「不限 / 全国」= 只跑一轮',
}: {
  options: CityPickerOption[]
  isActive: (option: CityPickerOption) => boolean
  onToggle: (option: CityPickerOption) => void
  searchPlaceholder?: string
  hint?: string
}) {
  const [query, setQuery] = useState('')
  const [recentCities, setRecentCities] = useState<string[]>([])

  useEffect(() => {
    setRecentCities(readRecentCities())
  }, [])

  const visibleOptions = useMemo(() => {
    const keyword = query.trim().toLowerCase()
    if (keyword) {
      const matched = options.filter(
        (option) =>
          option.name.toLowerCase().includes(keyword) ||
          option.code.toLowerCase().includes(keyword)
      )
      const matchedSet = new Set(matched)
      // 已选城市始终保留在结果里，避免搜索时看不到当前选择
      return options.filter((option) => matchedSet.has(option) || isActive(option))
    }
    const names = new Set<string>(HOT_CITY_NAMES)
    names.add('不限')
    names.add('全国')
    recentCities.forEach((name) => names.add(name))
    options.forEach((option) => {
      if (isActive(option)) {
        names.add(option.name)
      }
    })
    return options.filter((option) => names.has(option.name))
  }, [options, query, recentCities, isActive])

  const handleToggle = (option: CityPickerOption) => {
    if (query.trim()) {
      const next = [option.name, ...recentCities.filter((name) => name !== option.name)]
        .slice(0, MAX_RECENT_CITIES)
      setRecentCities(next)
      writeRecentCities(next)
    }
    onToggle(option)
  }

  return (
    <div className="space-y-2">
      <Input
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        placeholder={searchPlaceholder}
      />
      <div className="flex flex-wrap gap-2 max-h-56 overflow-auto rounded-lg border border-input p-3">
        {visibleOptions.length === 0 ? (
          <span className="text-xs text-muted-foreground">未找到匹配城市，请检查输入的关键词</span>
        ) : (
          visibleOptions.map((city) => {
            const active = isActive(city)
            return (
              <button
                key={city.id ?? city.code}
                type="button"
                onClick={() => handleToggle(city)}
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
          })
        )}
      </div>
      <p className="text-xs text-muted-foreground">
        默认只显示热门城市和搜索过的城市，输入关键词可查找全部城市。{hint}
      </p>
    </div>
  )
}
