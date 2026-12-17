import { useMemo } from 'react'
import {
  ChevronLeft,
  ChevronRight,
  File,
  FileCode2,
  Folder,
  FolderOpen,
  PanelRightClose,
  RefreshCw,
} from 'lucide-react'
import type { FileItem } from '../types'

type RightWorkbenchProps = {
  workspaceName: string | null
  currentPath: string
  files: FileItem[]
  preview: { path: string; content: string } | null
  activeTab: 'files' | 'preview'
  loading: boolean
  onTabChange: (tab: 'files' | 'preview') => void
  onNavigate: (path: string) => void
  onOpenFile: (path: string) => void
  onRefresh: () => void
  onClose: () => void
}

/**
 * Injects a strict Content-Security-Policy meta tag into HTML preview content
 * to prevent external network egress inside the sandboxed iframe.
 */
function buildSandboxedHtml(rawHtml: string): string {
  const cspMeta =
    `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; font-src data:;">`
  if (/<head[^>]*>/i.test(rawHtml)) {
    return rawHtml.replace(/<head[^>]*>/i, (match) => `${match}\n${cspMeta}`)
  }
  return `<!doctype html><html><head><meta charset="utf-8">${cspMeta}</head><body>${rawHtml}</body></html>`
}

export function RightWorkbench({
  workspaceName,
  currentPath,
  files,
  preview,
  activeTab,
  loading,
  onTabChange,
  onNavigate,
  onOpenFile,
  onRefresh,
  onClose,
}: RightWorkbenchProps) {
  const isHtml = Boolean(preview?.path && /\.html?$/i.test(preview.path))
  const sandboxedHtml = useMemo(
    () => (preview && isHtml ? buildSandboxedHtml(preview.content) : ''),
    [isHtml, preview],
  )

  const parentPath = () => {
    const parts = currentPath.split('/').filter(Boolean)
    parts.pop()
    return parts.join('/')
  }

  return (
    <aside className="inspector">
      <div className="inspector-top">
        <div className="inspector-tabs">
          <button
            type="button"
            className={activeTab === 'files' ? 'active' : ''}
            onClick={() => onTabChange('files')}
          >
            <Folder size={13} />
            <span>工作区文件</span>
          </button>
          <button
            type="button"
            className={activeTab === 'preview' ? 'active' : ''}
            onClick={() => onTabChange('preview')}
          >
            <FileCode2 size={13} />
            <span>预览</span>
            {preview && <i className="tab-dot" />}
          </button>
        </div>

        <div className="inspector-controls">
          <button type="button" className="icon-button" title="刷新文件" onClick={onRefresh}>
            <RefreshCw size={13} className={loading ? 'spin' : ''} />
          </button>
          <button type="button" className="icon-button" title="收起右侧栏" onClick={onClose}>
            <PanelRightClose size={14} />
          </button>
        </div>
      </div>

      {activeTab === 'files' ? (
        <div className="file-browser">
          <div className="file-path">
            <button
              type="button"
              disabled={!currentPath}
              title="返回上级目录"
              onClick={() => onNavigate(parentPath())}
            >
              <ChevronLeft size={14} />
            </button>
            <span>/{currentPath || workspaceName || 'workspace'}</span>
          </div>

          {files.length === 0 ? (
            <div className="empty-files">
              <FolderOpen size={24} />
              <strong>目录为空</strong>
              <span>Agent 创建或编辑项目文件后将自动实时刷新显示</span>
            </div>
          ) : (
            files.map((item) => (
              <button
                key={item.path}
                type="button"
                className="file-row"
                onClick={() =>
                  item.type === 'directory' ? onNavigate(item.path) : onOpenFile(item.path)
                }
              >
                <span className={`file-icon ${item.type}`}>
                  {item.type === 'directory' ? <Folder size={14} /> : <File size={14} />}
                </span>
                <span>{item.name}</span>
                {item.type === 'directory' && <ChevronRight size={13} />}
              </button>
            ))
          )}
        </div>
      ) : (
        <div className="preview-pane">
          {preview ? (
            <>
              <div className="preview-title">
                <FileCode2 size={13} />
                <span>{preview.path}</span>
                {isHtml && <span className="sandbox-badge">CSP Sandbox</span>}
              </div>
              {isHtml ? (
                <iframe
                  title={`预览 ${preview.path}`}
                  className="html-preview-frame"
                  sandbox="allow-scripts"
                  srcDoc={sandboxedHtml}
                />
              ) : (
                <pre className="preview-content">{preview.content}</pre>
              )}
            </>
          ) : (
            <div className="empty-files">
              <FileCode2 size={24} />
              <strong>未选择文件</strong>
              <span>点击左侧工作区文件列表即可安全预览文本或 HTML 页面</span>
            </div>
          )}
        </div>
      )}

      <div className="inspector-footer">
        <span className="workspace-path">
          <Folder size={11} />
          <span>{workspaceName ?? '未选择项目'}</span>
        </span>
        <span>沙箱隔离 · ≤ 1 MB</span>
      </div>
    </aside>
  )
}
