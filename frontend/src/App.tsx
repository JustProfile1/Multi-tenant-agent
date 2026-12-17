import { useCallback, useEffect, useMemo, useState } from 'react'
import { BookOpen, LoaderCircle, PanelRightOpen, Wallet } from 'lucide-react'
import { api } from './api'
import { AuthView } from './components/AuthView'
import { ChatPanel } from './components/ChatPanel'
import { RightWorkbench } from './components/RightWorkbench'
import { Sidebar } from './components/Sidebar'
import { SkillsModal } from './components/SkillsModal'
import { UsageModal } from './components/UsageModal'
import { useSessionRuns } from './hooks/useSessionRuns'
import type {
  AccountUsage,
  AuthUser,
  ChatMessage,
  FileItem,
  Provider,
  RunResult,
  Session,
  Skill,
  Workspace,
} from './types'

export default function App() {
  const [authChecking, setAuthChecking] = useState(true)
  const [user, setUser] = useState<AuthUser | null>(null)

  const [workspaces, setWorkspaces] = useState<Workspace[]>([])
  const [archivedWorkspaces, setArchivedWorkspaces] = useState<Workspace[]>([])
  const [sessionsByWorkspace, setSessionsByWorkspace] = useState<Record<string, Session[]>>({})
  const [archivedSessionsByWorkspace, setArchivedSessionsByWorkspace] = useState<Record<string, Session[]>>({})
  const [messagesBySession, setMessagesBySession] = useState<Record<string, ChatMessage[]>>({})

  const [activeWorkspaceId, setActiveWorkspaceId] = useState<string | null>(null)
  const [activeSessionId, setActiveSessionId] = useState<string | null>(null)

  const [providers, setProviders] = useState<Provider[]>([])
  const [provider, setProvider] = useState('openai')
  const [model, setModel] = useState('gpt-4.1-mini')
  const [reasoning, setReasoning] = useState('medium')
  const [accessMode, setAccessMode] = useState<'request_approval' | 'full_access'>('request_approval')

  const [rightOpen, setRightOpen] = useState(true)
  const [rightTab, setRightTab] = useState<'files' | 'preview'>('files')
  const [filePath, setFilePath] = useState('')
  const [files, setFiles] = useState<FileItem[]>([])
  const [filesLoading, setFilesLoading] = useState(false)
  const [preview, setPreview] = useState<{ path: string; content: string } | null>(null)

  const [usage, setUsage] = useState<AccountUsage | null>(null)
  const [usageModalOpen, setUsageModalOpen] = useState(false)
  const [usageLoading, setUsageLoading] = useState(false)

  const [skills, setSkills] = useState<Skill[]>([])
  const [skillsModalOpen, setSkillsModalOpen] = useState(false)
  const [skillsLoading, setSkillsLoading] = useState(false)

  const refreshUsage = useCallback(async () => {
    setUsageLoading(true)
    try {
      const data = await api.usage()
      setUsage(data)
    } catch {
      // Ignore transient balance fetch error
    } finally {
      setUsageLoading(false)
    }
  }, [])

  const refreshSkills = useCallback(async () => {
    setSkillsLoading(true)
    try {
      setSkills(await api.skills())
    } finally {
      setSkillsLoading(false)
    }
  }, [])

  const loadFiles = useCallback(
    async (workspaceId: string, path: string) => {
      setFilesLoading(true)
      try {
        const list = await api.files(workspaceId, path)
        setFiles(list)
        setFilePath(path)
      } catch {
        setFiles([])
      } finally {
        setFilesLoading(false)
      }
    },
    [],
  )

  const loadWorkspaceSessions = useCallback(async (workspaceId: string) => {
    const [active, archived] = await Promise.all([
      api.sessions(workspaceId).catch(() => [] as Session[]),
      api.archivedSessions(workspaceId).catch(() => [] as Session[]),
    ])
    setSessionsByWorkspace((prev) => {
      const existingDrafts = (prev[workspaceId] ?? []).filter((s) => s.draft)
      return { ...prev, [workspaceId]: [...existingDrafts, ...active] }
    })
    setArchivedSessionsByWorkspace((prev) => ({ ...prev, [workspaceId]: archived }))
    return active
  }, [])

  const loadMessages = useCallback(async (sessionId: string) => {
    if (sessionId.startsWith('draft:')) return
    try {
      const list = await api.messages(sessionId)
      setMessagesBySession((prev) => ({ ...prev, [sessionId]: list }))
    } catch {
      // Keep existing cache on transient error
    }
  }, [])

  const bootstrapWorkbench = useCallback(async () => {
    setAuthChecking(true)
    try {
      const me = await api.me()
      setUser(me)
      const [activeWs, archivedWs, catalog, usageData, skillList] = await Promise.all([
        api.workspaces(),
        api.archivedWorkspaces().catch(() => [] as Workspace[]),
        api.models().catch(() => [] as Provider[]),
        api.usage().catch(() => null),
        api.skills().catch(() => [] as Skill[]),
      ])
      setWorkspaces(activeWs)
      setArchivedWorkspaces(archivedWs)
      setProviders(catalog)
      setUsage(usageData)
      setSkills(skillList)

      if (catalog.length > 0) {
        const preferred = catalog.find((p) => p.configured) ?? catalog[0]
        setProvider(preferred.id)
        setModel(preferred.default_model)
      }

      if (activeWs.length > 0) {
        const firstWs = activeWs[0]
        setActiveWorkspaceId(firstWs.id)
        const sessList = await loadWorkspaceSessions(firstWs.id)
        if (sessList.length > 0) {
          setActiveSessionId(sessList[0].id)
          void loadMessages(sessList[0].id)
        } else {
          const draftId = `draft:${firstWs.id}`
          setSessionsByWorkspace((prev) => ({
            ...prev,
            [firstWs.id]: [
              { id: draftId, workspace_id: firstWs.id, title: '新对话', created_at: new Date().toISOString(), draft: true },
            ],
          }))
          setActiveSessionId(draftId)
        }
        void loadFiles(firstWs.id, '')
      }
    } catch {
      api.logout()
      setUser(null)
    } finally {
      setAuthChecking(false)
    }
  }, [loadFiles, loadMessages, loadWorkspaceSessions])

  useEffect(() => {
    const token = window.localStorage.getItem('agentdesk.access_token')
    if (token) {
      void bootstrapWorkbench()
    } else {
      setAuthChecking(false)
    }
  }, [bootstrapWorkbench])

  useEffect(() => {
    const onUnauth = () => {
      api.logout()
      setUser(null)
    }
    window.addEventListener('agentdesk:unauthorized', onUnauth)
    return () => window.removeEventListener('agentdesk:unauthorized', onUnauth)
  }, [])

  const handleSessionMaterialized = useCallback((workspaceId: string, materialized: Session) => {
    setSessionsByWorkspace((prev) => {
      const current = prev[workspaceId] ?? []
      const withoutDraft = current.filter((s) => !s.draft)
      const alreadyExists = withoutDraft.some((s) => s.id === materialized.id)
      return {
        ...prev,
        [workspaceId]: alreadyExists ? withoutDraft : [materialized, ...withoutDraft],
      }
    })
    setActiveSessionId((prev) => (prev && prev.startsWith(`draft:${workspaceId}`) ? materialized.id : prev))
  }, [])

  const handleRunFinished = useCallback(
    (sessionId: string, _workspaceId: string, _result: RunResult) => {
      void loadMessages(sessionId)
    },
    [loadMessages],
  )

  const handleWorkspaceFilesChanged = useCallback(
    (workspaceId: string) => {
      if (workspaceId === activeWorkspaceId) {
        void loadFiles(workspaceId, filePath)
        if (preview) {
          void api
            .file(workspaceId, preview.path)
            .then((updated) => setPreview(updated))
            .catch(() => {})
        }
      }
    },
    [activeWorkspaceId, filePath, loadFiles, preview],
  )

  const { runsBySession, startRun, decideApproval, dismissRunError } = useSessionRuns({
    onSessionMaterialized: handleSessionMaterialized,
    onRunFinished: handleRunFinished,
    onWorkspaceFilesChanged: handleWorkspaceFilesChanged,
    onBillingUpdated: () => {
      void refreshUsage()
    },
  })

  const allWorkspaces = useMemo(
    () => [...workspaces, ...archivedWorkspaces],
    [workspaces, archivedWorkspaces],
  )

  const activeWorkspace = useMemo(
    () => allWorkspaces.find((w) => w.id === activeWorkspaceId) ?? null,
    [allWorkspaces, activeWorkspaceId],
  )

  const activeSession = useMemo(() => {
    if (!activeWorkspaceId || !activeSessionId) return null
    const list = [
      ...(sessionsByWorkspace[activeWorkspaceId] ?? []),
      ...(archivedSessionsByWorkspace[activeWorkspaceId] ?? []),
    ]
    return list.find((s) => s.id === activeSessionId) ?? null
  }, [activeWorkspaceId, activeSessionId, sessionsByWorkspace, archivedSessionsByWorkspace])

  const handleSelectWorkspace = useCallback(
    async (workspaceId: string) => {
      setActiveWorkspaceId(workspaceId)
      setPreview(null)
      setRightTab('files')
      void loadFiles(workspaceId, '')
      const existing = sessionsByWorkspace[workspaceId]
      const list = existing ?? (await loadWorkspaceSessions(workspaceId))
      if (list.length > 0) {
        setActiveSessionId(list[0].id)
        void loadMessages(list[0].id)
      } else {
        const draftId = `draft:${workspaceId}`
        setSessionsByWorkspace((prev) => ({
          ...prev,
          [workspaceId]: [
            { id: draftId, workspace_id: workspaceId, title: '新对话', created_at: new Date().toISOString(), draft: true },
          ],
        }))
        setActiveSessionId(draftId)
      }
    },
    [loadFiles, loadMessages, loadWorkspaceSessions, sessionsByWorkspace],
  )

  const handleSelectSession = useCallback(
    (workspaceId: string, sessionId: string) => {
      if (workspaceId !== activeWorkspaceId) {
        setActiveWorkspaceId(workspaceId)
        setPreview(null)
        void loadFiles(workspaceId, '')
      }
      setActiveSessionId(sessionId)
      void loadMessages(sessionId)
    },
    [activeWorkspaceId, loadFiles, loadMessages],
  )

  const handleCreateWorkspace = useCallback(
    async (name: string) => {
      const created = await api.createWorkspace(name)
      setWorkspaces((prev) => [created, ...prev])
      const draftId = `draft:${created.id}`
      setSessionsByWorkspace((prev) => ({
        ...prev,
        [created.id]: [
          { id: draftId, workspace_id: created.id, title: '新对话', created_at: new Date().toISOString(), draft: true },
        ],
      }))
      setActiveWorkspaceId(created.id)
      setActiveSessionId(draftId)
      setPreview(null)
      void loadFiles(created.id, '')
    },
    [loadFiles],
  )

  const handleNewDraftSession = useCallback((workspaceId: string) => {
    const draftId = `draft:${workspaceId}:${Date.now()}`
    setSessionsByWorkspace((prev) => {
      const existing = (prev[workspaceId] ?? []).filter((s) => !s.draft)
      return {
        ...prev,
        [workspaceId]: [
          { id: draftId, workspace_id: workspaceId, title: '新对话', created_at: new Date().toISOString(), draft: true },
          ...existing,
        ],
      }
    })
    setActiveWorkspaceId(workspaceId)
    setActiveSessionId(draftId)
  }, [])

  const handleArchiveWorkspace = useCallback(
    async (workspaceId: string, archived: boolean) => {
      await api.archiveWorkspace(workspaceId, archived)
      const [activeWs, archivedWs] = await Promise.all([api.workspaces(), api.archivedWorkspaces()])
      setWorkspaces(activeWs)
      setArchivedWorkspaces(archivedWs)
      if (archived && activeWorkspaceId === workspaceId) {
        if (activeWs.length > 0) {
          void handleSelectWorkspace(activeWs[0].id)
        } else {
          setActiveWorkspaceId(null)
          setActiveSessionId(null)
        }
      }
    },
    [activeWorkspaceId, handleSelectWorkspace],
  )

  const handleArchiveSession = useCallback(
    async (workspaceId: string, sessionId: string, archived: boolean) => {
      await api.archiveSession(sessionId, archived)
      const activeList = await loadWorkspaceSessions(workspaceId)
      if (archived && activeSessionId === sessionId) {
        if (activeList.length > 0) {
          setActiveSessionId(activeList[0].id)
          void loadMessages(activeList[0].id)
        } else {
          handleNewDraftSession(workspaceId)
        }
      }
    },
    [activeSessionId, handleNewDraftSession, loadMessages, loadWorkspaceSessions],
  )

  const handleSendMessage = useCallback(
    async (message: string) => {
      if (!activeWorkspaceId || !activeSessionId) return
      const isDraft = activeSessionId.startsWith('draft:')
      // Optimistically show the user's message immediately
      const optimisticUserMsg: ChatMessage = {
        id: Date.now(),
        role: 'user',
        content: message,
        created_at: new Date().toISOString(),
      }
      if (!isDraft) {
        setMessagesBySession((prev) => ({
          ...prev,
          [activeSessionId]: [...(prev[activeSessionId] ?? []), optimisticUserMsg],
        }))
      }
      const realSessionId = await startRun({
        workspaceId: activeWorkspaceId,
        sessionId: activeSessionId,
        isDraft,
        message,
        provider,
        model,
        reasoning,
        accessMode,
      })
      if (isDraft) {
        setMessagesBySession((prev) => ({
          ...prev,
          [realSessionId]: [optimisticUserMsg],
        }))
      }
    },
    [accessMode, activeSessionId, activeWorkspaceId, model, provider, reasoning, startRun],
  )

  const handleOpenFile = useCallback(
    async (path: string) => {
      if (!activeWorkspaceId) return
      const content = await api.file(activeWorkspaceId, path)
      setPreview(content)
      setRightTab('preview')
    },
    [activeWorkspaceId],
  )

  const handleProviderChange = useCallback(
    (nextProvider: string) => {
      setProvider(nextProvider)
      const found = providers.find((p) => p.id === nextProvider)
      if (found && found.models.length > 0) {
        setModel(found.default_model || found.models[0])
      }
    },
    [providers],
  )

  const handleLogout = useCallback(() => {
    api.logout()
    setUser(null)
    setWorkspaces([])
    setArchivedWorkspaces([])
    setSessionsByWorkspace({})
    setMessagesBySession({})
    setActiveWorkspaceId(null)
    setActiveSessionId(null)
  }, [])

  if (authChecking) {
    return (
      <div className="auth-page">
        <div className="auth-loading">
          <LoaderCircle size={16} className="spin" />
          <span>正在验证安全会话...</span>
        </div>
      </div>
    )
  }

  if (!user) {
    return <AuthView onAuthenticated={bootstrapWorkbench} />
  }

  const activeRunState = activeSessionId ? runsBySession[activeSessionId] ?? null : null
  const activeMessages = activeSessionId ? messagesBySession[activeSessionId] ?? [] : []
  const isArchivedView = Boolean(activeWorkspace?.archived || activeSession?.archived)
  const enabledSkillCount = skills.filter((s) => s.installed && (s.enabled ?? true)).length

  return (
    <div className="app-shell">
      <Sidebar
        user={user}
        workspaces={workspaces}
        archivedWorkspaces={archivedWorkspaces}
        sessionsByWorkspace={sessionsByWorkspace}
        archivedSessionsByWorkspace={archivedSessionsByWorkspace}
        activeWorkspaceId={activeWorkspaceId}
        activeSessionId={activeSessionId}
        runsBySession={runsBySession}
        onSelectWorkspace={(id) => void handleSelectWorkspace(id)}
        onSelectSession={handleSelectSession}
        onCreateWorkspace={handleCreateWorkspace}
        onNewDraftSession={handleNewDraftSession}
        onArchiveWorkspace={handleArchiveWorkspace}
        onArchiveSession={handleArchiveSession}
        onLogout={handleLogout}
      />

      <main className="main-panel">
        <header className="topbar">
          <div className="breadcrumb">
            <span>{user.tenant_id}</span>
            <span>/</span>
            <strong>{activeWorkspace?.name ?? '未选择项目'}</strong>
            {activeSession && (
              <>
                <span>/</span>
                <span>{activeSession.title}</span>
              </>
            )}
          </div>

          <div className="top-actions">
            <span className="connection">
              <i />
              SSE 实时通道
            </span>

            <button
              type="button"
              className="skills-entry"
              onClick={() => {
                setSkillsModalOpen(true)
                void refreshSkills()
              }}
            >
              <BookOpen size={13} />
              <span>Skills ({enabledSkillCount})</span>
            </button>

            <button
              type="button"
              className="usage-entry"
              onClick={() => {
                setUsageModalOpen(true)
                void refreshUsage()
              }}
            >
              <Wallet size={13} />
              <span>余额 ¥{(usage?.available_balance ?? 0).toFixed(2)}</span>
            </button>

            {!rightOpen && (
              <button
                type="button"
                className="icon-button"
                title="展开工作区文件栏"
                onClick={() => setRightOpen(true)}
              >
                <PanelRightOpen size={15} />
              </button>
            )}
          </div>
        </header>

        <ChatPanel
          workspaceName={activeWorkspace?.name ?? null}
          sessionTitle={activeSession?.title ?? null}
          isArchived={isArchivedView}
          hasWorkspace={Boolean(activeWorkspace)}
          messages={activeMessages}
          runState={activeRunState}
          providers={providers}
          provider={provider}
          model={model}
          reasoning={reasoning}
          accessMode={accessMode}
          onProviderChange={handleProviderChange}
          onModelChange={setModel}
          onReasoningChange={setReasoning}
          onAccessModeChange={setAccessMode}
          onSend={handleSendMessage}
          onDecideApproval={async (approved) => {
            if (activeSessionId) {
              await decideApproval(activeSessionId, approved)
            }
          }}
          onDismissError={() => {
            if (activeSessionId) dismissRunError(activeSessionId)
          }}
          onCreateFirstWorkspace={() => handleCreateWorkspace('Default Project')}
        />
      </main>

      {rightOpen && (
        <RightWorkbench
          workspaceName={activeWorkspace?.name ?? null}
          currentPath={filePath}
          files={files}
          preview={preview}
          activeTab={rightTab}
          loading={filesLoading}
          onTabChange={setRightTab}
          onNavigate={(nextPath) => {
            if (activeWorkspaceId) void loadFiles(activeWorkspaceId, nextPath)
          }}
          onOpenFile={(path) => void handleOpenFile(path)}
          onRefresh={() => {
            if (activeWorkspaceId) void loadFiles(activeWorkspaceId, filePath)
          }}
          onClose={() => setRightOpen(false)}
        />
      )}

      {usageModalOpen && (
        <UsageModal
          usage={usage}
          loading={usageLoading}
          onRefresh={refreshUsage}
          onClose={() => setUsageModalOpen(false)}
        />
      )}

      {skillsModalOpen && (
        <SkillsModal
          skills={skills}
          loading={skillsLoading}
          onRefresh={refreshSkills}
          onClose={() => setSkillsModalOpen(false)}
        />
      )}
    </div>
  )
}
