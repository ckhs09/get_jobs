'use client'

import { useEffect, useRef, useState } from 'react'
import { API_BASE } from '@/lib/api'
import { AiRequestGate } from '@/lib/ai-request-state'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'

type Provider = { baseUrl: string; apiKey: string; model: string }
type Sample = { resume: string; prompt: string; reference: string; keyword: string; title: string; company: string; jd: string }
type Result = { channel?: string; model?: string; elapsedMs?: number; requestOk?: boolean; qualityOk?: boolean; category?: string; detail?: string; reply?: string; greeting?: string; validation?: string; diagnostic?: string; models?: string[] }
const blank = { baseUrl: '', apiKey: '', model: '' }

function Channel({ name, label, initial, sample }: { name: string; label: string; initial: Provider; sample: Sample }) {
  const [form, setForm] = useState(initial)
  const [confirmed, setConfirmed] = useState(false)
  const [busy, setBusy] = useState(false)
  const [models, setModels] = useState<string[]>([])
  const [query, setQuery] = useState('')
  const [result, setResult] = useState<Result | null>(null)
  const [status, setStatus] = useState('尚未请求；不会自动访问服务')
  const gate = useRef(new AiRequestGate())
  const abort = useRef<AbortController | null>(null)
  const lock = useRef(false)
  const sampleJson = JSON.stringify(sample)
  useEffect(() => {
    gate.current.invalidate(); abort.current?.abort()
    setStatus('表单或样本已更新，之前结果仅供参考；需重新请求')
  }, [sampleJson])
  useEffect(() => () => { gate.current.invalidate(); abort.current?.abort() }, [])
  function edit(field: keyof Provider, value: string) {
    gate.current.invalidate(); abort.current?.abort()
    if (field !== 'model') { setConfirmed(false); setModels([]) }
    setForm(previous => ({ ...previous, [field]: value }))
    setStatus('配置已修改，旧响应不会覆盖本表单；请确认当前服务对应的 Key')
  }
  async function run(operation: 'models' | 'test' | 'preview') {
    if (lock.current) return
    if (!confirmed || !form.baseUrl.trim() || !form.apiKey.trim()) { setStatus('请填写地址、Key 并确认 Key 对应当前服务。'); return }
    if (operation !== 'models' && !form.model.trim()) { setStatus('请明确选择或输入模型，不会自动代选。'); return }
    if (operation === 'preview' && (!sample.resume.trim() || !sample.jd.trim())) { setStatus('预览需要当前简历和岗位描述。'); return }
    if (operation !== 'models' && !window.confirm(operation === 'test'
      ? `${label} · ${form.model}：将发送一条不含简历的简短请求，可能产生少量费用。继续？`
      : `${label} · ${form.model}：将把当前简历、岗位内容和提示词发送至所选 AI 服务，可能多次请求并产生费用。只生成预览，不打开 BOSS、不沟通、不记录真实投递。继续？`)) return
    lock.current = true; setBusy(true)
    const token = gate.current.begin(), controller = new AbortController(); abort.current = controller
    const timeout = setTimeout(() => controller.abort(), operation === 'preview' ? 110000 : 30000)
    const started = performance.now()
    setStatus(`${label} · ${form.model || '模型列表'} · 请求中…`)
    try {
      const response = await fetch(`${API_BASE}/api/ai/workbench/${operation}`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, signal: controller.signal,
        body: JSON.stringify({ ...form, ...(operation === 'preview' ? sample : {}), channel: name, keyConfirmed: 'true', consent: 'true' })
      })
      const data: Result = await response.json()
      if (!gate.current.current(token)) return
      setResult(data)
      if (operation === 'models' && data.requestOk && data.models) setModels(data.models)
      setStatus(data.requestOk ? '请求完成。列表/响应不代表模型一定有调用权限或支持聊天生成。' : '请求未成功；已保留模型输入及诊断结果。')
    } catch {
      if (!gate.current.current(token)) return
      setResult({ channel: label, model: form.model, elapsedMs: Math.round(performance.now() - started), requestOk: false,
        category: controller.signal.aborted ? 'TIMEOUT' : 'LOCAL_CONNECTION', detail: controller.signal.aborted ? '本地等待超时或请求取消。' : '无法连接本地后端或响应格式错误；这不是 AI 鉴权/余额结论。' })
      setStatus('操作未完成；已保留模型输入。')
    } finally {
      clearTimeout(timeout); lock.current = false; setBusy(false)
    }
  }
  async function save() {
    if (lock.current) return
    if (form.apiKey && !confirmed) { setStatus('保存前请确认此 Key 对应当前服务。'); return }
    lock.current = true; setBusy(true)
    const token = gate.current.begin()
    const prefix = name === 'fallback' ? 'FALLBACK_' : ''
    try {
      const response = await fetch(`${API_BASE}/api/config`, { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ [prefix + 'BASE_URL']: form.baseUrl, [prefix + 'API_KEY']: form.apiKey, [prefix + 'MODEL']: form.model }), signal: AbortSignal.timeout(15000) })
      const data = await response.json()
      if (gate.current.current(token)) setStatus(data.success ? '仅此通道三项 AI 配置已保存，未保存其他设置。' : '保存失败；输入仍保留。')
    } catch { if (gate.current.current(token)) setStatus('保存失败；输入仍保留。') }
    finally { lock.current = false; setBusy(false) }
  }
  const visible = models.filter(id => id.toLowerCase().includes(query.toLowerCase()))
  return <Card><CardHeader><CardTitle>{label}通道</CardTitle></CardHeader><CardContent className="space-y-3">
    <label className="block">Base URL（根地址或 /v1，不含查询参数）<Input value={form.baseUrl} onChange={e => edit('baseUrl', e.target.value)} /></label>
    <label className="block">API Key（不会随模型请求写入 URL）<Input type="password" autoComplete="off" value={form.apiKey} onChange={e => edit('apiKey', e.target.value)} /></label>
    <label className="flex gap-2"><input type="checkbox" checked={confirmed} onChange={e => { gate.current.invalidate(); setConfirmed(e.target.checked) }} />我确认此 Key 属于上方服务；修改地址/Key 后需重新确认</label>
    <label className="block">所选模型（可手动输入）<Input value={form.model} onChange={e => edit('model', e.target.value)} placeholder="不会默认选择模型" /></label>
    <Button disabled={busy || !confirmed} onClick={() => run('models')}>获取模型</Button>
    <Input aria-label={`${label}模型搜索`} placeholder="搜索已获取的模型" value={query} onChange={e => setQuery(e.target.value)} />
    <select className="w-full border p-2 bg-background" aria-label={`${label}选择模型`} value="" onChange={e => e.target.value && edit('model', e.target.value)}>
      <option value="">选择模型（不自动代选）· {visible.length} 项</option>{visible.slice(0, 500).map(id => <option key={id} value={id}>{id}</option>)}
    </select>
    <p className="text-sm">出现在列表中不代表一定有调用权限或支持聊天生成；获取失败不会清空已填模型。</p>
    <div className="flex flex-wrap gap-2"><Button disabled={busy || !confirmed} onClick={() => run('test')}>测试所选模型（可能收费）</Button>
      <Button disabled={busy || !confirmed} onClick={() => run('preview')}>预览打招呼效果（含简历）</Button>
      <Button disabled={busy} variant="outline" onClick={save}>仅保存此通道配置</Button></div>
    <p role="status">{status}</p>
    {result && <div className="border rounded p-3 space-y-2" aria-live="polite">
      <p>通道：{result.channel} · 模型：{result.model || '模型列表'} · 耗时：{result.elapsedMs} ms</p>
      <p>请求：{result.requestOk ? '成功' : '未成功'} · 分类：{result.category}</p>
      {result.qualityOk !== undefined && <p>招呼校验：{result.qualityOk ? '通过' : '未通过（不是连接失败）'}</p>}
      <p>{result.detail || result.validation}</p><pre className="whitespace-pre-wrap break-all">{result.greeting || result.reply}</pre>
      {result.diagnostic && <details open><summary>预览诊断（可能含简历片段，请勿公开）</summary><pre className="whitespace-pre-wrap break-all">{result.diagnostic}</pre></details>}
    </div>}
  </CardContent></Card>
}

export default function AiWorkbench() {
  const [providers, setProviders] = useState<{ primary: Provider; fallback: Provider } | null>(null)
  const [sample, setSample] = useState<Sample>({ resume: '', prompt: '', reference: '', keyword: '', title: '', company: '', jd: '' })
  const [loadStatus, setLoadStatus] = useState('正在读取本地 AI 配置；尚未访问任何 AI 服务…')
  useEffect(() => {
    const controller = new AbortController(); let active = true
    const timeout = setTimeout(() => controller.abort(), 15000)
    Promise.all([fetch(`${API_BASE}/api/config`, { signal: controller.signal }).then(r => r.json()), fetch(`${API_BASE}/api/ai/config`, { signal: controller.signal }).then(r => r.json())])
      .then(([config, ai]) => {
        if (!active) return
        if (!config.success || !ai.success) throw new Error('load')
        const c = config.data || {}
        setProviders({ primary: { baseUrl: c.BASE_URL ?? 'https://api.chatnest.top/v1', apiKey: c.API_KEY ?? '', model: c.MODEL ?? '' },
          fallback: { baseUrl: c.FALLBACK_BASE_URL ?? '', apiKey: c.FALLBACK_API_KEY ?? '', model: c.FALLBACK_MODEL ?? '' } })
        setSample(s => ({ ...s, resume: ai.data?.introduce ?? '', prompt: ai.data?.prompt ?? '' }))
        setLoadStatus('已读取本地配置。只有主动点击操作才会向 AI 服务发送请求；不会自动保存表单。')
      }).catch(() => { if (active) setLoadStatus('本地配置读取失败，未用空值覆盖。请确认本地后端正常后重新打开此页。') })
    return () => { active = false; clearTimeout(timeout); controller.abort() }
  }, [])
  return <main className="space-y-5"><h1 className="text-2xl font-bold">AI 配置与测试</h1>
    <Card><CardHeader><CardTitle>肥鱼白饭店 API</CardTitle></CardHeader><CardContent className="space-y-2">
      <p>作者运营、非必选；可以使用其他 OpenAI 兼容服务。</p><p>提供 AI 模型 API 接入，可前往肥鱼白饭店注册账号、查看可用模型及价格，并创建自己的 API Key。</p>
      <a className="underline mr-4" href="https://api.chatnest.top" target="_blank" rel="noopener noreferrer">访问肥鱼白饭店</a>
      <a className="underline" href="https://api.chatnest.top" target="_blank" rel="noopener noreferrer">注册并获取 API Key</a>
    </CardContent></Card><p role="status">{loadStatus}</p>
    {providers && <><Card><CardHeader><CardTitle>招呼预览样本（不保存、不投递）</CardTitle></CardHeader><CardContent className="space-y-3">
      <p>预览使用下方当前简历、原有提示词/质量规则和手动岗位样本。提交前会确认资料发送；不会打开 BOSS、点击沟通或计入投递。</p>
      {(['resume', 'prompt', 'reference', 'keyword', 'title', 'company', 'jd'] as const).map(key => <label className="block" key={key}>
        {{ resume: '当前简历（已从本地加载，可临时编辑）', prompt: '当前自定义提示词（保持原规则，不会自动保存）', reference: '语气参考', keyword: '关键词', title: '岗位名称', company: '公司样本', jd: '岗位描述样本' }[key]}
        <textarea className="w-full rounded border bg-background p-2" rows={key === 'resume' || key === 'jd' ? 5 : 2} value={sample[key]} onChange={e => setSample(s => ({ ...s, [key]: e.target.value }))} />
      </label>)}
    </CardContent></Card><div className="grid lg:grid-cols-2 gap-4"><Channel name="primary" label="主" initial={providers.primary} sample={sample} /><Channel name="fallback" label="备用" initial={providers.fallback} sample={sample} /></div></>}
    <a className="underline" href="/env-config">返回原环境配置页</a>
  </main>
}