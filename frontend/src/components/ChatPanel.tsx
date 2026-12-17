import { FormEvent, KeyboardEvent, useEffect, useRef, useState } from 'react'
import {
  ArrowUp,
  Bot,
  FolderPlus,
  Globe2,
  LoaderCircle,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Wrench,
  X,
} from 'lucide-react'
import type { ChatMessage, Provider, SessionRunState } from '../types'
import { ActivityTimeline } from './ActivityTimeline'
import { ApprovalCard } from './ApprovalCard'

type ChatPanelProps = {
  workspaceName: string | null
  sessionTitle: string | null
  isArchived: boolean
  hasWorkspace: boolean
  messages: ChatMessage[]
  runState: SessionRunState | null
  providers: Provider[]
  provider: string
  model: string
  reasoning: string
  accessMode: 'request_approval' | 'full_access'
  onProviderChange: (provider: string) => void
  onModelChange: (model: string) => void
  onReasoningChange: (reasoning: string) => void
  onAccessModeChange: (mode: 'request_approval' | 'full_access') => void
  onSend: (message: string) => Promise<void>
  onDecideApproval: (approved: boolean) => Promise<void>
  onDismissError: () => void
  onCreateFirstWorkspace: () => Promise<void>
}

const SUGGESTIONS = [
  '帮我在当前工作区生成一份项目架构 README.md',
  '联网调研 LangGraph 与 LiteLLM 多模型容错最佳实践',
  '创建一个带交互图表的 index.html 并在右侧沙箱预览',
]

export function ChatPanel({
  workspaceName,
  sessionTitle,
  isArchived,
  hasWorkspace,
  messages,
  runState,
  providers,
  provider,
  model,
  reasoning,
  accessMode,
  onProviderChange,
  onModelChange,
  onReasoningChange,
  onAccessModeChange,
  onSend,
  onDecideApproval,
  onDismissError,
  onCreateFirstWorkspace,
}: ChatPanelProps) {
  const [draft, setDraft] = useState('')
  const [sending, setSending] = useState(false)
  const [localError, setLocalError] = useState<string | null>(null)
  const scrollRef = useRef<HTMLDivElement>(null)

  const currentProvider = providers.find((p) => p.id === provider) ?? providers[0]
  const isRunBusy = runState?.status === 'running' || runState?.status === 'pending_approval'

  useEffect(() => {
    const el = scrollRef.current
    if (!el) return
    el.scrollTop = el.scrollHeight
  }, [messages.length, runState?.streamingText, runState?.events.length, runState?.approval])

  const submitMessage = async (text: string) => {
    const cleaned = text.trim()
    if (!cleaned || sending || isRunBusy || !hasWorkspace || isArchived) return
    setLocalError(null)
    setSending(true)
    setDraft('')
    try {
      await onSend(cleaned)
    } catch (err) {
      setDraft(cleaned)
      setLocalError(err instanceof Error ? err.message : '发送消息失败')
    } finally {
      setSending(false)
    }
  }

  const handleSubmit = (event: FormEvent) => {
    event.preventDefault()
    void submitMessage(draft)
  }

  const handleKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault()
      void submitMessage(draft)
    }
  }

  const errorText = localError || runState?.error || null

  return (
    <div className="chat-container">
      <div className="chat-scroll" ref={scrollRef}>
        {!hasWorkspace ? (
          <div className="welcome">
            <div className="welcome-icon">
              <Sparkles size={22} />
            </div>
            <div className="eyebrow">ENTERPRISE MULTI-TENANT WORKBENCH</div>
            <h1>欢迎使用企业级多模型 Agent 编排平台</h1>
            <p>每个项目对应独立租户工作区与上下文隔离边界，先创建一个项目工作区开始协作。</p>
            <button type="button" className="welcome-create" onClick={() => void onCreateFirstWorkspace()}>
              <FolderPlus size={15} />
              <span>创建第一个项目工作区</span>
            </button>
          </div>
        ) : messages.length === 0 && !runState ? (
          <div className="welcome">
            <div className="welcome-icon">
              <Bot size={22} />
            </div>
            <div className="eyebrow">{workspaceName ?? 'WORKSPACE'} · {sessionTitle ?? '新对话'}</div>
            <h1>向 Agent 发起多步骤任务</h1>
            <p>
              支持多模型自动容灾降级、SSE 流式实时输出、三层记忆压缩、热注册 Skills 与人工审批闭环。
            </p>
            <div className="suggestions">
              {SUGGESTIONS.map((item) => (
                <button key={item} type="button" onClick={() => void submitMessage(item)}>
                  <Globe2 size={14} />
                  <span>{item}</span>
                </button>
              ))}
            </div>
          </div>
        ) : (
          <div className="message-list">
            {messages.map((msg) =>
              msg.role === 'tool' ? (
                <div key={msg.id} className="tool-event">
                  <Wrench size={12} />
                  <strong>工具结果</strong>
                  <span>{msg.content.slice(0, 140)}</span>
                </div>
              ) : (
                <article key={msg.id} className={`message ${msg.role}`}>
                  <div className="message-avatar">
                    <Bot size={15} />
                  </div>
                  <div className="message-body">
                    <div className="message-author">
                      <span>{msg.role === 'user' ? '你' : 'Agent'}</span>
                      <time>{new Date(msg.created_at).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</time>
                    </div>
                    <div className="message-text">{msg.content}</div>
                  </div>
                </article>
              ),
            )}

            {runState && <ActivityTimeline run={runState} />}

            {runState?.streamingText && (
              <article className="message assistant streaming-message">
                <div className="message-avatar">
                  <Bot size={15} />
                </div>
                <div className="message-body">
                  <div className="message-author">
                    <span>
                      Agent
                      {runState.servedModel ? ` · ${runState.servedModel}` : ''}
                    </span>
                    <span className="typing-dots">
                      <i />
                      <i />
                      <i />
                    </span>
                  </div>
                  <div className="message-text">
                    {runState.streamingText}
                    <span className="stream-cursor" />
                  </div>
                </div>
              </article>
            )}

            {runState?.approval && (
              <ApprovalCard approval={runState.approval} onDecide={onDecideApproval} />
            )}

            {runState?.billing &&
              runState.status !== 'running' &&
              runState.status !== 'pending_approval' &&
              runState.billing.status !== 'UNRESERVED' && (
                <div className={`run-billing ${runState.billing.status.toLowerCase()}`}>
                  <strong>
                    本次计费状态：{runState.billing.status}
                    {runState.billing.served_model ? ` · ${runState.billing.served_provider}/${runState.billing.served_model}` : ''}
                  </strong>
                  <span>
                    Token：{runState.billing.input_tokens ?? 0} 输入 / {runState.billing.output_tokens ?? 0} 输出 ·
                    实扣 ¥{(runState.billing.actual_cost ?? 0).toFixed(6)} ·
                    可用余额 ¥{(runState.billing.available_balance ?? 0).toFixed(4)}
                  </span>
                </div>
              )}
          </div>
        )}
      </div>

      {errorText && (
        <div className="inline-error">
          <span>{errorText}</span>
          <button
            type="button"
            onClick={() => {
              setLocalError(null)
              onDismissError()
            }}
          >
            <X size={14} />
          </button>
        </div>
      )}

      <div className="composer-wrap">
        <form className="composer" onSubmit={handleSubmit}>
          <textarea
            value={draft}
            onChange={(e) => setDraft(e.target.value)}
            onKeyDown={handleKeyDown}
            placeholder={
              !hasWorkspace
                ? '请先创建项目工作区'
                : isArchived
                  ? '已归档会话仅支持只读查看，恢复后可继续对话'
                  : isRunBusy
                    ? '当前会话正在流式执行中（可切换至其他会话并行发起任务）...'
                    : '输入任务指令，Enter 发送，Shift + Enter 换行...'
            }
            disabled={!hasWorkspace || isArchived || isRunBusy}
            rows={2}
          />

          <div className="composer-toolbar">
            <div className="toolbar-left">
              <label className={`access-control ${accessMode === 'full_access' ? 'full' : ''}`}>
                {accessMode === 'full_access' ? <ShieldAlert size={13} /> : <ShieldCheck size={13} />}
                <select
                  value={accessMode}
                  onChange={(e) => onAccessModeChange(e.target.value as 'request_approval' | 'full_access')}
                  disabled={isRunBusy}
                >
                  <option value="request_approval">请求批准（HITL）</option>
                  <option value="full_access">完全访问</option>
                </select>
              </label>
              <span className="toolbar-divider" />
              <span className="keyboard-hint">支持多会话 SSE 并行执行</span>
            </div>

            <div className="model-send-group">
              <div className="toolbar-right">
                <div className="select-control provider-select">
                  <select
                    value={provider}
                    onChange={(e) => onProviderChange(e.target.value)}
                    disabled={isRunBusy || providers.length === 0}
                  >
                    {providers.map((p) => (
                      <option key={p.id} value={p.id}>
                        {p.label}
                        {p.configured ? '' : ' (未配置Key)'}
                      </option>
                    ))}
                  </select>
                </div>

                <div className="select-control model-select">
                  <select
                    value={model}
                    onChange={(e) => onModelChange(e.target.value)}
                    disabled={isRunBusy || !currentProvider}
                  >
                    {(currentProvider?.models ?? []).map((m) => (
                      <option key={m} value={m}>
                        {m}
                      </option>
                    ))}
                  </select>
                </div>

                <div className="select-control reasoning-select">
                  <select
                    value={reasoning}
                    onChange={(e) => onReasoningChange(e.target.value)}
                    disabled={isRunBusy}
                  >
                    <option value="off">推理: 关</option>
                    <option value="low">推理: 低</option>
                    <option value="medium">推理: 中</option>
                    <option value="high">推理: 高</option>
                  </select>
                </div>
              </div>

              <button
                type="submit"
                className="send-button"
                disabled={!draft.trim() || sending || isRunBusy || !hasWorkspace || isArchived}
                title="发送消息"
              >
                {sending || isRunBusy ? <LoaderCircle size={15} className="spin" /> : <ArrowUp size={15} />}
              </button>
            </div>
          </div>
        </form>
        <p className="composer-note">
          多租户硬隔离 · 预扣/实扣精准计量 · 瞬时故障 3 次退避重试并自动降级至备用模型
        </p>
      </div>
    </div>
  )
}
