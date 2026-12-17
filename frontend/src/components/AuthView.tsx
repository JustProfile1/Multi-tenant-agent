import { FormEvent, useState } from 'react'
import { Bot, LoaderCircle, LogIn, Sparkles, UserPlus } from 'lucide-react'
import { api } from '../api'

type AuthViewProps = {
  onAuthenticated: () => Promise<void>
}

export function AuthView({ onAuthenticated }: AuthViewProps) {
  const [mode, setMode] = useState<'login' | 'register'>('login')
  const [tenantId, setTenantId] = useState(window.localStorage.getItem('agentdesk.tenant_id') ?? 'local')
  const [username, setUsername] = useState(window.localStorage.getItem('agentdesk.username') ?? '')
  const [password, setPassword] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const handleSubmit = async (event: FormEvent) => {
    event.preventDefault()
    setError(null)
    const cleanTenant = tenantId.trim() || 'local'
    const cleanUser = username.trim()
    if (!cleanUser || !password) {
      setError('请输入用户名和密码')
      return
    }
    setSubmitting(true)
    try {
      if (mode === 'register') {
        await api.register({ username: cleanUser, password }, cleanTenant)
      } else {
        await api.login({ username: cleanUser, password }, cleanTenant)
      }
      await onAuthenticated()
    } catch (err) {
      setError(err instanceof Error ? err.message : '认证失败，请检查凭据')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className="auth-page">
      <div className="auth-brand">
        <span className="brand-mark">
          <Bot size={16} />
        </span>
        <span>
          Agent<span className="brand-light">Workbench</span>
        </span>
        <span className="version">ENTERPRISE v1.0</span>
      </div>

      <section className="auth-card">
        <div className="auth-icon">
          <Sparkles size={20} />
        </div>
        <h2>{mode === 'login' ? '登录企业多租户工作台' : '创建租户工作台账户'}</h2>
        <p className="auth-subtitle">
          JWT + BCrypt 严格租户隔离边界 · Tenant → Workspace → Session 三级权限与独立账务
        </p>

        {error && <div className="auth-error">{error}</div>}

        <form className="auth-form" onSubmit={handleSubmit}>
          <label>
            组织 / 租户标识（Tenant ID）
            <input
              type="text"
              value={tenantId}
              onChange={(e) => setTenantId(e.target.value)}
              placeholder="local"
              autoComplete="organization"
              required
            />
            <small>
              本地开发可填 <code>local</code> 或自定义组织 ID（如 <code>acme-corp</code>），不同租户数据物理与逻辑完全隔离。
            </small>
          </label>

          <label>
            用户名
            <input
              type="text"
              value={username}
              onChange={(e) => setUsername(e.target.value)}
              placeholder="3-80 位字母、数字、._-"
              autoComplete="username"
              required
            />
          </label>

          <label>
            密码
            <input
              type="password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              placeholder="至少 8 位字符"
              autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
              required
            />
          </label>

          <button className="auth-submit" type="submit" disabled={submitting}>
            {submitting ? (
              <LoaderCircle size={14} className="spin" />
            ) : mode === 'login' ? (
              <LogIn size={14} />
            ) : (
              <UserPlus size={14} />
            )}
            <span>{mode === 'login' ? '安全登录' : '注册并进入工作台'}</span>
          </button>
        </form>

        <button
          type="button"
          className="auth-switch"
          onClick={() => {
            setError(null)
            setMode(mode === 'login' ? 'register' : 'login')
          }}
        >
          {mode === 'login' ? '还没有账户？立即注册' : '已有账户？返回登录'}
        </button>
      </section>

      <p className="auth-page-note">
        Java Control Plane (Spring Security JWT) · Python Execution Plane (LangGraph + LiteLLM + SSE)
      </p>
    </div>
  )
}
