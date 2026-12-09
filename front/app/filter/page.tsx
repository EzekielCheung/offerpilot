'use client'

import { useEffect, useState } from 'react'
import { BiFilterAlt, BiSave, BiInfoCircle } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Textarea } from '@/components/ui/textarea'
import PageHeader from '@/app/components/PageHeader'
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
}: {
  label: string
  options: string[]
  value?: string
  onChange: (v: string) => void
  hint?: string
}) {
  const selected = splitValues(value)
  return (
    <div className="space-y-2">
      <Label>{label}</Label>
      <div className="flex flex-wrap gap-2 pt-1">
        {options.map((o) => (
          <Button
            key={o}
            type="button"
            size="sm"
            variant={selected.includes(o) ? 'default' : 'outline'}
            onClick={() => onChange(toggleValue(value, o))}
          >
            {o}
          </Button>
        ))}
      </div>
      {hint ? <p className="text-xs text-muted-foreground">{hint}</p> : null}
    </div>
  )
}

const DEGREE_OPTIONS = ['不限', '博士', '硕士', '本科', '大专', '中专/中技', '高中', '初中及以下']
const EXPERIENCE_OPTIONS = ['不限', '应届生', '1年以内', '1-3年', '3-5年', '5-10年', '10年以上']
const SCALE_OPTIONS = [
  '不限',
  '1-49人',
  '50-99人',
  '100-499人',
  '500-999人',
  '1000-2000人',
  '2000-5000人',
  '5000-9999人',
  '10000人以上',
]
const ACTIVITY_OPTIONS = ['不限', '一天以内', '三天以内', '一周以内', '一个月以内']

interface LocalFilterConfig {
  id?: number
  degree?: string
  experience?: string
  companySize?: string
  salaryMin?: number | null
  salaryMax?: number | null
  activity?: string
  relevance?: number
  relevanceExclude?: string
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
    relevance: 1,
    relevanceExclude: '',
  })
  const [loading, setLoading] = useState(true)
  const [saving, setSaving] = useState(false)
  const [message, setMessage] = useState<string>('')

  useEffect(() => {
    let cancelled = false
    ;(async () => {
      try {
        const res = await fetch(`${API_BASE}/api/local-filter`)
        const data = await res.json()
        if (!cancelled && data?.success && data.data) {
          setConfig({
            degree: data.data.degree || '',
            experience: data.data.experience || '',
            companySize: data.data.companySize || '',
            salaryMin: data.data.salaryMin ?? null,
            salaryMax: data.data.salaryMax ?? null,
            activity: data.data.activity || '',
            relevance: data.data.relevance ?? 1,
            relevanceExclude: data.data.relevanceExclude || '',
          })
        }
      } catch (e) {
        if (!cancelled) setMessage('读取配置失败：' + String(e))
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
    setMessage('')
    try {
      const res = await fetch(`${API_BASE}/api/local-filter`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(config),
      })
      const data = await res.json()
      if (data?.success) {
        setMessage('已保存，下轮投递生效')
      } else {
        setMessage('保存失败：' + (data?.message || '未知错误'))
      }
    } catch (e) {
      setMessage('保存失败：' + String(e))
    } finally {
      setSaving(false)
    }
  }

  return (
    <div className="max-w-4xl mx-auto">
      <PageHeader
        icon={<BiFilterAlt />}
        title="本地判定"
        subtitle="三个平台共用。站点只负责按关键词搜索，投不投全部由这里判定"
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
            <strong>本页只决定「投不投」，不影响搜索。</strong>站点搜索时带哪些筛选条件，
            由各平台页面（Boss / 猎聘 / 智联）的产品配置决定；这里的条件只用于投递前的最终判定。
            两处配置最好保持接近——本地判定比搜索更严格，搜到的会被判掉；更宽松，想投的档位根本搜不到。
          </p>
          <p>
            <strong>「不限」的含义</strong>：勾选「不限」= 只投<strong>岗位标注"经验不限 / 学历不限"</strong>的那批岗位，
            它不是"这一项不限制"。想要覆盖全部，请把<strong>所有档位都勾上</strong>；
            整项<strong>一个都不勾</strong>才是"这一项不筛选"。
          </p>
          <p className="text-xs">
            例：经验只勾「1-3年」→ 只投要求 1-3 年的；勾「1-3年 + 不限」→ 1-3年 和写"经验不限"的都投；
            全部勾上 → 全部投。
          </p>
        </div>
      </div>

      {message ? (
        <div className="mb-6 rounded-lg border border-teal-500/30 bg-teal-500/10 px-3 py-2 text-sm text-teal-700 dark:text-teal-300">
          {message}
        </div>
      ) : null}

      <div className="space-y-6">
        <Card>
          <CardHeader>
            <CardTitle>硬性条件</CardTitle>
            <CardDescription>不满足任一项直接跳过，日志会记录跳过原因</CardDescription>
          </CardHeader>
          <CardContent className="space-y-6">
            <ChipGroup
              label="学历"
              options={DEGREE_OPTIONS}
              value={config.degree}
              onChange={(v) => setConfig((c) => ({ ...c, degree: v }))}
              hint="勾「不限」= 只投岗位写「学历不限」的；要全部请全选各档位"
            />
            <ChipGroup
              label="工作年限"
              options={EXPERIENCE_OPTIONS}
              value={config.experience}
              onChange={(v) => setConfig((c) => ({ ...c, experience: v }))}
              hint="按区间交集判定，多选取并集；勾「不限」= 只投岗位写「经验不限」的"
            />
            <ChipGroup
              label="企业规模"
              options={SCALE_OPTIONS}
              value={config.companySize}
              onChange={(v) => setConfig((c) => ({ ...c, companySize: v }))}
              hint="多选取并集；勾「不限」= 只投公司规模标注不限的"
            />
            <ChipGroup
              label="招聘者活跃度"
              options={ACTIVITY_OPTIONS}
              value={config.activity}
              onChange={(v) => setConfig((c) => ({ ...c, activity: v }))}
              hint="活跃度没有「岗位不限」的概念，勾「不限」= 不做限制；读不到活跃信息时放行"
            />

            <div className="space-y-2">
              <Label>期望薪资（k/月）</Label>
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
                按区间交集判定：岗位薪资与期望区间有重叠即放行，面议/日薪不拦
              </p>
            </div>
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle>方向闸门</CardTitle>
            <CardDescription>过滤标题蹭了关键词、但实际不对口的岗位</CardDescription>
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
                开启后，销售/外包/产品经理/测试/机器人/视觉等方向直接跳过
              </span>
            </div>

            <div className="space-y-2">
              <Label>自定义排除词</Label>
              <Textarea
                placeholder="每行一个，或逗号分隔。例如：&#10;游戏&#10;医疗影像"
                rows={4}
                value={config.relevanceExclude ?? ''}
                onChange={(e) => setConfig((c) => ({ ...c, relevanceExclude: e.target.value }))}
              />
              <p className="text-xs text-muted-foreground">
                岗位标题命中任一即跳过。与内置词库叠加生效，仅在方向闸门开启时起作用；
                换行和逗号都支持。公司与招聘者黑名单仍在各平台页面单独配置。
              </p>
            </div>
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle>黑名单</CardTitle>
            <CardDescription>仍在各平台页面单独配置</CardDescription>
          </CardHeader>
          <CardContent>
            <p className="text-sm text-muted-foreground">
              公司/招聘者黑名单按平台分开维护（三个平台的公司池不同），
              请在 Boss / 猎聘 / 智联 各页面的「黑名单」面板里配置。
            </p>
          </CardContent>
        </Card>
      </div>
    </div>
  )
}
