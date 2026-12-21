'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import {
  BiFile, BiUpload, BiRefresh, BiTrash, BiCheckCircle, BiSave, BiTestTube, BiErrorCircle,
} from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Textarea } from '@/components/ui/textarea'
import PageHeader from '@/app/components/PageHeader'
import MessageModal, { MessageModalState } from '@/app/components/MessageModal'
import { API_BASE } from '@/lib/api'

interface ResumeItem {
  id: number
  fileName: string
  fileType: string
  status: string
  ocrEngine?: string
  errorMessage?: string
  isActive: boolean
  chunkCount: number
  embeddedChunkCount: number
  createdAt?: string
  updatedAt?: string
  rawText?: string
}

interface AiConfig {
  enabled: boolean
  decisionMode?: string
  autoApplyScore: number
  skipScore: number
  bgeWeight: number
  llmWeight: number
  llmEnabled: boolean
  llmBaseUrl: string
  llmApiKey: string
  llmApiKeyMasked?: string
  hasApiKey?: boolean
  llmModel: string
  llmTimeout: number
  generateGreeting: boolean
  embeddingModel: string
  embeddingDevice: string
  ocrEngine: string
  fallbackRuleEnabled: boolean
  topK: number
  llmEffectiveEnabled?: boolean
}

interface AiStatus {
  enabled: boolean
  aiReady: boolean
  embeddingAvailable: boolean
  embeddingModel: string
  llmConfigured: boolean
  llmCircuitOpen: boolean
  activeResume: {
    id: number
    fileName: string
    status: string
    chunkCount: number
    embeddedChunkCount: number
  } | null
  autoApplyScore: number
  skipScore: number
}

interface OptionItem {
  id: string
  label: string
  description?: string
  available?: boolean
  installed?: boolean
  source?: string
  localPath?: string
}

interface AiOptions {
  embeddingModels: OptionItem[]
  ocrEngines: OptionItem[]
  modelDir?: string
  modelDirExists?: boolean
}

const STATUS_TEXT: Record<string, string> = {
  parsing: '解析中',
  ready: '已就绪',
  failed: '解析失败',
}

function statusClass(status: string) {
  if (status === 'ready') return 'bg-emerald-500/10 text-emerald-600 dark:text-emerald-300'
  if (status === 'failed') return 'bg-rose-500/10 text-rose-600 dark:text-rose-300'
  return 'bg-amber-500/10 text-amber-600 dark:text-amber-300'
}

export default function ResumePage() {
  const [resumes, setResumes] = useState<ResumeItem[]>([])
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [detail, setDetail] = useState<ResumeItem | null>(null)
  const [textDraft, setTextDraft] = useState('')
  const [config, setConfig] = useState<AiConfig | null>(null)
  const [status, setStatus] = useState<AiStatus | null>(null)
  const [options, setOptions] = useState<AiOptions | null>(null)
  const [modal, setModal] = useState<MessageModalState>(null)
  const [busy, setBusy] = useState(false)
  const [switchingMode, setSwitchingMode] = useState(false)
  const fileRef = useRef<HTMLInputElement | null>(null)

  const flash = (msg: string, isError = false) => {
    setModal({ type: isError ? 'error' : 'success', message: msg })
  }

  const loadStatus = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/ai/status`)
      if (res.ok) setStatus(await res.json())
    } catch {
      // 忽略轮询错误
    }
  }, [])

  const loadConfig = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/ai/config`)
      if (res.ok) {
        const data = await res.json()
        setConfig({ ...data, llmApiKey: '' })
      }
    } catch {
      // 忽略
    }
  }, [])

  const loadOptions = useCallback(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/ai/options`)
      if (res.ok) setOptions(await res.json())
    } catch {
      // 忽略
    }
  }, [])

  const loadList = useCallback(async (keepSelection = true) => {
    try {
      const res = await fetch(`${API_BASE}/api/resume/list`)
      const data = await res.json()
      const items: ResumeItem[] = data.items || []
      setResumes(items)
      if (!keepSelection || selectedId === null) {
        const active = items.find((r) => r.isActive) || items[0]
        if (active) setSelectedId(active.id)
      }
    } catch {
      // 忽略
    }
  }, [selectedId])

  const loadDetail = useCallback(async (id: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/resume/${id}`)
      if (!res.ok) return
      const data = await res.json()
      const item: ResumeItem = data.resume
      setDetail(item)
      setTextDraft(item.rawText || '')
    } catch {
      // 忽略
    }
  }, [])

  useEffect(() => {
    loadConfig()
    loadList(false)
    loadStatus()
    loadOptions()
  }, [loadConfig, loadList, loadStatus, loadOptions])

  useEffect(() => {
    if (selectedId !== null) loadDetail(selectedId)
  }, [selectedId, loadDetail])

  useEffect(() => {
    const hasParsing = resumes.some((r) => r.status === 'parsing')
    if (!hasParsing) return
    const timer = setInterval(() => {
      loadList(true)
      if (selectedId !== null) loadDetail(selectedId)
      loadStatus()
    }, 2000)
    return () => clearInterval(timer)
  }, [resumes, selectedId, loadList, loadDetail, loadStatus])

  const upload = async (file: File) => {
    setBusy(true)
    try {
      const form = new FormData()
      form.append('file', file)
      const res = await fetch(`${API_BASE}/api/resume/upload`, { method: 'POST', body: form })
      const data = await res.json()
      if (!res.ok || data.success === false) throw new Error(data.message || '上传失败')
      flash('简历已上传，正在解析与向量化...')
      await loadList(false)
      if (data.resume?.id) setSelectedId(data.resume.id)
      loadStatus()
    } catch (e) {
      flash(e instanceof Error ? e.message : '上传失败', true)
    } finally {
      setBusy(false)
      if (fileRef.current) fileRef.current.value = ''
    }
  }

  const activate = async (id: number) => {
    const res = await fetch(`${API_BASE}/api/resume/${id}/activate`, { method: 'POST' })
    const data = await res.json()
    if (!res.ok) return flash(data.message || '切换失败', true)
    flash(data.message || '已设为当前简历')
    await loadList(true)
    loadStatus()
  }

  const reparse = async (id: number) => {
    const res = await fetch(`${API_BASE}/api/resume/${id}/reparse`, { method: 'POST' })
    const data = await res.json()
    if (!res.ok) return flash(data.message || '重新解析失败', true)
    flash('已开始重新解析')
    await loadList(true)
    loadDetail(id)
  }

  const remove = async (id: number) => {
    if (!window.confirm('确认删除这份简历及其向量数据？')) return
    const res = await fetch(`${API_BASE}/api/resume/${id}`, { method: 'DELETE' })
    const data = await res.json()
    if (!res.ok) return flash(data.message || '删除失败', true)
    flash('简历已删除')
    if (selectedId === id) {
      setSelectedId(null)
      setDetail(null)
      setTextDraft('')
    }
    await loadList(false)
    loadStatus()
  }

  const saveText = async () => {
    if (!detail) return
    setBusy(true)
    try {
      const res = await fetch(`${API_BASE}/api/resume/${detail.id}/text`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ text: textDraft }),
      })
      const data = await res.json()
      if (!res.ok) throw new Error(data.message || '保存失败')
      flash('文本已保存，正在重新切块与向量化...')
      await loadList(true)
      loadDetail(detail.id)
    } catch (e) {
      flash(e instanceof Error ? e.message : '保存失败', true)
    } finally {
      setBusy(false)
    }
  }

  const updateCfg = (patch: Partial<AiConfig>) => {
    setConfig((prev) => (prev ? { ...prev, ...patch } : prev))
  }

  const switchMode = async (enableAi: boolean) => {
    if (switchingMode) return
    setSwitchingMode(true)
    try {
      const res = await fetch(`${API_BASE}/api/ai/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ decisionMode: enableAi ? 'ai' : 'local' }),
      })
      const data = await res.json()
      if (!res.ok || data.success === false) throw new Error(data.message || '切换失败')
      const savedEnabled = typeof data.config?.enabled === 'boolean' ? data.config.enabled : enableAi
      // 只同步模式字段，保留页面上尚未保存的其它编辑
      updateCfg({ enabled: savedEnabled, decisionMode: savedEnabled ? 'ai' : 'local' })
      let readyNote = ''
      if (enableAi) {
        try {
          const sres = await fetch(`${API_BASE}/api/ai/status`)
          if (sres.ok) {
            const statusData = await sres.json()
            setStatus(statusData)
            if (!statusData.aiReady) {
              readyNote = '\n注意：当前 AI 匹配尚未就绪（需要激活简历并完成 BGE 向量化、且 BGE 模型可用），未就绪时会按本地规则兜底。'
            }
          }
        } catch {
          // 状态读取失败不影响模式切换
        }
      }
      flash(enableAi
        ? `已切换到 LLM 判定模式：使用岗位 JD 与简历的语义匹配决定投递。${readyNote}`
        : '已切换到本地判定模式：使用「本地判定」页的学历、经验、薪资、活跃度、方向与统一黑名单规则决定投递。')
    } catch (e) {
      flash(e instanceof Error ? e.message : '切换失败', true)
    } finally {
      setSwitchingMode(false)
    }
  }

  const saveConfig = async () => {
    if (!config) return
    setBusy(true)
    try {
      const res = await fetch(`${API_BASE}/api/ai/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          ...config,
          decisionMode: config.enabled ? 'ai' : 'local',
        }),
      })
      const data = await res.json()
      if (!res.ok || data.success === false) throw new Error(data.message || '保存失败')
      setConfig({ ...data.config, llmApiKey: '' })
      flash('AI 匹配配置已保存')
      loadStatus()
      loadOptions()
    } catch (e) {
      flash(e instanceof Error ? e.message : '保存失败', true)
    } finally {
      setBusy(false)
    }
  }

  const testEmbedding = async () => {
    setBusy(true)
    try {
      const res = await fetch(`${API_BASE}/api/ai/test-embedding`, { method: 'POST' })
      const data = await res.json()
      if (!res.ok || data.success === false) throw new Error(data.message || '测试失败')
      flash(data.message || 'BGE 可用')
      loadStatus()
    } catch (e) {
      flash(e instanceof Error ? e.message : '测试失败', true)
    } finally {
      setBusy(false)
    }
  }

  const testLlm = async () => {
    if (!config) return
    setBusy(true)
    try {
      const res = await fetch(`${API_BASE}/api/ai/test-llm`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          llmBaseUrl: config.llmBaseUrl,
          llmApiKey: config.llmApiKey,
          llmModel: config.llmModel,
          llmTimeout: config.llmTimeout,
        }),
      })
      const data = await res.json()
      if (!res.ok || data.success === false) throw new Error(data.message || '测试失败')
      flash(data.message || 'LLM 连接成功')
    } catch (e) {
      flash(e instanceof Error ? e.message : '测试失败', true)
    } finally {
      setBusy(false)
    }
  }

  const modelList: OptionItem[] = (() => {
    const list = options?.embeddingModels?.length
      ? [...options.embeddingModels]
      : (config?.embeddingModel ? [{ id: config.embeddingModel, label: config.embeddingModel, description: '' }] : [])
    if (config?.embeddingModel && !list.some((o) => o.id === config.embeddingModel)) {
      list.unshift({ id: config.embeddingModel, label: `${config.embeddingModel}（当前配置）`, description: '' })
    }
    return list
  })()
  const ocrList: OptionItem[] = (() => {
    const list = options?.ocrEngines?.length
      ? [...options.ocrEngines]
      : (config?.ocrEngine ? [{ id: config.ocrEngine, label: config.ocrEngine, description: '' }] : [])
    if (config?.ocrEngine && !list.some((o) => o.id === config.ocrEngine)) {
      list.unshift({ id: config.ocrEngine, label: `${config.ocrEngine}（当前配置）`, description: '' })
    }
    return list
  })()
  const selectedModelDesc = modelList.find((o) => o.id === config?.embeddingModel)?.description || ''
  const selectedOcrDesc = ocrList.find((o) => o.id === config?.ocrEngine)?.description || ''

  return (
    <div>
      <PageHeader
        icon={<BiFile />}
        title="上传简历"
        subtitle="上传并解析简历生成 BGE 向量；下方的 AI 匹配设置可调整投递判定模式、阈值与 LLM 配置"
        actions={
          <Button variant="outline" size="sm" onClick={() => { loadList(true); loadStatus(); loadOptions(); }}>
            <BiRefresh className="mr-1" /> 刷新
          </Button>
        }
      />

      <MessageModal modal={modal} onClose={() => setModal(null)} />

      <div className="space-y-6">
        <div className="grid gap-6 lg:grid-cols-5">
        <div className="lg:col-span-2 space-y-4">
          <Card>
            <CardHeader>
              <CardTitle className="text-base">上传简历</CardTitle>
              <CardDescription>
                支持 PDF、DOCX、TXT、MD，以及图片 / 扫描版 PDF（OCR 自动识别）
              </CardDescription>
            </CardHeader>
            <CardContent className="space-y-3">
              <input
                ref={fileRef}
                type="file"
                accept=".pdf,.docx,.txt,.md,.markdown,.png,.jpg,.jpeg,.bmp,.webp"
                className="hidden"
                onChange={(e) => {
                  const f = e.target.files?.[0]
                  if (f) upload(f)
                }}
              />
              <Button disabled={busy} onClick={() => fileRef.current?.click()}>
                <BiUpload className="mr-1" /> 选择简历文件上传
              </Button>
              <p className="text-xs text-muted-foreground">
                上传后会自动解析文字、按段落切块并生成 BGE 向量；可点击“修正文本”修改 OCR 识别结果。
              </p>
            </CardContent>
          </Card>

          <Card>
            <CardHeader>
              <CardTitle className="text-base">简历列表</CardTitle>
            </CardHeader>
            <CardContent className="space-y-2">
              {resumes.length === 0 && (
                <p className="text-sm text-muted-foreground">还没有上传简历</p>
              )}
              {resumes.map((r) => (
                <div
                  key={r.id}
                  onClick={() => setSelectedId(r.id)}
                  className={`cursor-pointer rounded-lg border p-3 transition-colors ${selectedId === r.id ? 'border-teal-500/60 bg-teal-500/5' : 'border-slate-200 dark:border-white/10 hover:border-teal-400/40'}`}
                >
                  <div className="flex items-center gap-2">
                    <span className="flex-1 truncate text-sm font-medium">{r.fileName}</span>
                    {r.isActive && (
                      <span className="rounded bg-teal-500/15 px-1.5 py-0.5 text-[11px] text-teal-600 dark:text-teal-300">
                        当前简历
                      </span>
                    )}
                    <span className={`rounded px-1.5 py-0.5 text-[11px] ${statusClass(r.status)}`}>
                      {STATUS_TEXT[r.status] || r.status}
                    </span>
                  </div>
                  <div className="mt-1 text-xs text-muted-foreground">
                    切块 {r.chunkCount} · 已向量化 {r.embeddedChunkCount}
                    {r.ocrEngine ? ` · OCR ${r.ocrEngine}` : ''}
                  </div>
                  {r.errorMessage && (
                    <div className="mt-1 text-xs text-rose-500 break-all">{r.errorMessage}</div>
                  )}
                  <div className="mt-2 flex flex-wrap gap-2">
                    {!r.isActive && (
                      <Button size="sm" variant="outline" disabled={busy || r.status !== 'ready'} onClick={(e) => { e.stopPropagation(); activate(r.id) }}>
                        设为当前
                      </Button>
                    )}
                    <Button size="sm" variant="outline" disabled={busy} onClick={(e) => { e.stopPropagation(); reparse(r.id) }}>
                      <BiRefresh className="mr-1" /> 重新解析
                    </Button>
                    <Button size="sm" variant="outline" disabled={busy} onClick={(e) => { e.stopPropagation(); remove(r.id) }}>
                      <BiTrash className="mr-1" /> 删除
                    </Button>
                  </div>
                </div>
              ))}
            </CardContent>
          </Card>
        </div>

        <div className="lg:col-span-3 space-y-4">
          <Card>
            <CardHeader>
              <CardTitle className="text-base">简历文本预览 / 修正</CardTitle>
              <CardDescription>
                {detail ? `${detail.fileName} · ${STATUS_TEXT[detail.status] || detail.status}` : '从左侧选择一份简历'}
              </CardDescription>
            </CardHeader>
            <CardContent className="space-y-3">
              <Textarea
                value={textDraft}
                onChange={(e) => setTextDraft(e.target.value)}
                disabled={!detail || detail.status === 'parsing'}
                className="min-h-[220px] font-mono text-xs"
                placeholder="解析完成后这里显示提取到的简历文本，可手动修正 OCR 错误后保存"
              />
              <div className="flex items-center gap-2">
                <Button size="sm" disabled={!detail || busy || !textDraft.trim()} onClick={saveText}>
                  <BiSave className="mr-1" /> 保存文本并重新向量化
                </Button>
                {detail && (
                  <span className="text-xs text-muted-foreground">
                    字数 {textDraft.length} · 切块 {detail.chunkCount} · 向量 {detail.embeddedChunkCount}
                  </span>
                )}
              </div>
            </CardContent>
          </Card>
        </div>
      </div>

      {/* AI 匹配设置：独立板块 */}
      <Card>
        <CardHeader>
          <CardTitle className="text-base">AI 匹配设置</CardTitle>
          <CardDescription>
            综合分 = BGE 分 × BGE 权重 + LLM 分 × LLM 权重；LLM 不可用时自动降级
          </CardDescription>
        </CardHeader>
            <CardContent className="space-y-4">
              {status && (
                <div className="grid gap-2 rounded-md bg-slate-500/5 p-3 text-xs sm:grid-cols-2">
                  <div>AI 匹配状态：{status.enabled ? (status.aiReady ? '就绪' : '未就绪') : '已关闭'}</div>
                  <div>BGE 模型：{status.embeddingAvailable ? '可用' : '不可用'}（{status.embeddingModel}）</div>
                  <div>LLM 精排：{status.llmConfigured ? '已配置' : '未配置（仅用 BGE）'}</div>
                  <div>当前简历：{status.activeResume ? `${status.activeResume.fileName}（向量 ${status.activeResume.embeddedChunkCount}/${status.activeResume.chunkCount}）` : '未设置'}</div>
                </div>
              )}
              {config && (
                <>
                  <div className="grid gap-3 sm:grid-cols-2">
                    <div>
                      <Label>自动投递阈值（0-100）</Label>
                      <Input type="number" value={config.autoApplyScore}
                        onChange={(e) => updateCfg({ autoApplyScore: Number(e.target.value) })} className="mt-1" />
                    </div>
                    <div>
                      <Label>跳过阈值（低于该分不进入待投递区）</Label>
                      <Input type="number" value={config.skipScore}
                        onChange={(e) => updateCfg({ skipScore: Number(e.target.value) })} className="mt-1" />
                    </div>
                    <div>
                      <Label>BGE 权重</Label>
                      <Input type="number" step="0.05" value={config.bgeWeight}
                        onChange={(e) => updateCfg({ bgeWeight: Number(e.target.value) })} className="mt-1" />
                    </div>
                    <div>
                      <Label>LLM 权重</Label>
                      <Input type="number" step="0.05" value={config.llmWeight}
                        onChange={(e) => updateCfg({ llmWeight: Number(e.target.value) })} className="mt-1" />
                    </div>
                    <div>
                      <Label>BGE 模型</Label>
                      <Select value={config.embeddingModel}
                        onChange={(e) => updateCfg({ embeddingModel: e.target.value })} className="mt-1">
                        {modelList.map((m) => (
                          <option key={m.id} value={m.id}>{m.label}</option>
                        ))}
                      </Select>
                      <p className="mt-1 text-xs text-muted-foreground">
                        {selectedModelDesc || '从本机已下载模型与预设模型中选择'}
                      </p>
                    </div>
                    <div>
                      <Label>OCR 引擎</Label>
                      <Select value={config.ocrEngine}
                        onChange={(e) => updateCfg({ ocrEngine: e.target.value })} className="mt-1">
                        {ocrList.map((o) => (
                          <option key={o.id} value={o.id}>{o.label}</option>
                        ))}
                      </Select>
                      <p className="mt-1 text-xs text-muted-foreground">
                        {selectedOcrDesc || '自动会优先使用已安装的 OCR 引擎'}
                      </p>
                    </div>
                  </div>

                  <div className="rounded-lg border border-slate-200/70 dark:border-white/10 p-3">
                    <div className="text-sm font-medium">投递判定模式</div>
                    <div className="mt-2 flex flex-wrap gap-2">
                      <Button type="button" size="sm" variant={!config.enabled ? 'default' : 'outline'}
                        disabled={switchingMode}
                        onClick={() => switchMode(false)}>
                        本地判定模式
                      </Button>
                      <Button type="button" size="sm" variant={config.enabled ? 'default' : 'outline'}
                        disabled={switchingMode}
                        onClick={() => switchMode(true)}>
                        LLM 判定模式
                      </Button>
                      <span className="self-center text-xs text-muted-foreground">
                        当前：{config.enabled ? 'LLM 判定模式（BGE + LLM）' : '本地判定模式'}
                      </span>
                    </div>
                    <p className="mt-2 text-xs text-muted-foreground">
                      {config.enabled
                        ? '使用岗位 JD 与简历做 BGE 向量召回 + LLM 精排（未配置 LLM 时仅用 BGE），达到自动阈值直接投递，未达标进入待投递区；本地判定的统一黑名单与地域限制仍然生效。'
                        : '使用「本地判定」页的学历、经验、薪资、活跃度、方向白名单与统一黑名单规则决定是否投递。'}
                    </p>
                  </div>

                  <div className="flex flex-wrap items-center gap-4 text-sm">
                    <label className="flex items-center gap-2">
                      <input type="checkbox" checked={config.llmEnabled}
                        onChange={(e) => updateCfg({ llmEnabled: e.target.checked })} />
                      启用 LLM 精排
                    </label>
                    <label className="flex items-center gap-2">
                      <input type="checkbox" checked={config.generateGreeting}
                        onChange={(e) => updateCfg({ generateGreeting: e.target.checked })} />
                      生成建议招呼语
                    </label>
                    <label className="flex items-center gap-2">
                      <input type="checkbox" checked={config.fallbackRuleEnabled}
                        onChange={(e) => updateCfg({ fallbackRuleEnabled: e.target.checked })} />
                      AI 不可用时回退本地规则
                    </label>
                  </div>

                  <div className="space-y-3 rounded-lg border border-dashed border-slate-300 dark:border-white/15 p-3">
                    <div className="text-sm font-medium">LLM 精排（OpenAI 兼容接口）</div>
                    <div className="grid gap-3 sm:grid-cols-2">
                      <div>
                        <Label>Base URL</Label>
                        <Input value={config.llmBaseUrl}
                          onChange={(e) => updateCfg({ llmBaseUrl: e.target.value })}
                          placeholder="https://api.deepseek.com/v1" className="mt-1" />
                      </div>
                      <div>
                        <Label>模型名称</Label>
                        <Input value={config.llmModel}
                          onChange={(e) => updateCfg({ llmModel: e.target.value })}
                          placeholder="deepseek-chat / qwen-plus" className="mt-1" />
                      </div>
                      <div>
                        <Label>API Key</Label>
                        <Input type="password" value={config.llmApiKey}
                          onChange={(e) => updateCfg({ llmApiKey: e.target.value })}
                          placeholder={config.hasApiKey ? `已保存（${config.llmApiKeyMasked}），留空不修改` : 'sk-...'} className="mt-1" />
                      </div>
                      <div>
                        <Label>超时（秒）</Label>
                        <Input type="number" value={config.llmTimeout}
                          onChange={(e) => updateCfg({ llmTimeout: Number(e.target.value) })} className="mt-1" />
                      </div>
                    </div>
                    <Button size="sm" variant="outline" disabled={busy} onClick={testLlm}>
                      <BiTestTube className="mr-1" /> 测试 LLM 连接
                    </Button>
                  </div>

                  <div className="flex flex-wrap gap-2">
                    <Button disabled={busy} onClick={saveConfig}>
                      <BiSave className="mr-1" /> 保存设置
                    </Button>
                    <Button variant="outline" disabled={busy} onClick={testEmbedding}>
                      <BiTestTube className="mr-1" /> 测试 BGE 向量模型
                    </Button>
                  </div>
                </>
              )}
            </CardContent>
          </Card>
      </div>
    </div>
  )
}
