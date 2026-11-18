import { FormEvent, KeyboardEvent, memo, useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import {
  Archive, ArchiveRestore, ArrowLeft, BookOpen, Bot, Check, ChevronDown, ChevronLeft, ChevronRight, Download, File, FileCode2,
  Folder, FolderPlus, Globe2, LoaderCircle, MessageSquarePlus, PanelRightClose, PanelRightOpen,
  LogIn, LogOut, Plus, PlusCircle, Save, ShieldAlert, Sparkles, UserRound, Wallet, X,
} from 'lucide-react'
import { api, AccountUsage, Approval, AuthUser, ChatMessage, FileItem, Provider, RunBilling, RunEvent, Session, Skill, Workspace } from './api'

type ModelControlsProps = {
  providers: Provider[]
  provider: string
  model: string
  reasoning: string
  disabled: boolean
  onProviderChange: (value: string) => void
  onModelChange: (value: string) => void
  onReasoningChange: (value: string) => void
}

const ModelControls = memo(function ModelControls({ providers, provider, model, reasoning, disabled,
  onProviderChange, onModelChange, onReasoningChange }: ModelControlsProps) {
  const selectedProvider = providers.find((item) => item.id === provider)
  return <div className="toolbar-right"><label className="select-control provider-select"><select value={provider} disabled={disabled} onChange={(event) => onProviderChange(event.target.value)}>{providers.map((item) => <option value={item.id} key={item.id}>{item.label}{item.configured ? '' : ' · 未配置'}</option>)}</select><ChevronDown size={13} /></label><label className="select-control model-select"><select value={model} disabled={disabled} onChange={(event) => onModelChange(event.target.value)}>{selectedProvider?.models.map((item) => <option key={item} value={item}>{item}</option>)}</select><ChevronDown size={13} /></label><label className="select-control reasoning-select"><select value={reasoning} disabled={disabled} onChange={(event) => onReasoningChange(event.target.value)}><option value="off">推理关闭</option><option value="low">推理·低</option><option value="medium">推理·中</option><option value="high">推理·高</option></select><ChevronDown size={13} /></label></div>
})

const HTML_PREVIEW_CSP = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; media-src data: blob:; connect-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'"

function isHtmlPreview(path: string) {
  return /\.html?$/i.test(path)
}

function htmlPreviewDocument(content: string) {
  const policy = `<meta http-equiv="Content-Security-Policy" content="${HTML_PREVIEW_CSP}">`
  const headTag = /<head\b[^>]*>/i
  if (headTag.test(content)) return content.replace(headTag, (head) => `${head}${policy}`)
  const htmlTag = /<html\b[^>]*>/i
  if (htmlTag.test(content)) return content.replace(htmlTag, (html) => `${html}<head>${policy}</head>`)
  return `<!doctype html><html><head>${policy}</head><body>${content}</body></html>`
}

function UsageDialog({ usage, loading, onClose, onTopUp }: {
  usage: AccountUsage | null; loading: boolean; onClose: () => void; onTopUp: (amountFen: number) => void
}) {
  const [customAmount, setCustomAmount] = useState('')
  const days = (usage?.daily ?? []).slice().reverse().slice(-14)
  const maxTokens = Math.max(1, ...days.map((item) => item.total_tokens))
  const inputTotal = usage?.total_input_tokens ?? 0
  const outputTotal = usage?.total_output_tokens ?? 0
  const customTopUpFen = Math.round(Number(customAmount) * 100)
  const customAmountValid = Number.isFinite(customTopUpFen) && customTopUpFen >= 1 && customTopUpFen <= 1_000_000
  const submitCustomTopUp = () => {
    if (!customAmountValid) return
    onTopUp(customTopUpFen)
    setCustomAmount('')
  }
  return <div className="usage-overlay" role="dialog" aria-modal="true" aria-label="账户余额与 Token 用量"><section className="usage-dialog"><header className="usage-header"><div><span className="usage-eyebrow">账户用量</span><h2><Wallet size={20} />余额与 Token 消耗</h2></div><button className="icon-button" onClick={onClose} title="关闭"><X size={17} /></button></header><div className="usage-summary"><article><span>可用余额</span><strong>¥{(usage?.available_balance ?? 0).toFixed(2)}</strong></article><article><span>冻结预扣</span><strong>¥{(usage?.reserved_balance ?? 0).toFixed(2)}</strong></article><article><span>累计费用</span><strong>¥{(usage?.total_cost ?? 0).toFixed(4)}</strong></article></div><div className="usage-section"><div className="usage-section-title"><div><strong>近 14 天 Token 消耗</strong><span>按实际输入和输出 token 统计</span></div>{loading && <LoaderCircle size={15} className="spin" />}</div><div className="usage-chart">{days.length ? days.map((day) => { const totalHeight = Math.max(3, Math.round(day.total_tokens / maxTokens * 102)); const inputHeight = day.total_tokens ? Math.round(totalHeight * day.input_tokens / day.total_tokens) : 0; const outputHeight = totalHeight - inputHeight; return <div className="usage-day" key={String(day.usage_day)} title={`${String(day.usage_day)} · 输入 ${day.input_tokens.toLocaleString()} · 输出 ${day.output_tokens.toLocaleString()} Token`}><div className="usage-bar-stack" style={{ height: 106 }}><i className="usage-bar-output" style={{ height: outputHeight }} /><i className="usage-bar-input" style={{ height: inputHeight }} /></div><span>{String(day.usage_day).slice(5)}</span></div> }) : <div className="usage-empty">{loading ? '正在读取用量…' : '暂时还没有已结算的 Token 用量'}</div>}</div><div className="usage-legend"><span><i className="usage-bar-input" />输入 Token</span><span><i className="usage-bar-output" />输出 Token</span></div><div className="usage-totals"><span>输入 <b>{inputTotal.toLocaleString()}</b></span><span>输出 <b>{outputTotal.toLocaleString()}</b></span><span>合计 <b>{(inputTotal + outputTotal).toLocaleString()}</b></span></div></div><div className="topup-section"><div><strong>充值金额</strong><span>{usage?.simulated_topup ? '开发模式模拟充值，不会产生真实支付' : '生产环境需接入真实支付，模拟充值当前关闭'}</span></div><div className="topup-options">{[[1000, '¥10'], [5000, '¥50'], [10000, '¥100']].map(([fen, label]) => <button key={fen} onClick={() => onTopUp(Number(fen))} disabled={loading || !usage?.simulated_topup}>{label}</button>)}<input aria-label="自定义充值金额" value={customAmount} onChange={(event) => setCustomAmount(event.target.value)} placeholder="¥金额" inputMode="decimal" min="0.01" max="10000" step="0.01" disabled={loading || !usage?.simulated_topup} /><button onClick={submitCustomTopUp} disabled={loading || !usage?.simulated_topup || !customAmountValid}>充值</button></div></div>{(usage?.pending_reconciliation ?? 0) > 0 && <p className="usage-warning">有 {usage?.pending_reconciliation} 笔请求待核对，预扣余额会暂时保留。</p>}</section></div>
}

function App() {
  const [workspaces, setWorkspaces] = useState<Workspace[]>([])
  const [archivedWorkspaces, setArchivedWorkspaces] = useState<Workspace[]>([])
  const [workspace, setWorkspace] = useState<Workspace | null>(null)
  const [sessions, setSessions] = useState<Session[]>([])
  const [sessionsByWorkspace, setSessionsByWorkspace] = useState<Record<string, Session[]>>({})
  const [archivedSessionsByWorkspace, setArchivedSessionsByWorkspace] = useState<Record<string, Session[]>>({})
  const [expandedWorkspaces, setExpandedWorkspaces] = useState<Set<string>>(new Set())
  const [showArchived, setShowArchived] = useState(false)
  const [session, setSession] = useState<Session | null>(null)
  const [messages, setMessages] = useState<ChatMessage[]>([])
  const [runEvents, setRunEvents] = useState<RunEvent[]>([])
  const [providers, setProviders] = useState<Provider[]>([])
  const [provider, setProvider] = useState('')
  const [model, setModel] = useState('')
  const [reasoning, setReasoning] = useState('medium')
  const [accessMode, setAccessMode] = useState<'request_approval' | 'full_access'>('request_approval')
  const [prompt, setPrompt] = useState('')
  const [loading, setLoading] = useState(false)
  const [progress, setProgress] = useState('')
  const [activityExpanded, setActivityExpanded] = useState(true)
  const [error, setError] = useState('')
  const [rightOpen, setRightOpen] = useState(() => window.innerWidth > 760)
  const [rightTab, setRightTab] = useState<'files' | 'preview'>('files')
  const [folderPath, setFolderPath] = useState('')
  const [files, setFiles] = useState<FileItem[]>([])
  const [preview, setPreview] = useState<{ path: string; content: string } | null>(null)
  const [pending, setPending] = useState<{ runId: string; approval: Approval } | null>(null)
  const [runBilling, setRunBilling] = useState<RunBilling | null>(null)
  const [showSkills, setShowSkills] = useState(false)
  const [skills, setSkills] = useState<Skill[]>([])
  const [skillLoading, setSkillLoading] = useState(false)
  const [skillError, setSkillError] = useState('')
  const [skillForm, setSkillForm] = useState({ name: '', slug: '', description: '', instructions: '' })
  const [authOpen, setAuthOpen] = useState(false)
  const [authMode, setAuthMode] = useState<'login' | 'register'>('login')
  const [authUser, setAuthUser] = useState<AuthUser | null>(() => {
    if (!window.localStorage.getItem('agentdesk.access_token')) return null
    const username = window.localStorage.getItem('agentdesk.username')
    const tenant_id = window.localStorage.getItem('agentdesk.tenant_id') ?? 'local'
    return username ? { username, tenant_id } : null
  })
  const [authReady, setAuthReady] = useState(false)
  const [authForm, setAuthForm] = useState({ tenant: window.localStorage.getItem('agentdesk.tenant_id') ?? 'local', username: '', password: '' })
  const [authError, setAuthError] = useState('')
  const [accountUsage, setAccountUsage] = useState<AccountUsage | null>(null)
  const [accountOpen, setAccountOpen] = useState(false)
  const [accountLoading, setAccountLoading] = useState(false)
  const scrollRef = useRef<HTMLDivElement>(null)
  const followLatestRef = useRef(true)

  const handleChatScroll = useCallback(() => {
    const element = scrollRef.current
    if (element) followLatestRef.current = element.scrollHeight - element.scrollTop - element.clientHeight < 96
  }, [])

  const onProviderChange = useCallback((value: string) => {
    const selected = providers.find((item) => item.id === value)
    setProvider(value)
    setModel(selected?.default_model ?? selected?.models[0] ?? '')
  }, [providers])
  const onModelChange = useCallback((value: string) => setModel(value), [])
  const onReasoningChange = useCallback((value: string) => setReasoning(value), [])
  const loadMessages = useCallback(async (target: Session) => {
    if (target.draft) { setMessages([]); return }
    try { setMessages(await api.messages(target.id)) } catch (cause) { setError((cause as Error).message) }
  }, [])
  const loadFiles = useCallback(async (target: Workspace, path: string) => {
    try { setFiles(await api.files(target.id, path)) } catch (cause) { setError((cause as Error).message) }
  }, [])
  const loadSkills = useCallback(async () => {
    setSkillLoading(true); setSkillError('')
    try { setSkills(await api.skills()) } catch (cause) { setSkillError((cause as Error).message) }
    finally { setSkillLoading(false) }
  }, [])
  const loadUsage = useCallback(async () => {
    if (!authUser) { setAccountUsage(null); return }
    setAccountLoading(true)
    try { setAccountUsage(await api.usage()) }
    catch (cause) { setError((cause as Error).message) }
    finally { setAccountLoading(false) }
  }, [authUser])

  useEffect(() => {
    const handleUnauthorized = () => { setAuthError('登录已失效，请重新登录'); setAuthOpen(true) }
    window.addEventListener('agentdesk:unauthorized', handleUnauthorized)
    return () => window.removeEventListener('agentdesk:unauthorized', handleUnauthorized)
  }, [])

  useEffect(() => {
    const token = window.localStorage.getItem('agentdesk.access_token')
    if (token) {
      api.me().then(setAuthUser).catch(() => { api.logout(); setAuthUser(null) }).finally(() => setAuthReady(true))
    } else setAuthReady(true)
  }, [])

  useEffect(() => {
    if (!authReady || !authUser) return
    void loadUsage()
    api.models().then((items) => {
      setProviders(items)
      const first = items.find((item) => item.configured) ?? items[0]
      if (first) { setProvider(first.id); setModel(first.default_model) }
    }).catch((cause) => setError((cause as Error).message))
    Promise.all([api.workspaces(), api.archivedWorkspaces()]).then(async ([items, archivedItems]) => {
      setWorkspaces(items)
      setArchivedWorkspaces(archivedItems)
      setExpandedWorkspaces(new Set(items.map((item) => item.id)))
      if (items.length > 0) setWorkspace(items[0])
      const projectSessions = await Promise.all([...items, ...archivedItems].map(async (item) => [item.id, await api.sessions(item.id)] as const))
      const archivedProjectSessions = await Promise.all([...items, ...archivedItems].map(async (item) => [item.id, await api.archivedSessions(item.id)] as const))
      setSessionsByWorkspace(Object.fromEntries(projectSessions))
      setArchivedSessionsByWorkspace(Object.fromEntries(archivedProjectSessions))
    }).catch((cause) => setError((cause as Error).message))
  }, [authReady, authUser, loadUsage])

  useEffect(() => {
    setRunEvents([])
    followLatestRef.current = true
    if (!authUser || !workspace) { setSessions([]); setSession(null); setMessages([]); setFiles([]); return }
    setSession((current) => current?.workspace_id === workspace.id ? current : null)
    setMessages([])
    setPreview(null); setFolderPath('')
    Promise.all([api.sessions(workspace.id), api.archivedSessions(workspace.id)]).then(async ([items, archivedItems]) => {
      setSessions(items)
      setSessionsByWorkspace((current) => ({ ...current, [workspace.id]: items }))
      setArchivedSessionsByWorkspace((current) => ({ ...current, [workspace.id]: archivedItems }))
      setSession((current) => current?.workspace_id === workspace.id && (current.draft || items.some((item) => item.id === current.id) || archivedItems.some((item) => item.id === current.id))
        ? current : items[0] ?? null)
    }).catch((cause) => setError((cause as Error).message))
    loadFiles(workspace, '')
  }, [authUser, workspace, loadFiles])

  useEffect(() => {
    if (session) { setPending(null); void loadMessages(session) }
  }, [session, loadMessages])

  useLayoutEffect(() => {
    const element = scrollRef.current
    if (element && followLatestRef.current) element.scrollTop = element.scrollHeight
  }, [messages, runEvents, loading, pending, error])

  const createWorkspace = async () => {
    const name = window.prompt('项目名称')?.trim()
    if (!name) return
    try {
      const created = await api.createWorkspace(name)
      setWorkspaces((current) => [created, ...current])
      setSessionsByWorkspace((current) => ({ ...current, [created.id]: [] }))
      setExpandedWorkspaces((current) => new Set(current).add(created.id))
      setWorkspace(created); setSessions([]); setSession(null)
    } catch (cause) { setError((cause as Error).message) }
  }

  const submitAuth = async (event: FormEvent) => {
    event.preventDefault(); setAuthError('')
    if (authForm.password.length < 8) { setAuthError('密码至少需要 8 位'); return }
    try {
      const result = authMode === 'login'
        ? await api.login({ username: authForm.username.trim(), password: authForm.password }, authForm.tenant.trim() || 'local')
        : await api.register({ username: authForm.username.trim(), password: authForm.password }, authForm.tenant.trim() || 'local')
      setAuthUser({ username: authForm.username.trim(), tenant_id: result.tenant_id })
      setAuthReady(true)
      setAuthOpen(false); setAuthForm((current) => ({ ...current, password: '' }))
    } catch (cause) { setAuthError((cause as Error).message) }
  }

  const logout = () => { api.logout(); setAuthUser(null); setWorkspace(null); setSession(null); setMessages([]); setAuthForm((current) => ({ ...current, tenant: 'local', password: '' })); setAuthOpen(false) }

  const authFormPanel = <section className="auth-card"><div className="auth-icon"><LogIn size={22} /></div><h2>{authMode === 'login' ? '登录工作台' : '创建账户'}</h2><p className="auth-subtitle">租户是组织或团队的数据隔离边界。本地开发填写 <code>local</code> 即可。</p>{authError && <div className="auth-error">{authError}</div>}<form onSubmit={submitAuth} className="auth-form"><label>组织 / 租户标识<input value={authForm.tenant} onChange={(event) => setAuthForm({ ...authForm, tenant: event.target.value })} placeholder="local" required /><small>同一租户内共享授权的项目；不同租户相互隔离。</small></label><label>用户名<input value={authForm.username} onChange={(event) => setAuthForm({ ...authForm, username: event.target.value })} placeholder="alice" required /></label><label>密码<input type="password" minLength={8} value={authForm.password} onChange={(event) => setAuthForm({ ...authForm, password: event.target.value })} placeholder="至少 8 位" required /><small>密码长度需要 8–200 位。</small></label><button className="auth-submit" type="submit"><LogIn size={15} />{authMode === 'login' ? '登录' : '注册并登录'}</button></form><button className="auth-switch" onClick={() => { setAuthError(''); setAuthMode((mode) => mode === 'login' ? 'register' : 'login') }}>{authMode === 'login' ? '还没有账户？创建一个' : '已有账户？返回登录'}</button></section>

  if (!authReady || !authUser) return <div className="auth-page"><div className="auth-brand"><div className="brand-mark"><Sparkles size={17} /></div><span>agent<span className="brand-light">desk</span></span><span className="version">WORKSPACE</span></div>{!authReady ? <div className="auth-loading"><LoaderCircle size={18} className="spin" />正在检查登录状态…</div> : authFormPanel}<p className="auth-page-note">登录后才能访问项目、会话、Skill 和长期记忆。</p></div>

  const installSkill = async (skill: Skill) => {
    setSkillLoading(true); setSkillError('')
    try { const installed = await api.installSkill(skill.slug); setSkills((current) => current.map((item) => item.slug === skill.slug ? installed : item)) }
    catch (cause) { setSkillError((cause as Error).message) }
    finally { setSkillLoading(false) }
  }

  const createSkill = async (event: FormEvent) => {
    event.preventDefault(); setSkillLoading(true); setSkillError('')
    try {
      const created = await api.createSkill(skillForm)
      setSkills((current) => [created, ...current.filter((item) => item.slug !== created.slug)])
      setSkillForm({ name: '', slug: '', description: '', instructions: '' })
    } catch (cause) { setSkillError((cause as Error).message) }
    finally { setSkillLoading(false) }
  }

  const createSession = async () => {
    if (!workspace) return
    createSessionFor(workspace)
  }

  const createSessionFor = async (project: Workspace) => {
    if (project.archived) return
    const draft: Session = {
      id: `draft:${project.id}:${crypto.randomUUID()}`,
      workspace_id: project.id,
      title: '新对话',
      created_at: new Date().toISOString(),
      draft: true,
    }
    setExpandedWorkspaces((current) => new Set(current).add(project.id))
    setWorkspace(project); setSessions(project.id === workspace?.id ? sessions : (sessionsByWorkspace[project.id] ?? []))
    followLatestRef.current = true
    setSession(draft); setMessages([]); setRunEvents([]); setPrompt(''); setPending(null); setError('')
  }

  const archiveProject = async (project: Workspace, archived: boolean) => {
    try {
      const updated = await api.archiveWorkspace(project.id, archived)
      setWorkspaces((current) => archived
        ? current.filter((item) => item.id !== project.id)
        : [updated, ...current.filter((item) => item.id !== project.id)])
      setArchivedWorkspaces((current) => archived
        ? [updated, ...current.filter((item) => item.id !== project.id)]
        : current.filter((item) => item.id !== project.id))
      if (archived && workspace?.id === project.id) {
        const next = workspaces.find((item) => item.id !== project.id) ?? null
        setWorkspace(next); setSession(null); setMessages([]); setPending(null)
      }
    } catch (cause) { setError((cause as Error).message) }
  }

  const archiveConversation = async (item: Session, archived: boolean) => {
    if (item.draft) return
    try {
      const updated = await api.archiveSession(item.id, archived)
      setSessionsByWorkspace((current) => ({
        ...current,
        [item.workspace_id]: archived
          ? (current[item.workspace_id] ?? []).filter((entry) => entry.id !== item.id)
          : [updated, ...(current[item.workspace_id] ?? [])],
      }))
      setArchivedSessionsByWorkspace((current) => ({
        ...current,
        [item.workspace_id]: archived
          ? [updated, ...(current[item.workspace_id] ?? []).filter((entry) => entry.id !== item.id)]
          : (current[item.workspace_id] ?? []).filter((entry) => entry.id !== item.id),
      }))
      if (session?.id === item.id) {
        if (archived) {
          const next = (sessionsByWorkspace[item.workspace_id] ?? []).find((entry) => entry.id !== item.id) ?? null
          setSession(next); setMessages([]); setPending(null)
        } else {
          setSession(updated); setPending(null)
        }
      }
    } catch (cause) { setError((cause as Error).message) }
  }

  const toggleProject = (projectId: string) => setExpandedWorkspaces((current) => {
    const next = new Set(current)
    if (next.has(projectId)) next.delete(projectId)
    else next.add(projectId)
    return next
  })

  const send = async (event?: FormEvent) => {
    event?.preventDefault()
    const text = prompt.trim()
    if (!text || !workspace || loading || pending) return
    followLatestRef.current = true
    setPrompt(''); setError(''); setLoading(true); setProgress('Agent 已收到请求，正在处理中…'); setRunBilling(null)
    setRunEvents([{ id: -1, type: 'step', title: '任务已接收', detail: `正在准备 ${provider} · ${model}`, status: 'running', created_at: new Date().toISOString() }]); setActivityExpanded(true)
    const optimisticUser: ChatMessage = {
      id: -Date.now(), role: 'user', content: text, created_at: new Date().toISOString(),
    }
    setMessages((current) => [...current, optimisticUser])
    try {
      const body = { message: text, provider, model, reasoning, access_mode: accessMode,
        idempotency_key: crypto.randomUUID(),
        ...(session && !session.draft ? { session_id: session.id } : {}) }
      const result = session && !session.draft
        ? await api.run(session.id, body)
        : await api.runInWorkspace(workspace.id, body)
      setRunBilling(result.billing ?? { status: 'RESERVED' })
      const activeSession = session && !session.draft ? session : result.session
      if (!activeSession) throw new Error('Agent API did not return the created conversation')
      if (!session || session.draft) {
        setSessions((current) => [activeSession, ...current.filter((item) => item.id !== activeSession.id)])
        setSessionsByWorkspace((current) => ({
          ...current,
          [activeSession.workspace_id]: [activeSession, ...(current[activeSession.workspace_id] ?? []).filter((item) => item.id !== activeSession.id)],
        }))
        setSession(activeSession)
      }
      if (result.approval) {
        setPending({ runId: result.run_id, approval: result.approval })
      }
      setRunEvents(result.events ?? [])
      let finalResult = result
      while (finalResult.status === 'running') {
        await new Promise((resolve) => window.setTimeout(resolve, 900))
        finalResult = await api.runStatus(result.run_id)
        if (finalResult.billing) setRunBilling(finalResult.billing)
        setRunEvents(finalResult.events ?? [])
        const activeStep = finalResult.events?.slice().reverse().find((item) => item.status === 'running')
        if (activeStep) setProgress(activeStep.detail || activeStep.title)
        if (finalResult.approval) {
          setPending({ runId: result.run_id, approval: finalResult.approval })
          break
        }
      }
      await loadMessages(activeSession)
      if (finalResult.status === 'failed' && finalResult.message) setError(finalResult.message)
      if (finalResult.status === 'completed') await loadFiles(workspace, '')
      await loadUsage()
    } catch (cause) {
      setError((cause as Error).message)
      setRunEvents((current) => current.map((item) => item.id === -1
        ? { ...item, title: '请求失败', detail: (cause as Error).message, status: 'failed' }
        : item))
    }
    finally { setLoading(false); setProgress('') }
  }

  const decide = async (approved: boolean) => {
    if (!pending || !session) return
    setLoading(true); setError(''); setProgress(approved ? '正在继续执行…' : '正在记录拒绝…')
    try {
      const result = await api.approve(pending.runId, pending.approval.id, approved)
      if (result.billing) setRunBilling(result.billing)
      setPending(result.approval ? { runId: result.run_id, approval: result.approval } : null)
      setRunEvents(result.events ?? [])
      await loadMessages(session)
      if (result.status === 'failed' && result.message) setError(result.message)
      if (result.status === 'completed' && workspace) await loadFiles(workspace, '')
      if (result.status === 'completed' || result.status === 'failed') await loadUsage()
    } catch (cause) { setError((cause as Error).message) }
    finally { setLoading(false); setProgress('') }
  }

  const onEditorKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); void send() }
  }

  const openFile = async (file: FileItem) => {
    if (!workspace || file.type !== 'file') return
    try {
      const content = await api.file(workspace.id, file.path)
      setPreview(content); setRightTab('preview')
    } catch (cause) { setError((cause as Error).message) }
  }

  const parentFolder = () => setFolderPath(folderPath.split('/').slice(0, -1).join('/'))
  const topUp = async (amountFen: number) => {
    setAccountLoading(true)
    try { await api.topUp(amountFen); setAccountUsage(await api.usage()) }
    catch (cause) { setError((cause as Error).message) }
    finally { setAccountLoading(false) }
  }

  const renderProject = (project: Workspace, archived: boolean) => {
    const projectSessions = archived
      ? [...(sessionsByWorkspace[project.id] ?? []), ...(archivedSessionsByWorkspace[project.id] ?? [])]
      : showArchived
        ? [...(sessionsByWorkspace[project.id] ?? (project.id === workspace?.id ? sessions : [])), ...(archivedSessionsByWorkspace[project.id] ?? [])]
      : (sessionsByWorkspace[project.id] ?? (project.id === workspace?.id ? sessions : []))
    const expanded = expandedWorkspaces.has(project.id)
    return <div className="project-group" key={`${archived ? 'archived-' : ''}${project.id}`}>
      <div className={`project-row ${project.id === workspace?.id ? 'current-project' : ''} ${archived ? 'archived-project' : ''}`}>
        <button className="project-toggle" aria-label={expanded ? '收起项目' : '展开项目'} onClick={() => toggleProject(project.id)}><ChevronDown size={14} className={expanded ? '' : 'collapsed'} /></button>
        <button className="project-select" onClick={() => { setWorkspace(project); setSession(null); setMessages([]) }}><Folder size={16} /><span>{project.name}</span></button>
        {!archived && <button className="project-add" title="在项目中新建对话" onClick={() => void createSessionFor(project)}><Plus size={15} /></button>}
        <button className="project-archive" title={archived ? '恢复项目' : '归档项目'} onClick={() => void archiveProject(project, !archived)}>{archived ? <ArchiveRestore size={14} /> : <Archive size={14} />}</button>
      </div>
      {expanded && <div className="project-sessions">{projectSessions.length ? projectSessions.map((item) => <div className="session-entry" key={item.id}>
        <button className={`session-item ${item.id === session?.id ? 'selected' : ''} ${item.archived ? 'archived-session' : ''}`} onClick={() => { setWorkspace(project); setSession(item) }}><MessageSquarePlus size={13} /><span>{item.title}</span></button>
        {!item.draft && <button className="session-archive" title={item.archived ? '恢复对话' : '归档对话'} onClick={() => void archiveConversation(item, !item.archived)}>{item.archived ? <ArchiveRestore size={13} /> : <Archive size={13} />}</button>}
      </div>) : <span className="empty-project">暂无对话</span>}</div>}
    </div>
  }

  return <div className="app-shell">
    {accountOpen && <UsageDialog usage={accountUsage} loading={accountLoading} onClose={() => setAccountOpen(false)} onTopUp={topUp} />}
    <aside className="sidebar">
      <div className="brand"><div className="brand-mark"><Sparkles size={17} /></div><span>agent<span className="brand-light">desk</span></span><span className="version">PREVIEW</span></div>
      <div className="side-section"><div className="section-label">快捷操作</div>
        <button className="side-action" onClick={() => void createSession()} disabled={!workspace || !!workspace.archived}><MessageSquarePlus size={16} />新建对话</button>
        <button className="side-action" onClick={() => void createWorkspace()}><FolderPlus size={16} />新建项目</button>
      </div>
      <div className="project-section"><div className="section-label row-label"><span>项目</span><button title="新建项目文件夹" onClick={() => void createWorkspace()}><Plus size={15} /></button></div>
        <div className="project-list">{workspaces.map((project) => renderProject(project, false))}
          {(archivedWorkspaces.length > 0 || showArchived) && <div className="archived-divider"><button onClick={() => setShowArchived((value) => !value)}>{showArchived ? '隐藏已归档' : '显示已归档'}<ChevronDown size={13} className={showArchived ? '' : 'collapsed'} /></button></div>}
          {showArchived && archivedWorkspaces.map((project) => renderProject(project, true))}
        </div>
      </div>
      <div className="sidebar-bottom"><div className="avatar-small">U</div><div className="user-info"><strong>本地用户</strong><span>开发工作区</span></div><button className="icon-button" title="设置"><ChevronDown size={15} /></button></div>
    </aside>

    <main className="main-panel">
      <header className="topbar"><div className="breadcrumb"><span>{workspace?.name ?? '选择项目'}</span>{session && <><ChevronRight size={14} /><strong>{session.title}</strong></>}</div><div className="top-actions"><button className="usage-entry" onClick={() => { setAccountOpen(true); void loadUsage() }} disabled={!authUser}><Wallet size={14} />{accountUsage ? `¥${accountUsage.available_balance.toFixed(2)}` : '用量与余额'}</button><button className="skills-entry" onClick={() => { setShowSkills(true); void loadSkills() }}><BookOpen size={15} />Skills</button><button className="auth-entry" onClick={() => { setAuthError(''); setAuthOpen(true) }}>{authUser ? <><UserRound size={14} />{authUser.username}</> : <><LogIn size={14} />登录</>}</button><span className="connection"><i />本地运行</span><button className="icon-button" title={rightOpen ? '收起预览面板' : '打开预览面板'} onClick={() => setRightOpen((open) => !open)}>{rightOpen ? <PanelRightClose size={17} /> : <PanelRightOpen size={17} />}</button></div></header>
      <section className="chat-scroll" ref={scrollRef} onScroll={handleChatScroll}>
        {messages.length === 0 && <div className="welcome"><div className="welcome-icon"><Bot size={25} /></div><div className="eyebrow">{workspace?.name ?? 'Agent 工作台'}</div><h1>{!workspace ? '先创建一个项目' : !session ? '在项目里新建对话' : '接下来要做什么？'}</h1><p>{!workspace ? '项目会作为独立文件夹保存，你可以在项目里创建多个对话。' : !session ? '这个项目还没有对话。新建对话后，消息和上下文会独立保存。' : '我可以搜索资料、分析项目文件，并在需要时请求你批准修改。'}</p>{!workspace ? <button className="welcome-create" onClick={() => void createWorkspace()}><FolderPlus size={16} />新建项目</button> : !session ? <button className="welcome-create" onClick={() => void createSession()}><MessageSquarePlus size={16} />新建对话</button> : <div className="suggestions"><button onClick={() => setPrompt('先查看当前项目里有哪些文件，并告诉我项目结构。')}><Folder size={16} /><span>了解项目文件</span><ChevronRight size={14} /></button><button onClick={() => setPrompt('帮我搜索适合这个项目的技术方案，并附上来源。')}><Globe2 size={16} /><span>搜索技术资料</span><ChevronRight size={14} /></button></div>}</div>}
        <div className="message-list">{messages.map((message) => message.role === 'tool' ? <div key={message.id} className="tool-event"><Check size={13} />工具已执行 <span>{message.content.length > 220 ? `${message.content.slice(0, 220)}…` : message.content}</span></div> : <article key={message.id} className={`message ${message.role}`}><div className="message-avatar">{message.role === 'user' ? <UserRound size={15} /> : <Sparkles size={15} />}</div><div className="message-body"><div className="message-author">{message.role === 'user' ? '你' : 'Agent'}<time>{new Date(message.created_at).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</time></div><div className="message-text">{message.content}</div></div></article>)}</div>
        {pending && <div className="approval-card"><div className="approval-heading"><div className="approval-icon"><ShieldAlert size={18} /></div><div><strong>需要你的批准</strong><span>Agent 请求执行一个文件或记忆写入操作</span></div></div><div className="approval-tool">{pending.approval.tool}<pre>{JSON.stringify(pending.approval.arguments, null, 2)}</pre></div><div className="approval-buttons"><button className="button-subtle" onClick={() => void decide(false)} disabled={loading}><X size={15} />拒绝</button><button className="button-primary" onClick={() => void decide(true)} disabled={loading}><Check size={15} />批准并继续</button></div></div>}
        {runEvents.length > 0 && <div className="activity-panel">
          <button className="activity-toggle" onClick={() => setActivityExpanded((open) => !open)} aria-expanded={activityExpanded}>
            <span><Sparkles size={14} />执行步骤</span><span>{runEvents.filter((item) => item.status === 'completed').length} 项 <ChevronDown size={13} className={activityExpanded ? '' : 'collapsed'} /></span>
          </button>
          {activityExpanded && <ol className="activity-list">{runEvents.map((item) => <li key={item.id} className={`activity-item ${item.status} ${item.type === 'retry' ? 'retry' : ''}`}>
            <span className="activity-marker">{item.status === 'running' ? <LoaderCircle size={13} className="spin" /> : item.status === 'failed' ? <X size={13} /> : item.status === 'waiting' ? <ShieldAlert size={13} /> : <Check size={13} />}</span>
            <div><strong>{item.title}{item.status === 'running' && <span className="typing-dots" aria-label="处理中"><i /><i /><i /></span>}</strong>{item.detail && <span className="activity-detail">{item.detail}</span>}</div>
          </li>)}</ol>}
        </div>}
        {runBilling && <div className={`run-billing ${runBilling.status.toLowerCase()}`}><strong>{({ RESERVED: '余额已预扣', SETTLED: '已按实际用量结算', RELEASED: '请求失败或取消，预扣已回滚', RECONCILING: '用量待核对，预扣暂时保留', UNRESERVED: '本次未产生账务记录' } as const)[runBilling.status]}</strong><span>{runBilling.status === 'SETTLED' ? `本次 ¥${(runBilling.actual_cost ?? 0).toFixed(4)} · 输入 ${(runBilling.input_tokens ?? 0).toLocaleString()} / 输出 ${(runBilling.output_tokens ?? 0).toLocaleString()} Token` : runBilling.status === 'RESERVED' ? `本次预扣 ¥${(runBilling.reserved ?? 0).toFixed(4)}；结束后按实际 Token 用量结算。` : runBilling.status === 'RELEASED' ? '冻结的余额已经完整退回。' : runBilling.status === 'RECONCILING' ? '确认供应商用量后才会结算或释放。' : ''}</span></div>}
        {loading && <div className="agent-status"><div className="message-avatar"><Sparkles size={15} /></div><div><div className="message-author">Agent<time>执行中</time></div><div className="message-text">{progress || '正在处理…'}<span className="typing-dots" aria-label="处理中"><i /><i /><i /></span></div></div><LoaderCircle className="spin status-spinner" size={15} /></div>}
        {error && <div className="inline-error"><span>{error}</span><button onClick={() => setError('')}><X size={14} /></button></div>}
      </section>
      <div className="composer-wrap"><form className={`composer ${loading ? 'is-running' : ''}`} onSubmit={send}>
        <textarea value={prompt} onChange={(event) => setPrompt(event.target.value)} onKeyDown={onEditorKeyDown} placeholder={workspace?.archived ? '请先恢复项目才能继续对话' : session?.archived ? '已归档对话无法继续发送' : session ? '向 Agent 描述任务…' : workspace ? '先新建对话，发送后才会创建' : '先创建项目'} rows={2} disabled={!session || !!workspace?.archived || !!pending || !!session?.archived} />
        <div className="composer-toolbar">
          <div className="toolbar-left"><label className={`access-control ${accessMode === 'full_access' ? 'full' : ''}`}><ShieldAlert size={14} /><select value={accessMode} onChange={(event) => setAccessMode(event.target.value as typeof accessMode)}><option value="request_approval">请求批准</option><option value="full_access">完全访问</option></select><ChevronDown size={13} /></label><span className="toolbar-divider" /><span className="keyboard-hint">Enter 发送 · Shift + Enter 换行</span></div>
          <div className="model-send-group"><ModelControls providers={providers} provider={provider} model={model} reasoning={reasoning} disabled={loading || !!pending} onProviderChange={onProviderChange} onModelChange={onModelChange} onReasoningChange={onReasoningChange} /><button className="send-button" type="submit" disabled={!prompt.trim() || !provider || !model || loading || !!pending || !!workspace?.archived || !!session?.archived} aria-label="发送"><ChevronRight size={19} /></button></div>
        </div>
      </form><div className="composer-note">Agent 生成的内容可能不准确。文件操作受工作区权限与审批模式控制。</div></div>
    </main>

    {rightOpen && <aside className="inspector"><div className="inspector-top"><div className="inspector-tabs"><button className={rightTab === 'files' ? 'active' : ''} onClick={() => setRightTab('files')}><Folder size={15} />文件</button><button className={rightTab === 'preview' ? 'active' : ''} onClick={() => setRightTab('preview')}><FileCode2 size={15} />预览{preview && <i className="tab-dot" />}</button></div><button className="icon-button" onClick={() => setRightOpen(false)} title="关闭"><X size={16} /></button></div>
      {rightTab === 'files' ? <div className="file-browser"><div className="file-path"><button disabled={!folderPath} onClick={parentFolder}><ChevronLeft size={14} /></button><span>{workspace?.name ?? '项目'}{folderPath ? ` / ${folderPath}` : ''}</span></div>{files.length ? files.map((file) => <button key={file.path} className="file-row" onClick={() => file.type === 'directory' ? (setFolderPath(file.path), void loadFiles(workspace!, file.path)) : void openFile(file)}><span className={`file-icon ${file.type}`}>{file.type === 'directory' ? <Folder size={15} /> : <File size={15} />}</span><span>{file.name}</span>{file.type === 'directory' && <ChevronRight size={13} />}</button>) : <div className="empty-files"><Folder size={23} /><strong>{workspace ? '项目文件夹还是空的' : '先创建一个项目'}</strong><span>Agent 创建或修改的文件会显示在这里。</span></div>}</div> : <div className="preview-pane">{preview ? <><div className="preview-title"><FileCode2 size={15} /><span>{preview.path}</span></div>{isHtmlPreview(preview.path) ? <iframe className="html-preview-frame" title={`HTML 预览：${preview.path}`} sandbox="allow-scripts" referrerPolicy="no-referrer" srcDoc={htmlPreviewDocument(preview.content)} /> : <pre className="preview-content">{preview.content}</pre>}</> : <div className="empty-files"><FileCode2 size={22} /><strong>选择一个文件预览</strong><span>在文件页点击文本文件以查看内容。</span></div>}</div>}
      <div className="inspector-footer"><span className="workspace-path"><Folder size={13} />{workspace?.id.slice(0, 8) ?? 'project'}</span><span>项目隔离</span></div>
    </aside>}
    {showSkills && <div className="skill-overlay" role="dialog" aria-modal="true" aria-label="Skill 管理"><section className="skill-center"><header className="skill-header"><div><button className="skill-back" onClick={() => setShowSkills(false)}><ArrowLeft size={16} />返回工作台</button><h2><BookOpen size={21} />Skills</h2><p>安装常用能力，或创建适合你团队工作流的自定义 Skill。</p></div><button className="icon-button" onClick={() => setShowSkills(false)}><X size={17} /></button></header><div className="skill-body"><div className="skill-main"><div className="skill-section-heading"><div><strong>Skill 库</strong><span>可安装的经典工作流</span></div><button className="skill-create-toggle" onClick={() => document.getElementById('skill-create-name')?.focus()}><PlusCircle size={15} />创建 Skill</button></div>{skillError && <div className="skill-error">{skillError}<button onClick={() => setSkillError('')}><X size={13} /></button></div>}{skillLoading && <div className="skill-loading"><LoaderCircle size={15} className="spin" />正在同步 Skill…</div>}<div className="skill-grid">{skills.map((skill) => <article className="skill-card" key={skill.slug}><div className="skill-card-icon"><Sparkles size={17} /></div><div className="skill-card-content"><div className="skill-card-title"><strong>{skill.name}</strong><span className={`skill-source ${skill.source}`}>{skill.source === 'builtin' ? '经典' : '自定义'}</span></div><p>{skill.description}</p><code>{skill.slug}</code></div>{skill.installed ? <span className="skill-installed">已安装</span> : <button className="skill-install" onClick={() => void installSkill(skill)} disabled={skillLoading}><Download size={14} />安装</button>}</article>)}</div></div><aside className="skill-create-pane"><div className="skill-section-heading"><div><strong>创建 Skill</strong><span>保存为当前租户的工作流规范</span></div></div><form onSubmit={createSkill}><label>名称<input id="skill-create-name" value={skillForm.name} onChange={(event) => setSkillForm({ ...skillForm, name: event.target.value })} placeholder="例如：发布检查" required /></label><label>标识（可选）<input value={skillForm.slug} onChange={(event) => setSkillForm({ ...skillForm, slug: event.target.value })} placeholder="release-check" /></label><label>简介<input value={skillForm.description} onChange={(event) => setSkillForm({ ...skillForm, description: event.target.value })} placeholder="这个 Skill 解决什么问题" /></label><label>指令内容<textarea value={skillForm.instructions} onChange={(event) => setSkillForm({ ...skillForm, instructions: event.target.value })} placeholder="写清目标、步骤、约束和验收方式…" rows={9} required /></label><button className="skill-save" type="submit" disabled={skillLoading}><Save size={15} />保存 Skill</button></form></aside></div></section></div>}
    {authOpen && <div className="auth-overlay" role="dialog" aria-modal="true" aria-label="用户登录"><section className="auth-card"><button className="icon-button auth-close" onClick={() => setAuthOpen(false)}><X size={17} /></button>{authUser ? <><div className="auth-icon"><UserRound size={22} /></div><h2>当前账户</h2><p className="auth-subtitle">{authUser.username} · 租户 {authUser.tenant_id}</p><button className="auth-submit" onClick={logout}><LogOut size={15} />退出登录</button></> : <><div className="auth-icon"><LogIn size={22} /></div><h2>{authMode === 'login' ? '登录工作台' : '创建账户'}</h2><p className="auth-subtitle">用户信息保存在 Java 控制面的关系数据库中。</p>{authError && <div className="auth-error">{authError}</div>}<form onSubmit={submitAuth} className="auth-form"><label>租户标识<input value={authForm.tenant} onChange={(event) => setAuthForm({ ...authForm, tenant: event.target.value })} placeholder="local" required /></label><label>用户名<input value={authForm.username} onChange={(event) => setAuthForm({ ...authForm, username: event.target.value })} placeholder="alice" required /></label><label>密码<input type="password" value={authForm.password} onChange={(event) => setAuthForm({ ...authForm, password: event.target.value })} placeholder="至少 8 位" required /></label><button className="auth-submit" type="submit"><LogIn size={15} />{authMode === 'login' ? '登录' : '注册并登录'}</button></form><button className="auth-switch" onClick={() => { setAuthError(''); setAuthMode((mode) => mode === 'login' ? 'register' : 'login') }}>{authMode === 'login' ? '还没有账户？创建一个' : '已有账户？返回登录'}</button></>}</section></div>}
  </div>
}

export default App
