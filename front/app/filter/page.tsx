'use client'

import { useEffect, useState } from 'react'
import { BiFilterAlt, BiSave, BiInfoCircle } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import PageHeader from '@/app/components/PageHeader'
import MessageModal, { MessageModalState } from '@/app/components/MessageModal'
import BlacklistPanel from '@/app/components/BlacklistPanel'
import { API_BASE } from '@/lib/api'

/**
 * 本地判定配置页（三个平台共用一套）。
 *
 * 站点层已经不再下发任何筛选参数，只按"关键词 + 城市"搜索；
 * 投不投、投哪些，全部由这里的条件在本地判定。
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

function ChipGroup({
  label,
  options,
  value,
  onChange,
  hint,
  platforms,
}: {
  label: string
  options: string[]
  value?: string
  onChange: (v: string) => void
  hint?: string
  platforms?: Record<string, string[]>
}) {
  const selected = splitValues(value)
  return (
    <div className="space-y-2">
      <Label>{label}</Label>
      <div className="flex flex-wrap gap-2 pt-1">
        {options.map((o) => {
          const from = platforms?.[o] || []
          return (
            <Button
              key={o}
              type="button"
              size="sm"
              variant={selected.includes(o) ? 'default' : 'outline'}
              onClick={() => onChange(toggleValue(value, o))}
            >
              {from.length ? `${o}(${from.join('/')})` : o}
            </Button>
          )
        })}
      </div>
      {hint ? <p className="text-xs text-muted-foreground">{hint}</p> : null}
    </div>
  )
}

// 三平台筛选字段选项并集（后端 /api/local-filter 也会返回 options / optionPlatforms，优先使用后端结果）
const DEFAULT_OPTIONS = {
  degree: ['不限', '博士', '硕士', '本科', '大专', '中专/中技', '高中', '初中及以下'],
  experience: [
    '不限', '经验不限', '在校生', '应届生', '应届毕业生',
    '1年以内', '1年以下', '1-3年', '3-5年', '5-10年', '10年以上',
  ],
  companySize: [
    '不限', '0-20人', '20人以下', '1-49人', '50-99人', '20-99人',
    '100-299人', '300-499人', '100-499人', '500-999人',
    '1000-2000人', '2000-5000人', '5000-10000人', '5000-9999人',
    '1000-9999人', '10000人以上',
  ],
  activity: [
    '不限', '在线', '今日活跃', '一日内活跃', '三日内活跃',
    '一天以内', '三天以内', '一周以内', '一个月以内',
  ],
}

const ALL_PLATFORMS = ['BOSS', '猎聘', '智联']

const DEFAULT_OPTION_PLATFORMS: Record<string, Record<string, string[]>> = {
  degree: {
    '不限': ALL_PLATFORMS,
    '博士': ['BOSS', '猎聘'],
    '硕士': ALL_PLATFORMS,
    '本科': ALL_PLATFORMS,
    '大专': ALL_PLATFORMS,
    '中专/中技': ALL_PLATFORMS,
    '高中': ALL_PLATFORMS,
    '初中及以下': ALL_PLATFORMS,
  },
  experience: {
    '不限': ALL_PLATFORMS,
    '经验不限': ['BOSS', '智联'],
    '在校生': ['BOSS'],
    '应届生': ['猎聘'],
    '应届毕业生': ['BOSS'],
    '1年以内': ['猎聘'],
    '1年以下': ['BOSS', '智联'],
    '1-3年': ALL_PLATFORMS,
    '3-5年': ALL_PLATFORMS,
    '5-10年': ALL_PLATFORMS,
    '10年以上': ALL_PLATFORMS,
  },
  companySize: {
    '不限': ALL_PLATFORMS,
    '0-20人': ['BOSS'],
    '20人以下': ['智联'],
    '1-49人': ['猎聘'],
    '50-99人': ['猎聘'],
    '20-99人': ['BOSS', '智联'],
    '100-299人': ['智联'],
    '300-499人': ['智联'],
    '100-499人': ['BOSS', '猎聘'],
    '500-999人': ALL_PLATFORMS,
    '1000-2000人': ['猎聘'],
    '2000-5000人': ['猎聘'],
    '5000-10000人': ['猎聘'],
    '5000-9999人': ['猎聘'],
    '1000-9999人': ['BOSS', '智联'],
    '10000人以上': ALL_PLATFORMS,
  },
  activity: {
    '不限': ALL_PLATFORMS,
    '在线': ['智联'],
    '今日活跃': ['BOSS', '智联'],
    '一日内活跃': ['BOSS'],
    '三日内活跃': ['BOSS'],
    '一天以内': ['猎聘'],
    '三天以内': ['猎聘'],
    '一周以内': ['猎聘'],
    '一个月以内': ['猎聘'],
  },
}

interface LocalFilterConfig {
  id?: number
  degree?: string
  experience?: string
  companySize?: string
  salaryMin?: number | null
  salaryMax?: number | null
  activity?: string
  relevance?: number
  /** 投递方向白名单（逗号分隔）：标题命中其一才投 */
  relevanceInclude?: string
  updatedAt?: string
}

export default function FilterPage() {
  const [config, setConfig] = useState<LocalFilterConfig>({
    degree: '',
    experience: '',
    companySize: '',
    salaryMin: null,
    salaryMax: null,
    activity: '',
    relevance: 0,
    relevanceInclude: '',
  })
  const [options, setOptions] = useState(DEFAULT_OPTIONS)
  const [optionPlatforms, setOptionPlatforms] = useState(DEFAULT_OPTION_PLATFORMS)
  const [loading, setLoading] = useState(true)
  const [saving, setSaving] = useState(false)
  const [modal, setModal] = useState<MessageModalState>(null)

  const showModal = (message: string, isError = false) => {
    setModal({ type: isError ? 'error' : 'success', message })
  }

  /** 投递方向：输入框临时值；回车或点「确定」逐个加入，点标签上的 × 移除 */
  const [newDirection, setNewDirection] = useState('')
  const directions = splitValues(config.relevanceInclude)

  const addDirection = () => {
    const v = newDirection.trim()
    if (!v) return
    if (directions.includes(v)) {
      setNewDirection('')
      return
    }
    setConfig((c) => ({ ...c, relevanceInclude: [...directions, v].join(',') }))
    setNewDirection('')
  }

  const removeDirection = (d: string) => {
    setConfig((c) => ({ ...c, relevanceInclude: directions.filter((x) => x !== d).join(',') }))
  }

  useEffect(() => {
    let cancelled = false
    ;(async () => {
      try {
        const res = await fetch(`${API_BASE}/api/local-filter`)
        const data = await res.json()
        if (!cancelled && data?.success && data.data) {
          if (data.options) {
            setOptions({
              degree: data.options.degree?.length ? data.options.degree : DEFAULT_OPTIONS.degree,
              experience: data.options.experience?.length ? data.options.experience : DEFAULT_OPTIONS.experience,
              companySize: data.options.companySize?.length ? data.options.companySize : DEFAULT_OPTIONS.companySize,
              activity: data.options.activity?.length ? data.options.activity : DEFAULT_OPTIONS.activity,
            })
          }
          if (data.optionPlatforms) {
            setOptionPlatforms({
              degree: data.optionPlatforms.degree || DEFAULT_OPTION_PLATFORMS.degree,
              experience: data.optionPlatforms.experience || DEFAULT_OPTION_PLATFORMS.experience,
              companySize: data.optionPlatforms.companySize || DEFAULT_OPTION_PLATFORMS.companySize,
              activity: data.optionPlatforms.activity || DEFAULT_OPTION_PLATFORMS.activity,
            })
          }
          setConfig({
            degree: data.data.degree || '',
            experience: data.data.experience || '',
            companySize: data.data.companySize || '',
            salaryMin: data.data.salaryMin ?? null,
            salaryMax: data.data.salaryMax ?? null,
            activity: data.data.activity || '',
            relevance: data.data.relevance ?? 0,
            relevanceInclude: data.data.relevanceInclude || '',
          })
        }
      } catch (e) {
        if (!cancelled) showModal('读取配置失败：' + String(e), true)
      } finally {
        if (!cancelled) setLoading(false)
      }
    })()
    return () => {
      cancelled = true
    }
  }, [])

  async function handleSave() {
    setSaving(true)
    try {
      const res = await fetch(`${API_BASE}/api/local-filter`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(config),
      })
      const data = await res.json()
      if (data?.success) {
        showModal('已保存，下轮投递生效')
      } else {
        showModal('保存失败：' + (data?.message || '未知错误'), true)
      }
    } catch (e) {
      showModal('保存失败：' + String(e), true)
    } finally {
      setSaving(false)
    }
  }

  return (
    <div className="max-w-4xl mx-auto">
      <PageHeader
        icon={<BiFilterAlt />}
        title="本地判定"
        subtitle="三个平台共用。站点只负责按关键词搜索，本地判定模式下由此页规则决定投不投"
        actions={
          <Button onClick={handleSave} disabled={saving || loading}>
            <BiSave className="mr-2" />
            {saving ? '保存中…' : '保存'}
          </Button>
        }
      />

      <div className="mb-6 flex items-start gap-2 rounded-lg border border-slate-200/70 dark:border-white/[0.06] bg-slate-50 dark:bg-white/[0.03] p-3 text-sm text-slate-600 dark:text-slate-300">
        <BiInfoCircle className="mt-0.5 shrink-0" />
        <div className="space-y-2">
          <p>
            <strong>本页只决定「投不投」，不影响搜索。</strong>平台搜索只按关键词和城市（智联额外带经验、学历），
            其余筛选条件都只在这里判定。筛选选项已合并展示 Boss / 猎聘 / 智联三平台的字段并集，
            每个选项后面括号里标注了提供该档位的平台；不同平台叫法（如 1年以下 / 1年以内、今日活跃 / 一天以内）都可以直接选择。
          </p>
          <p>
            <strong>「不限」岗位与选项</strong>：本地判定选什么就命中什么。岗位标注<strong>「学历不限 / 经验不限」</strong>时，
            只有你在本地判定也勾选了「不限」才会通过；只勾具体学历或具体年限时，写「不限」的岗位不会命中。
            勾选选项里的「不限」= 只投岗位标注不限（或读不到该字段）的岗位；整项<strong>一个都不勾</strong>才是"这一项不筛选"。
          </p>
          <p className="text-xs">
            例：经验只勾「1-3年」→ 只投要求 1-3 年的；勾「1-3年 + 不限」→ 1-3年 和写"经验不限"的都投；
            读不到年限的岗位仍放行。
          </p>
        </div>
      </div>

      <div className="space-y-6">
        <Card>
          <CardHeader>
            <CardTitle>硬性条件</CardTitle>
            <CardDescription>
              不满足任一项的岗位不投递：投递方向未命中直接跳过，其他条件未命中进入待投递区
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-6">
            <ChipGroup
              label="学历"
              options={options.degree}
              platforms={optionPlatforms.degree}
              value={config.degree}
              onChange={(v) => setConfig((c) => ({ ...c, degree: v }))}
              hint="按学历等级匹配；岗位写「学历不限」时只有勾了「不限」才通过，读不到学历时放行；勾「不限」= 只投岗位写不限/读不到的"
            />
            <ChipGroup
              label="工作年限"
              options={options.experience}
              platforms={optionPlatforms.experience}
              value={config.experience}
              onChange={(v) => setConfig((c) => ({ ...c, experience: v }))}
              hint="按区间交集判定，多选取并集；岗位写「经验不限」时只有勾了「不限」才通过，读不到年限时放行；勾「不限」= 只投岗位写不限/读不到的"
            />
            <ChipGroup
              label="企业规模"
              options={options.companySize}
              platforms={optionPlatforms.companySize}
              value={config.companySize}
              onChange={(v) => setConfig((c) => ({ ...c, companySize: v }))}
              hint="多选取并集；勾「不限」= 只投公司规模标注不限的"
            />
            <ChipGroup
              label="招聘者活跃度"
              options={options.activity}
              platforms={optionPlatforms.activity}
              value={config.activity}
              onChange={(v) => setConfig((c) => ({ ...c, activity: v }))}
              hint="三平台活跃度选项并集；勾「不限」= 不做限制；读不到活跃信息时放行"
            />

            <div className="space-y-2">
              <Label>投递薪资（k/月）</Label>
              <div className="flex items-center gap-3">
                <Input
                  type="number"
                  min={0}
                  placeholder="下限，如 10"
                  value={config.salaryMin ?? ''}
                  onChange={(e) =>
                    setConfig((c) => ({
                      ...c,
                      salaryMin: e.target.value === '' ? null : Number(e.target.value),
                    }))
                  }
                  className="max-w-[160px]"
                />
                <span className="text-muted-foreground">—</span>
                <Input
                  type="number"
                  min={0}
                  placeholder="上限，如 25"
                  value={config.salaryMax ?? ''}
                  onChange={(e) =>
                    setConfig((c) => ({
                      ...c,
                      salaryMax: e.target.value === '' ? null : Number(e.target.value),
                    }))
                  }
                  className="max-w-[160px]"
                />
              </div>
              <p className="text-xs text-muted-foreground">
                这是唯一的投递薪资判定（平台搜索配置页不再提供薪资筛选）。
                按区间交集判定：岗位薪资与期望区间有重叠即放行，面议/日薪不拦。
              </p>
            </div>
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle>投递方向</CardTitle>
            <CardDescription>
              只投这些方向；不投的公司/岗位交给下面的黑名单
            </CardDescription>
          </CardHeader>
          <CardContent className="space-y-4">
            <div className="flex items-center gap-3">
              <Button
                type="button"
                size="sm"
                variant={config.relevance === 1 ? 'default' : 'outline'}
                onClick={() => setConfig((c) => ({ ...c, relevance: c.relevance === 1 ? 0 : 1 }))}
              >
                {config.relevance === 1 ? '已开启' : '已关闭'}
              </Button>
              <span className="text-sm text-muted-foreground">
                开启后，岗位标题不含下列任一方向词的直接跳过
              </span>
            </div>

            <div className="space-y-3">
              <Label>当前方向（{directions.length} 个）</Label>
              {directions.length === 0 ? (
                <p className="text-xs text-muted-foreground">
                  没有配置方向 = 不限方向，所有岗位都会通过
                </p>
              ) : (
                <div className="flex flex-wrap gap-2">
                  {directions.map((d) => (
                    <span
                      key={d}
                      className="inline-flex items-center gap-1.5 rounded-full border border-primary/20 bg-primary/10 px-3 py-1 text-sm text-primary"
                    >
                      {d}
                      <button
                        type="button"
                        onClick={() => removeDirection(d)}
                        className="text-primary/60 transition-colors hover:text-rose-500"
                        aria-label={`移除方向 ${d}`}
                      >
                        ×
                      </button>
                    </span>
                  ))}
                </div>
              )}

              <div className="flex gap-2">
                <Input
                  value={newDirection}
                  onChange={(e) => setNewDirection(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter') {
                      e.preventDefault()
                      addDirection()
                    }
                  }}
                  placeholder="输入方向词，如：Python / 后端 / 产品"
                />
                <Button
                  type="button"
                  onClick={addDirection}
                  disabled={!newDirection.trim()}
                  className="whitespace-nowrap"
                >
                  确定
                </Button>
              </div>
              <p className="text-xs text-muted-foreground">
                岗位标题包含任一方向词才投（不区分大小写）。排除不投的公司、岗位或 HR
                在下方黑名单里维护。
              </p>
            </div>
          </CardContent>
        </Card>

        {/* 黑名单统一在这里维护：platform="all" 表示全局，三个平台同时生效。
            各平台页面的黑名单面板仍然保留（用于只针对单个平台的排除），
            查询时后端会把「全局 + 本平台」一起带出。 */}
        <BlacklistPanel platform="all" title="黑名单（三平台通用）" />
      </div>

      <MessageModal modal={modal} onClose={() => setModal(null)} />
    </div>
  )
}
