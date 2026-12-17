import type {
  AccountUsage,
  AuthUser,
  ChatMessage,
  FileItem,
  Provider,
  RunResult,
  Session,
  Skill,
  SseHandlers,
  Workspace,
} from './types'

const API = import.meta.env.VITE_API_URL ?? 'http://localhost:8080/api/v1'

function authHeaders(extra?: HeadersInit): Record<string, string> {
  const token = window.localStorage.getItem('agentdesk.access_token')
  const tenantId = window.localStorage.getItem('agentdesk.tenant_id') ?? 'local'
  const base: Record<string, string> = {
    'Content-Type': 'application/json',
    'X-Tenant-Id': tenantId,
  }
  if (token) {
    base.Authorization = `Bearer ${token}`
  }
  if (extra) {
    const entries = extra instanceof Headers ? Array.from(extra.entries()) : Array.isArray(extra) ? extra : Object.entries(extra)
    for (const [k, v] of entries) {
      if (v === '') {
        delete base[k]
      } else {
        base[k] = v
      }
    }
  }
  return base
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`${API}${path}`, {
    ...init,
    headers: authHeaders(init?.headers),
  })
  if (!response.ok) {
    if (response.status === 401) {
      window.dispatchEvent(new CustomEvent('agentdesk:unauthorized'))
    }
    const body = await response.json().catch(() => ({}))
    throw new Error(body.detail ?? body.message ?? body.error ?? `请求失败 (${response.status})`)
  }
  if (response.status === 204) {
    return undefined as T
  }
  return response.json() as Promise<T>
}

/**
 * Streams real Server-Sent Events using fetch + ReadableStream so JWT Authorization
 * and X-Tenant-Id headers are transmitted securely on every connection.
 */
async function streamRun(runId: string, handlers: SseHandlers, signal?: AbortSignal): Promise<void> {
  const headers = authHeaders({ Accept: 'text/event-stream' })
  delete headers['Content-Type']

  try {
    const response = await fetch(`${API}/runs/${encodeURIComponent(runId)}/stream`, {
      method: 'GET',
      headers,
      signal,
    })
    if (!response.ok || !response.body) {
      if (response.status === 401) {
        window.dispatchEvent(new CustomEvent('agentdesk:unauthorized'))
      }
      const body = await response.json().catch(() => ({}))
      throw new Error(body.detail ?? body.message ?? `SSE 流连接失败 (${response.status})`)
    }

    const reader = response.body.getReader()
    const decoder = new TextDecoder('utf-8')
    let buffer = ''

    const flushBlock = (rawBlock: string) => {
      let eventName = 'message'
      const dataLines: string[] = []
      for (const rawLine of rawBlock.split(/\r?\n/)) {
        if (!rawLine || rawLine.startsWith(':')) continue
        if (rawLine.startsWith('event:')) {
          eventName = rawLine.slice(6).trim()
        } else if (rawLine.startsWith('data:')) {
          const val = rawLine.slice(5)
          dataLines.push(val.startsWith(' ') ? val.slice(1) : val)
        }
      }
      if (dataLines.length === 0) return
      const joined = dataLines.join('\n')
      try {
        const parsed = JSON.parse(joined) as Record<string, unknown>
        handlers.onEvent(eventName, parsed)
      } catch {
        handlers.onEvent(eventName, { raw: joined })
      }
    }

    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const blocks = buffer.split(/\r?\n\r?\n/)
      buffer = blocks.pop() ?? ''
      for (const block of blocks) {
        if (block.trim()) flushBlock(block)
      }
    }

    buffer += decoder.decode()
    if (buffer.trim()) {
      flushBlock(buffer)
    }
    handlers.onClose?.()
  } catch (error) {
    if (error instanceof DOMException && error.name === 'AbortError') {
      handlers.onClose?.()
      return
    }
    handlers.onError?.(error instanceof Error ? error : new Error(String(error)))
  }
}

export const api = {
  workspaces: () => request<Workspace[]>('/workspaces'),
  archivedWorkspaces: () => request<Workspace[]>('/workspaces?archived=true'),
  createWorkspace: (name: string) =>
    request<Workspace>('/workspaces', { method: 'POST', body: JSON.stringify({ name }) }),
  sessions: (workspaceId: string) => request<Session[]>(`/workspaces/${workspaceId}/sessions`),
  archivedSessions: (workspaceId: string) =>
    request<Session[]>(`/workspaces/${workspaceId}/sessions?archived=true`),
  archiveWorkspace: (workspaceId: string, archived: boolean) =>
    request<Workspace>(`/workspaces/${workspaceId}/archive`, {
      method: 'POST',
      body: JSON.stringify({ archived }),
    }),
  archiveSession: (sessionId: string, archived: boolean) =>
    request<Session>(`/sessions/${sessionId}/archive`, {
      method: 'POST',
      body: JSON.stringify({ archived }),
    }),
  messages: (sessionId: string) => request<ChatMessage[]>(`/sessions/${sessionId}/messages`),
  models: async () => (await request<{ providers: Provider[] }>('/models')).providers,
  run: (sessionId: string, body: Record<string, unknown>) =>
    request<RunResult>(`/sessions/${sessionId}/runs`, { method: 'POST', body: JSON.stringify(body) }),
  runInWorkspace: (workspaceId: string, body: Record<string, unknown>) =>
    request<RunResult>(`/workspaces/${workspaceId}/runs`, { method: 'POST', body: JSON.stringify(body) }),
  runStatus: (runId: string) => request<RunResult>(`/runs/${runId}`),
  streamRun,
  approve: (runId: string, approvalId: string, approved: boolean) =>
    request<RunResult>(`/runs/${runId}/approvals/${approvalId}`, {
      method: 'POST',
      body: JSON.stringify({ approved }),
    }),
  files: (workspaceId: string, path: string) =>
    request<FileItem[]>(`/workspaces/${workspaceId}/files?path=${encodeURIComponent(path)}`),
  file: (workspaceId: string, path: string) =>
    request<{ path: string; content: string }>(
      `/workspaces/${workspaceId}/file?path=${encodeURIComponent(path)}`,
    ),
  skills: () => request<Skill[]>('/skills'),
  installSkill: (slug: string) =>
    request<Skill>(`/skills/${encodeURIComponent(slug)}/install`, { method: 'POST' }),
  createSkill: (body: {
    name: string
    slug?: string
    description: string
    instructions: string
    parameters_schema?: Record<string, unknown> | null
    requires_approval?: boolean
    enabled?: boolean
  }) => request<Skill>('/skills', { method: 'POST', body: JSON.stringify(body) }),
  updateSkill: (
    idOrSlug: string,
    body: {
      name?: string
      description?: string
      instructions?: string
      parameters_schema?: Record<string, unknown> | null
      requires_approval?: boolean
      enabled?: boolean
    },
  ) => request<Skill>(`/skills/${encodeURIComponent(idOrSlug)}`, { method: 'PUT', body: JSON.stringify(body) }),
  toggleSkill: (idOrSlug: string, enabled: boolean) =>
    request<Skill>(`/skills/${encodeURIComponent(idOrSlug)}/toggle`, {
      method: 'PATCH',
      body: JSON.stringify({ enabled }),
    }),
  deleteSkill: (idOrSlug: string) =>
    request<void>(`/skills/${encodeURIComponent(idOrSlug)}`, { method: 'DELETE' }),
  usage: () => request<AccountUsage>('/account/usage'),
  topUp: (amountFen: number) =>
    request<{ id: string; amount_fen: number; status: string }>('/account/topups', {
      method: 'POST',
      headers: { 'Idempotency-Key': `topup-${Date.now()}-${Math.random().toString(36).slice(2)}` },
      body: JSON.stringify({ amount_fen: amountFen }),
    }),
  register: async (body: { username: string; password: string }, tenantId = 'local') => {
    const result = await request<{ access_token: string; tenant_id: string }>('/auth/register', {
      method: 'POST',
      body: JSON.stringify(body),
      headers: { 'X-Tenant-Id': tenantId, Authorization: '' },
    })
    window.localStorage.setItem('agentdesk.access_token', result.access_token)
    window.localStorage.setItem('agentdesk.tenant_id', result.tenant_id)
    window.localStorage.setItem('agentdesk.username', body.username)
    return result
  },
  login: async (body: { username: string; password: string }, tenantId = 'local') => {
    const result = await request<{ access_token: string; tenant_id: string }>('/auth/login', {
      method: 'POST',
      body: JSON.stringify(body),
      headers: { 'X-Tenant-Id': tenantId, Authorization: '' },
    })
    window.localStorage.setItem('agentdesk.access_token', result.access_token)
    window.localStorage.setItem('agentdesk.tenant_id', result.tenant_id)
    window.localStorage.setItem('agentdesk.username', body.username)
    return result
  },
  me: () => request<AuthUser>('/auth/me'),
  logout: () => {
    window.localStorage.removeItem('agentdesk.access_token')
    window.localStorage.removeItem('agentdesk.username')
    window.localStorage.removeItem('agentdesk.tenant_id')
  },
}
