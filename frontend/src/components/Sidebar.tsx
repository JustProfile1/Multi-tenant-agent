import { useState } from 'react'
import {
  Archive,
  ArchiveRestore,
  Bot,
  ChevronDown,
  Folder,
  FolderPlus,
  LoaderCircle,
  LogOut,
  MessageSquare,
  MessageSquarePlus,
  Plus,
  ShieldAlert,
} from 'lucide-react'
import type { AuthUser, Session, SessionRunState, Workspace } from '../types'

type SidebarProps = {
  user: AuthUser
  workspaces: Workspace[]
  archivedWorkspaces: Workspace[]
  sessionsByWorkspace: Record<string, Session[]>
  archivedSessionsByWorkspace: Record<string, Session[]>
  activeWorkspaceId: string | null
  activeSessionId: string | null
  runsBySession: Record<string, SessionRunState>
  onSelectWorkspace: (workspaceId: string) => void
  onSelectSession: (workspaceId: string, sessionId: string) => void
  onCreateWorkspace: (name: string) => Promise<void>
  onNewDraftSession: (workspaceId: string) => void
  onArchiveWorkspace: (workspaceId: string, archived: boolean) => Promise<void>
  onArchiveSession: (workspaceId: string, sessionId: string, archived: boolean) => Promise<void>
  onLogout: () => void
}

export function Sidebar({
  user,
  workspaces,
  archivedWorkspaces,
  sessionsByWorkspace,
  archivedSessionsByWorkspace,
  activeWorkspaceId,
  activeSessionId,
  runsBySession,
  onSelectWorkspace,
  onSelectSession,
  onCreateWorkspace,
  onNewDraftSession,
  onArchiveWorkspace,
  onArchiveSession,
  onLogout,
}: SidebarProps) {
  const [expanded, setExpanded] = useState<Record<string, boolean>>({})
  const [showArchived, setShowArchived] = useState(false)
  const [creating, setCreating] = useState(false)
  const [newName, setNewName] = useState('')

  const isExpanded = (workspaceId: string) =>
    expanded[workspaceId] ?? workspaceId === activeWorkspaceId

  const toggleExpand = (workspaceId: string) => {
    setExpanded((prev) => ({ ...prev, [workspaceId]: !isExpanded(workspaceId) }))
  }

  const handleCreate = async () => {
    const trimmed = newName.trim()
    if (!trimmed) return
    await onCreateWorkspace(trimmed)
    setNewName('')
    setCreating(false)
  }

  const activeRunCount = Object.values(runsBySession).filter(
    (r) => r.status === 'running' || r.status === 'pending_approval',
  ).length

  return (
    <aside className="sidebar">
      <div className="brand">
        <span className="brand-mark">
          <Bot size={15} />
        </span>
        <span>
          Agent<span className="brand-light">Desk</span>
        </span>
        <span className="version">v1.0</span>
      </div>

      <button
        type="button"
        className="side-action"
        onClick={() => setCreating((v) => !v)}
      >
        <FolderPlus size={15} />
        <span>新建项目工作区</span>
      </button>

      {creating && (
        <div className="new-workspace-box">
          <input
            type="text"
            value={newName}
            onChange={(e) => setNewName(e.target.value)}
            placeholder="输入项目名称..."
            autoFocus
            onKeyDown={(e) => {
              if (e.key === 'Enter') void handleCreate()
              if (e.key === 'Escape') setCreating(false)
            }}
          />
          <button type="button" onClick={() => void handleCreate()}>
            创建
          </button>
        </div>
      )}

      {activeRunCount > 0 && (
        <div className="parallel-badge">
          <LoaderCircle size={12} className="spin" />
          <span>{activeRunCount} 个会话并行运行中</span>
        </div>
      )}

      <section className="project-section">
        <div className="section-label row-label">
          <span>项目与会话</span>
          <button
            type="button"
            title="新建项目"
            onClick={() => setCreating((v) => !v)}
          >
            <Plus size={13} />
          </button>
        </div>

        <div className="project-list">
          {workspaces.length === 0 && (
            <span className="empty-project">暂无活跃项目，点击上方新建</span>
          )}

          {workspaces.map((ws) => {
            const open = isExpanded(ws.id)
            const sessions = sessionsByWorkspace[ws.id] ?? []
            const archivedSessions = archivedSessionsByWorkspace[ws.id] ?? []
            const isCurrent = ws.id === activeWorkspaceId

            return (
              <div key={ws.id} className="project-group">
                <div className={`project-row ${isCurrent ? 'current-project' : ''}`}>
                  <button
                    type="button"
                    className="project-toggle"
                    onClick={() => toggleExpand(ws.id)}
                    aria-label="展开或收起项目"
                  >
                    <ChevronDown size={13} className={open ? '' : 'collapsed'} />
                  </button>
                  <button
                    type="button"
                    className="project-select"
                    onClick={() => {
                      setExpanded((prev) => ({ ...prev, [ws.id]: true }))
                      onSelectWorkspace(ws.id)
                    }}
                  >
                    <Folder size={14} />
                    <span>{ws.name}</span>
                  </button>
                  <button
                    type="button"
                    className="project-add"
                    title="在此项目新建对话"
                    onClick={() => {
                      setExpanded((prev) => ({ ...prev, [ws.id]: true }))
                      onNewDraftSession(ws.id)
                    }}
                  >
                    <MessageSquarePlus size={13} />
                  </button>
                  <button
                    type="button"
                    className="project-archive"
                    title="归档项目"
                    onClick={() => void onArchiveWorkspace(ws.id, true)}
                  >
                    <Archive size={12} />
                  </button>
                </div>

                {open && (
                  <div className="project-sessions">
                    {sessions.length === 0 && (
                      <span className="empty-project">点击右侧 + 开始新对话</span>
                    )}
                    {sessions.map((sess) => {
                      const run = runsBySession[sess.id]
                      const isSelected = sess.id === activeSessionId
                      return (
                        <div key={sess.id} className="session-entry">
                          <button
                            type="button"
                            className={`session-item ${isSelected ? 'selected' : ''}`}
                            onClick={() => onSelectSession(ws.id, sess.id)}
                          >
                            {run?.status === 'running' ? (
                              <LoaderCircle size={13} className="spin session-running-icon" />
                            ) : run?.status === 'pending_approval' ? (
                              <ShieldAlert size={13} className="session-waiting-icon" />
                            ) : (
                              <MessageSquare size={13} />
                            )}
                            <span>{sess.title}</span>
                          </button>
                          {!sess.draft && (
                            <button
                              type="button"
                              className="session-archive"
                              title="归档对话"
                              onClick={() => void onArchiveSession(ws.id, sess.id, true)}
                            >
                              <Archive size={12} />
                            </button>
                          )}
                        </div>
                      )
                    })}

                    {archivedSessions.length > 0 && showArchived && (
                      <div className="archived-sublist">
                        {archivedSessions.map((sess) => (
                          <div key={sess.id} className="session-entry archived-project">
                            <button
                              type="button"
                              className={`session-item ${sess.id === activeSessionId ? 'selected' : ''}`}
                              onClick={() => onSelectSession(ws.id, sess.id)}
                            >
                              <MessageSquare size={12} />
                              <span>[已归档] {sess.title}</span>
                            </button>
                            <button
                              type="button"
                              className="session-archive"
                              title="恢复对话"
                              onClick={() => void onArchiveSession(ws.id, sess.id, false)}
                            >
                              <ArchiveRestore size={12} />
                            </button>
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                )}
              </div>
            )
          })}

          {(archivedWorkspaces.length > 0 ||
            Object.values(archivedSessionsByWorkspace).some((list) => list.length > 0)) && (
            <div className="archived-divider">
              <button type="button" onClick={() => setShowArchived((v) => !v)}>
                <ChevronDown size={11} className={showArchived ? '' : 'collapsed'} />
                <span>已归档项目 ({archivedWorkspaces.length})</span>
              </button>

              {showArchived &&
                archivedWorkspaces.map((ws) => (
                  <div key={ws.id} className="project-row archived-project">
                    <button
                      type="button"
                      className="project-select"
                      onClick={() => onSelectWorkspace(ws.id)}
                    >
                      <Folder size={13} />
                      <span>{ws.name}</span>
                    </button>
                    <button
                      type="button"
                      className="project-archive"
                      title="恢复项目"
                      onClick={() => void onArchiveWorkspace(ws.id, false)}
                    >
                      <ArchiveRestore size={13} />
                    </button>
                  </div>
                ))}
            </div>
          )}
        </div>
      </section>

      <div className="sidebar-bottom">
        <div className="avatar-small">{user.username.slice(0, 2).toUpperCase()}</div>
        <div className="user-info">
          <strong>{user.username}</strong>
          <span>租户：{user.tenant_id}</span>
        </div>
        <button type="button" className="icon-button" title="退出登录" onClick={onLogout}>
          <LogOut size={15} />
        </button>
      </div>
    </aside>
  )
}
