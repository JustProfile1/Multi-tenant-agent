export type Workspace = {
  id: string
  name: string
  created_at: string
  archived?: boolean
}

export type Session = {
  id: string
  workspace_id: string
  title: string
  created_at: string
  archived?: boolean
  draft?: boolean
}

export type ChatMessage = {
  id: number
  role: 'user' | 'assistant' | 'tool'
  content: string
  created_at: string
  tool_call_id?: string
}

export type Provider = {
  id: string
  label: string
  models: string[]
  default_model: string
  configured: boolean
}

export type FileItem = {
  name: string
  path: string
  type: 'file' | 'directory'
  size?: number | null
}

export type Approval = {
  id: string
  tool: string
  arguments: Record<string, unknown>
}

export type RunEvent = {
  id: number
  type: string
  title: string
  detail: string
  status: 'running' | 'completed' | 'failed' | 'waiting' | 'cancelled'
  created_at: string
  from_provider?: string
  from_model?: string
  to_provider?: string
  to_model?: string
  tool?: string
  modified_file?: boolean
}

export type ContextStats = {
  raw_tokens: number
  compressed_tokens: number
  saved_ratio: number
  compressed: boolean
  cache_hit: boolean
}

export type RunUsage = {
  input_tokens: number
  output_tokens: number
  total_tokens: number
  precise: boolean
  served_provider?: string
  served_model?: string
  provider_request_ids?: string[]
}

export type RunBilling = {
  status: 'RESERVED' | 'SETTLED' | 'RELEASED' | 'RECONCILING' | 'UNRESERVED'
  reserved?: number
  actual_cost?: number
  input_tokens?: number
  output_tokens?: number
  available_balance?: number
  reserved_balance?: number
  served_provider?: string
  served_model?: string
}

export type RunResult = {
  run_id: string
  status: 'running' | 'pending_approval' | 'completed' | 'failed' | 'cancelled' | string
  message?: string | null
  provider?: string
  model?: string
  served_provider?: string
  served_model?: string
  fallback_count?: number
  ttft_ms?: number | null
  context_stats?: ContextStats | null
  approval?: Approval | null
  events?: RunEvent[]
  usage?: RunUsage
  billing?: RunBilling
  session_id?: string
  workspace_id?: string
  session?: Session
}

export type SessionRunState = {
  runId: string
  workspaceId: string
  sessionId: string
  status: 'running' | 'pending_approval' | 'completed' | 'failed' | 'cancelled'
  events: RunEvent[]
  streamingText: string
  ttftMs: number | null
  requestedProvider?: string
  requestedModel?: string
  servedProvider?: string
  servedModel?: string
  fallbackNotice: string | null
  contextStats: ContextStats | null
  approval: Approval | null
  billing: RunBilling | null
  error: string | null
}

export type UsageDay = {
  usage_day: string
  input_tokens: number
  output_tokens: number
  total_tokens: number
  cost: number
  cost_cny?: number
  run_count?: number
}

export type ModelUsageStat = {
  provider: string
  model: string
  input_tokens: number
  output_tokens: number
  total_tokens: number
  cost: number
  cost_cny?: number
  run_count: number
}

export type RecentUsageRecord = {
  run_id?: string
  created_at: string
  provider: string
  model: string
  input_tokens: number
  output_tokens: number
  total_tokens: number
  cost: number
  cost_cny?: number
  status: string
}

export type LedgerEntry = {
  id: string
  entry_type: string
  reservation_id?: string
  available_delta_cny: number
  reserved_delta_cny: number
  amount_cny: number
  details: string
  created_at: string
}

export type AccountUsage = {
  available_balance: number
  reserved_balance: number
  total_balance?: number
  currency: string
  simulated_topup: boolean
  total_input_tokens: number
  total_output_tokens: number
  total_tokens?: number
  total_cost: number
  pending_reconciliation: number
  daily: UsageDay[]
  by_model?: ModelUsageStat[]
  recent: RecentUsageRecord[]
  ledger?: LedgerEntry[]
}

export type Skill = {
  id: string
  slug: string
  name: string
  description: string
  instructions: string
  parameters_schema?: Record<string, unknown> | string | null
  requires_approval?: boolean
  enabled?: boolean
  source: 'builtin' | 'custom'
  installed: boolean
  created_at?: string
  updated_at?: string
}

export type AuthUser = {
  user_id?: string
  username: string
  tenant_id: string
  roles?: string
}

export type SseHandlers = {
  onEvent: (eventName: string, data: Record<string, unknown>) => void
  onError?: (error: Error) => void
  onClose?: () => void
}
