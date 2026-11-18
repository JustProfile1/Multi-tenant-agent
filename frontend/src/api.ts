const API = import.meta.env.VITE_API_URL ?? 'http://localhost:8080/api/v1'

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const token = window.localStorage.getItem('agentdesk.access_token')
  const tenantId = window.localStorage.getItem('agentdesk.tenant_id') ?? 'local'
  const response = await fetch(`${API}${path}`, {
    ...init,
    headers: { 'Content-Type': 'application/json', 'X-Tenant-Id': tenantId, ...(token ? { Authorization: `Bearer ${token}` } : {}), ...init?.headers },
  })
  if (!response.ok) {
    if (response.status === 401) window.dispatchEvent(new CustomEvent('agentdesk:unauthorized'))
    const body = await response.json().catch(() => ({}))
    throw new Error(body.detail ?? body.message ?? body.error ?? `请求失败 (${response.status})`)
  }
  return response.json() as Promise<T>
}

export type Workspace = { id: string; name: string; created_at: string; archived?: boolean }
export type Session = { id: string; workspace_id: string; title: string; created_at: string; archived?: boolean; draft?: boolean }
export type ChatMessage = { id: number; role: 'user' | 'assistant' | 'tool'; content: string; created_at: string; tool_call_id?: string }
export type Provider = { id: string; label: string; models: string[]; default_model: string; configured: boolean }
export type FileItem = { name: string; path: string; type: 'file' | 'directory'; size?: number }
export type Approval = { id: string; tool: string; arguments: Record<string, unknown> }
export type RunEvent = { id: number; type: string; title: string; detail: string; status: 'running' | 'completed' | 'failed' | 'waiting' | 'cancelled'; created_at: string }
export type RunUsage = { input_tokens: number; output_tokens: number; total_tokens: number; precise: boolean; provider_request_ids?: string[] }
export type RunBilling = { status: 'RESERVED' | 'SETTLED' | 'RELEASED' | 'RECONCILING' | 'UNRESERVED'; reserved?: number; actual_cost?: number; input_tokens?: number; output_tokens?: number; available_balance?: number; reserved_balance?: number }
export type RunResult = { run_id: string; status: string; message?: string | null; approval?: Approval | null; events?: RunEvent[]; usage?: RunUsage; billing?: RunBilling; session_id?: string; workspace_id?: string; session?: Session }
export type UsageDay = { usage_day: string; input_tokens: number; output_tokens: number; total_tokens: number; cost: number }
export type AccountUsage = { available_balance: number; reserved_balance: number; currency: string; simulated_topup: boolean; total_input_tokens: number; total_output_tokens: number; total_cost: number; pending_reconciliation: number; daily: UsageDay[]; recent: Array<Record<string, unknown>> }
export type Skill = { id: string; slug: string; name: string; description: string; instructions: string; source: 'builtin' | 'custom'; installed: boolean; created_at?: string; updated_at?: string }
export type AuthUser = { username: string; tenant_id: string; roles?: string }

export const api = {
  workspaces: () => request<Workspace[]>('/workspaces'),
  archivedWorkspaces: () => request<Workspace[]>('/workspaces?archived=true'),
  createWorkspace: (name: string) => request<Workspace>('/workspaces', { method: 'POST', body: JSON.stringify({ name }) }),
  sessions: (workspaceId: string) => request<Session[]>(`/workspaces/${workspaceId}/sessions`),
  archivedSessions: (workspaceId: string) => request<Session[]>(`/workspaces/${workspaceId}/sessions?archived=true`),
  archiveWorkspace: (workspaceId: string, archived: boolean) => request<Workspace>(`/workspaces/${workspaceId}/archive`, { method: 'POST', body: JSON.stringify({ archived }) }),
  archiveSession: (sessionId: string, archived: boolean) => request<Session>(`/sessions/${sessionId}/archive`, { method: 'POST', body: JSON.stringify({ archived }) }),
  messages: (sessionId: string) => request<ChatMessage[]>(`/sessions/${sessionId}/messages`),
  models: async () => (await request<{ providers: Provider[] }>('/models')).providers,
  run: (sessionId: string, body: object) => request<RunResult>(`/sessions/${sessionId}/runs`, { method: 'POST', body: JSON.stringify(body) }),
  runInWorkspace: (workspaceId: string, body: object) => request<RunResult>(`/workspaces/${workspaceId}/runs`, { method: 'POST', body: JSON.stringify(body) }),
  runStatus: (runId: string) => request<RunResult>(`/runs/${runId}`),
  approve: (runId: string, approvalId: string, approved: boolean) => request<RunResult>(`/runs/${runId}/approvals/${approvalId}`, { method: 'POST', body: JSON.stringify({ approved }) }),
  files: (workspaceId: string, path: string) => request<FileItem[]>(`/workspaces/${workspaceId}/files?path=${encodeURIComponent(path)}`),
  file: (workspaceId: string, path: string) => request<{ path: string; content: string }>(`/workspaces/${workspaceId}/file?path=${encodeURIComponent(path)}`),
  skills: () => request<Skill[]>('/skills'),
  installSkill: (slug: string) => request<Skill>(`/skills/${encodeURIComponent(slug)}/install`, { method: 'POST' }),
  createSkill: (body: { name: string; slug?: string; description: string; instructions: string }) => request<Skill>('/skills', { method: 'POST', body: JSON.stringify(body) }),
  usage: () => request<AccountUsage>('/account/usage'),
  topUp: (amountFen: number) => request<{ id: string; amount_fen: number; status: string }>('/account/topups', { method: 'POST', headers: { 'Idempotency-Key': `topup-${Date.now()}-${Math.random().toString(36).slice(2)}` }, body: JSON.stringify({ amount_fen: amountFen }) }),
  register: async (body: { username: string; password: string }, tenantId = 'local') => { const result = await request<{ access_token: string; tenant_id: string }>('/auth/register', { method: 'POST', body: JSON.stringify(body), headers: { 'X-Tenant-Id': tenantId, Authorization: '' } }); window.localStorage.setItem('agentdesk.access_token', result.access_token); window.localStorage.setItem('agentdesk.tenant_id', result.tenant_id); window.localStorage.setItem('agentdesk.username', body.username); return result },
  login: async (body: { username: string; password: string }, tenantId = 'local') => { const result = await request<{ access_token: string; tenant_id: string }>('/auth/login', { method: 'POST', body: JSON.stringify(body), headers: { 'X-Tenant-Id': tenantId, Authorization: '' } }); window.localStorage.setItem('agentdesk.access_token', result.access_token); window.localStorage.setItem('agentdesk.tenant_id', result.tenant_id); window.localStorage.setItem('agentdesk.username', body.username); return result },
  me: () => request<AuthUser>('/auth/me'),
  logout: () => { window.localStorage.removeItem('agentdesk.access_token'); window.localStorage.removeItem('agentdesk.username'); window.localStorage.removeItem('agentdesk.tenant_id') },
}
