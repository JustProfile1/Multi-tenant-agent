import { useCallback, useEffect, useRef, useState } from 'react'
import { api } from '../api'
import type {
  Approval,
  ContextStats,
  RunBilling,
  RunEvent,
  RunResult,
  Session,
  SessionRunState,
} from '../types'

type UseSessionRunsOptions = {
  onSessionMaterialized: (workspaceId: string, session: Session) => void
  onRunFinished: (sessionId: string, workspaceId: string, result: RunResult) => void
  onWorkspaceFilesChanged: (workspaceId: string) => void
  onBillingUpdated: () => void
}

function upsertEvent(list: RunEvent[], incoming: RunEvent): RunEvent[] {
  const index = list.findIndex((ev) => ev.id === incoming.id)
  if (index === -1) {
    return [...list, incoming]
  }
  const next = list.slice()
  next[index] = { ...next[index], ...incoming }
  return next
}

export function useSessionRuns({
  onSessionMaterialized,
  onRunFinished,
  onWorkspaceFilesChanged,
  onBillingUpdated,
}: UseSessionRunsOptions) {
  const [runsBySession, setRunsBySession] = useState<Record<string, SessionRunState>>({})
  const controllersRef = useRef<Record<string, AbortController>>({})

  useEffect(() => {
    return () => {
      Object.values(controllersRef.current).forEach((ctrl) => ctrl.abort())
      controllersRef.current = {}
    }
  }, [])

  const updateRun = useCallback(
    (sessionId: string, updater: (prev: SessionRunState) => SessionRunState) => {
      setRunsBySession((prev) => {
        const current = prev[sessionId]
        if (!current) return prev
        return { ...prev, [sessionId]: updater(current) }
      })
    },
    [],
  )

  const connectStream = useCallback(
    (sessionId: string, workspaceId: string, runId: string) => {
      controllersRef.current[sessionId]?.abort()
      const controller = new AbortController()
      controllersRef.current[sessionId] = controller

      let reachedTerminal = false

      void api.streamRun(
        runId,
        {
          onEvent: (eventName, payload) => {
            if (eventName === 'delta') {
              const delta = typeof payload.delta === 'string' ? payload.delta : ''
              const ttft = typeof payload.ttft_ms === 'number' ? payload.ttft_ms : null
              updateRun(sessionId, (prev) => ({
                ...prev,
                streamingText: prev.streamingText + delta,
                ttftMs: prev.ttftMs ?? ttft,
              }))
              return
            }

            if (eventName === 'fallback') {
              const from = `${payload.from_provider ?? ''}/${payload.from_model ?? ''}`
              const to = `${payload.to_provider ?? ''}/${payload.to_model ?? ''}`
              const eventItem = payload as unknown as RunEvent
              updateRun(sessionId, (prev) => ({
                ...prev,
                events: typeof eventItem.id === 'number' ? upsertEvent(prev.events, eventItem) : prev.events,
                servedProvider: typeof payload.to_provider === 'string' ? payload.to_provider : prev.servedProvider,
                servedModel: typeof payload.to_model === 'string' ? payload.to_model : prev.servedModel,
                fallbackNotice: `${from} → ${to}`,
              }))
              return
            }

            if (eventName === 'usage') {
              const ttft = typeof payload.ttft_ms === 'number' ? payload.ttft_ms : null
              updateRun(sessionId, (prev) => ({
                ...prev,
                ttftMs: prev.ttftMs ?? ttft,
                servedProvider:
                  typeof payload.served_provider === 'string' ? payload.served_provider : prev.servedProvider,
                servedModel: typeof payload.served_model === 'string' ? payload.served_model : prev.servedModel,
              }))
              return
            }

            if (eventName === 'step' || eventName === 'tool_call' || eventName === 'tool_result') {
              const eventItem = payload as unknown as RunEvent
              const contextStats = (payload.context_stats as ContextStats | undefined) ?? null
              updateRun(sessionId, (prev) => ({
                ...prev,
                events: typeof eventItem.id === 'number' ? upsertEvent(prev.events, eventItem) : prev.events,
                contextStats: contextStats ?? prev.contextStats,
              }))
              if (eventName === 'tool_result' && payload.modified_file) {
                onWorkspaceFilesChanged(workspaceId)
              }
              return
            }

            if (eventName === 'approval_required') {
              reachedTerminal = true
              const approval = (payload.approval as Approval | undefined) ?? null
              const eventItem = payload as unknown as RunEvent
              updateRun(sessionId, (prev) => ({
                ...prev,
                status: 'pending_approval',
                approval: approval ?? prev.approval,
                events: typeof eventItem.id === 'number' ? upsertEvent(prev.events, eventItem) : prev.events,
              }))
              return
            }

            if (eventName === 'done' || eventName === 'error') {
              reachedTerminal = true
              const result = payload as unknown as RunResult
              const finalStatus =
                eventName === 'error' || result.status === 'failed'
                  ? 'failed'
                  : result.status === 'cancelled'
                    ? 'cancelled'
                    : 'completed'
              updateRun(sessionId, (prev) => ({
                ...prev,
                status: finalStatus,
                streamingText: '',
                approval: null,
                events: Array.isArray(result.events) ? result.events : prev.events,
                billing: (result.billing as RunBilling | undefined) ?? prev.billing,
                ttftMs: result.ttft_ms ?? prev.ttftMs,
                servedProvider: result.served_provider ?? prev.servedProvider,
                servedModel: result.served_model ?? prev.servedModel,
                contextStats: result.context_stats ?? prev.contextStats,
                error: finalStatus === 'failed' ? result.message ?? '任务执行失败' : null,
              }))
              onRunFinished(sessionId, workspaceId, result)
              onWorkspaceFilesChanged(workspaceId)
              onBillingUpdated()
            }
          },
          onError: async (err) => {
            if (reachedTerminal) return
            // Fallback status reconciliation check if SSE socket dropped transiently
            try {
              const latest = await api.runStatus(runId)
              if (latest.status === 'completed' || latest.status === 'failed' || latest.status === 'cancelled') {
                updateRun(sessionId, (prev) => ({
                  ...prev,
                  status: latest.status as SessionRunState['status'],
                  streamingText: '',
                  events: latest.events ?? prev.events,
                  billing: latest.billing ?? prev.billing,
                  approval: latest.approval ?? null,
                  error: latest.status === 'failed' ? latest.message ?? err.message : null,
                }))
                onRunFinished(sessionId, workspaceId, latest)
                onBillingUpdated()
                return
              }
            } catch {
              // Report stream error directly
            }
            updateRun(sessionId, (prev) => ({
              ...prev,
              status: 'failed',
              streamingText: '',
              error: err.message,
            }))
          },
          onClose: () => {
            delete controllersRef.current[sessionId]
          },
        },
        controller.signal,
      )
    },
    [onBillingUpdated, onRunFinished, onWorkspaceFilesChanged, updateRun],
  )

  const startRun = useCallback(
    async (params: {
      workspaceId: string
      sessionId: string
      isDraft: boolean
      message: string
      provider: string
      model: string
      reasoning: string
      accessMode: string
    }): Promise<string> => {
      const idempotencyKey = `run-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
      const payload = {
        session_id: params.sessionId,
        message: params.message,
        provider: params.provider,
        model: params.model,
        reasoning: params.reasoning,
        access_mode: params.accessMode,
        idempotency_key: idempotencyKey,
      }
      const response = params.isDraft
        ? await api.runInWorkspace(params.workspaceId, payload)
        : await api.run(params.sessionId, payload)

      const realSessionId = response.session_id ?? params.sessionId
      if (params.isDraft && response.session) {
        onSessionMaterialized(params.workspaceId, response.session)
      }

      const initialState: SessionRunState = {
        runId: response.run_id,
        workspaceId: params.workspaceId,
        sessionId: realSessionId,
        status: (response.status as SessionRunState['status']) || 'running',
        events: response.events ?? [],
        streamingText: '',
        ttftMs: response.ttft_ms ?? null,
        requestedProvider: params.provider,
        requestedModel: params.model,
        servedProvider: response.served_provider ?? params.provider,
        servedModel: response.served_model ?? params.model,
        fallbackNotice: null,
        contextStats: response.context_stats ?? null,
        approval: response.approval ?? null,
        billing: response.billing ?? null,
        error: null,
      }

      setRunsBySession((prev) => ({ ...prev, [realSessionId]: initialState }))
      onBillingUpdated()

      if (response.status === 'running') {
        connectStream(realSessionId, params.workspaceId, response.run_id)
      } else if (response.status === 'completed' || response.status === 'failed' || response.status === 'cancelled') {
        onRunFinished(realSessionId, params.workspaceId, response)
        onWorkspaceFilesChanged(params.workspaceId)
      }
      return realSessionId
    },
    [connectStream, onBillingUpdated, onRunFinished, onSessionMaterialized, onWorkspaceFilesChanged],
  )

  const decideApproval = useCallback(
    async (sessionId: string, approved: boolean) => {
      const current = runsBySession[sessionId]
      if (!current || !current.approval) return
      const approvalId = current.approval.id
      updateRun(sessionId, (prev) => ({ ...prev, approval: null, status: 'running', error: null }))
      try {
        const result = await api.approve(current.runId, approvalId, approved)
        updateRun(sessionId, (prev) => ({
          ...prev,
          status: (result.status as SessionRunState['status']) || 'running',
          events: result.events ?? prev.events,
          approval: result.approval ?? null,
          billing: result.billing ?? prev.billing,
        }))
        if (approved) {
          onWorkspaceFilesChanged(current.workspaceId)
        }
        if (result.status === 'running') {
          connectStream(sessionId, current.workspaceId, current.runId)
        } else if (result.status === 'completed' || result.status === 'failed' || result.status === 'cancelled') {
          onRunFinished(sessionId, current.workspaceId, result)
          onWorkspaceFilesChanged(current.workspaceId)
          onBillingUpdated()
        }
      } catch (err) {
        updateRun(sessionId, (prev) => ({
          ...prev,
          status: 'failed',
          error: err instanceof Error ? err.message : String(err),
        }))
      }
    },
    [connectStream, onBillingUpdated, onRunFinished, onWorkspaceFilesChanged, runsBySession, updateRun],
  )

  const dismissRunError = useCallback(
    (sessionId: string) => {
      updateRun(sessionId, (prev) => ({ ...prev, error: null }))
    },
    [updateRun],
  )

  return {
    runsBySession,
    startRun,
    decideApproval,
    dismissRunError,
  }
}
