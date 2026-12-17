import { FormEvent, useState } from 'react'
import {
  ArrowLeft,
  BookOpen,
  Check,
  Download,
  Edit3,
  LoaderCircle,
  Power,
  Save,
  ShieldAlert,
  Sparkles,
  Trash2,
  X,
} from 'lucide-react'
import { api } from '../api'
import type { Skill } from '../types'

type SkillsModalProps = {
  skills: Skill[]
  loading: boolean
  onRefresh: () => Promise<void>
  onClose: () => void
}

const DEFAULT_SCHEMA_PLACEHOLDER = `{
  "type": "object",
  "properties": {
    "target": { "type": "string", "description": "操作目标" }
  },
  "required": ["target"]
}`

export function SkillsModal({ skills, loading, onRefresh, onClose }: SkillsModalProps) {
  const [editingSlug, setEditingSlug] = useState<string | null>(null)
  const [name, setName] = useState('')
  const [slug, setSlug] = useState('')
  const [description, setDescription] = useState('')
  const [instructions, setInstructions] = useState('')
  const [schemaText, setSchemaText] = useState('')
  const [requiresApproval, setRequiresApproval] = useState(false)
  const [busyId, setBusyId] = useState<string | null>(null)
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const resetForm = () => {
    setEditingSlug(null)
    setName('')
    setSlug('')
    setDescription('')
    setInstructions('')
    setSchemaText('')
    setRequiresApproval(false)
    setError(null)
  }

  const startEdit = (skill: Skill) => {
    setEditingSlug(skill.slug)
    setName(skill.name)
    setSlug(skill.slug)
    setDescription(skill.description)
    setInstructions(skill.instructions)
    setSchemaText(
      skill.parameters_schema
        ? typeof skill.parameters_schema === 'string'
          ? skill.parameters_schema
          : JSON.stringify(skill.parameters_schema, null, 2)
        : '',
    )
    setRequiresApproval(Boolean(skill.requires_approval))
    setError(null)
  }

  const handleInstall = async (targetSlug: string) => {
    setError(null)
    setBusyId(targetSlug)
    try {
      await api.installSkill(targetSlug)
      await onRefresh()
    } catch (err) {
      setError(err instanceof Error ? err.message : '安装 Skill 失败')
    } finally {
      setBusyId(null)
    }
  }

  const handleToggle = async (skill: Skill) => {
    setError(null)
    setBusyId(skill.slug)
    try {
      await api.toggleSkill(skill.slug, !(skill.enabled ?? true))
      await onRefresh()
    } catch (err) {
      setError(err instanceof Error ? err.message : '切换 Skill 状态失败')
    } finally {
      setBusyId(null)
    }
  }

  const handleDelete = async (skill: Skill) => {
    setError(null)
    setBusyId(skill.slug)
    try {
      await api.deleteSkill(skill.slug)
      if (editingSlug === skill.slug) resetForm()
      await onRefresh()
    } catch (err) {
      setError(err instanceof Error ? err.message : '删除 Skill 失败')
    } finally {
      setBusyId(null)
    }
  }

  const handleSave = async (event: FormEvent) => {
    event.preventDefault()
    setError(null)
    let parsedSchema: Record<string, unknown> | null = null
    if (schemaText.trim()) {
      try {
        const parsed = JSON.parse(schemaText)
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
          throw new Error('JSON Schema 必须是一个对象')
        }
        parsedSchema = parsed as Record<string, unknown>
      } catch (err) {
        setError(`JSON Schema 格式无效：${err instanceof Error ? err.message : String(err)}`)
        return
      }
    }

    setSaving(true)
    try {
      if (editingSlug) {
        await api.updateSkill(editingSlug, {
          name: name.trim(),
          description: description.trim(),
          instructions: instructions.trim(),
          parameters_schema: parsedSchema,
          requires_approval: requiresApproval,
        })
      } else {
        await api.createSkill({
          name: name.trim(),
          slug: slug.trim() || undefined,
          description: description.trim(),
          instructions: instructions.trim(),
          parameters_schema: parsedSchema,
          requires_approval: requiresApproval,
          enabled: true,
        })
      }
      resetForm()
      await onRefresh()
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存 Skill 失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <div className="skill-overlay" onClick={onClose}>
      <section className="skill-center" onClick={(e) => e.stopPropagation()}>
        <div className="skill-header">
          <div>
            <button type="button" className="skill-back" onClick={onClose}>
              <ArrowLeft size={13} />
              <span>返回工作台</span>
            </button>
            <h2>
              <BookOpen size={22} />
              <span>Skills 动态热注册中心</span>
            </h2>
            <p>
              支持一键安装内置规范、热注册带 JSON Schema 校验的可调用自定义技能、启停切换与人工审批门控。
            </p>
          </div>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭">
            <X size={16} />
          </button>
        </div>

        <div className="skill-body">
          <div className="skill-main">
            {error && (
              <div className="skill-error">
                <span>{error}</span>
                <button type="button" onClick={() => setError(null)}>
                  <X size={13} />
                </button>
              </div>
            )}

            {loading && (
              <div className="skill-loading">
                <LoaderCircle size={13} className="spin" />
                <span>同步租户 Skills 列表...</span>
              </div>
            )}

            <div className="skill-section-heading">
              <div>
                <strong>当前租户可用 Skills（{skills.length}）</strong>
                <span>启用中的 Skill 会实时同步至 Python Execution Plane 并参与 Agent 工具调度</span>
              </div>
            </div>

            <div className="skill-grid">
              {skills.map((skill) => {
                const isEnabled = skill.installed && (skill.enabled ?? true)
                return (
                  <article
                    key={skill.id}
                    className={`skill-card ${skill.installed && !isEnabled ? 'skill-disabled' : ''}`}
                  >
                    <div className="skill-card-icon">
                      <Sparkles size={15} />
                    </div>
                    <div className="skill-card-content">
                      <div className="skill-card-title">
                        <strong>{skill.name}</strong>
                        <span className={`skill-source ${skill.source}`}>
                          {skill.source === 'builtin' ? '内置' : '自定义'}
                        </span>
                        {skill.requires_approval && (
                          <span className="skill-source approval-tag" title="调用需人工审批">
                            <ShieldAlert size={9} /> HITL
                          </span>
                        )}
                      </div>
                      <p>{skill.description || skill.instructions.slice(0, 72)}</p>
                      <code>
                        {skill.slug}
                        {skill.parameters_schema ? ' · JSON Schema Tool' : ''}
                      </code>

                      <div className="skill-card-actions">
                        {!skill.installed ? (
                          <button
                            type="button"
                            className="skill-install-inline"
                            disabled={busyId === skill.slug}
                            onClick={() => void handleInstall(skill.slug)}
                          >
                            <Download size={11} />
                            <span>安装</span>
                          </button>
                        ) : (
                          <>
                            <button
                              type="button"
                              className={`skill-action-btn ${isEnabled ? 'active' : ''}`}
                              disabled={busyId === skill.slug}
                              title={isEnabled ? '停用 Skill' : '启用 Skill'}
                              onClick={() => void handleToggle(skill)}
                            >
                              <Power size={11} />
                              <span>{isEnabled ? '已启用' : '已停用'}</span>
                            </button>
                            <button
                              type="button"
                              className="skill-action-btn"
                              title="编辑 Skill"
                              onClick={() => startEdit(skill)}
                            >
                              <Edit3 size={11} />
                            </button>
                            <button
                              type="button"
                              className="skill-action-btn danger"
                              disabled={busyId === skill.slug}
                              title="删除 Skill"
                              onClick={() => void handleDelete(skill)}
                            >
                              <Trash2 size={11} />
                            </button>
                          </>
                        )}
                      </div>
                    </div>
                  </article>
                )
              })}
            </div>
          </div>

          <aside className="skill-create-pane">
            <div className="skill-section-heading">
              <div>
                <strong>{editingSlug ? `编辑 Skill: ${editingSlug}` : '热注册自定义 Skill'}</strong>
                <span>可选填 JSON Schema 将其暴露为强类型工具</span>
              </div>
              {editingSlug && (
                <button type="button" className="skill-create-toggle" onClick={resetForm}>
                  取消编辑
                </button>
              )}
            </div>

            <form onSubmit={handleSave}>
              <label>
                名称 *
                <input
                  type="text"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  placeholder="例如：灰度发布检查"
                  required
                />
              </label>

              {!editingSlug && (
                <label>
                  Slug（可选，小写字母与连字符）
                  <input
                    type="text"
                    value={slug}
                    onChange={(e) => setSlug(e.target.value)}
                    placeholder="release-canary-check"
                  />
                </label>
              )}

              <label>
                简介
                <input
                  type="text"
                  value={description}
                  onChange={(e) => setDescription(e.target.value)}
                  placeholder="简要描述适用场景"
                />
              </label>

              <label>
                执行指令 / 约束规范 *
                <textarea
                  value={instructions}
                  onChange={(e) => setInstructions(e.target.value)}
                  placeholder="描述 Agent 在调用或遵循该 Skill 时的具体规范..."
                  required
                />
              </label>

              <label>
                工具参数 JSON Schema（可选）
                <textarea
                  className="schema-textarea"
                  value={schemaText}
                  onChange={(e) => setSchemaText(e.target.value)}
                  placeholder={DEFAULT_SCHEMA_PLACEHOLDER}
                />
              </label>

              <label className="checkbox-row">
                <input
                  type="checkbox"
                  checked={requiresApproval}
                  onChange={(e) => setRequiresApproval(e.target.checked)}
                />
                <span>调用前需要人工审批（HITL 门控）</span>
              </label>

              <button type="submit" className="skill-save" disabled={saving}>
                {saving ? <LoaderCircle size={13} className="spin" /> : editingSlug ? <Check size={13} /> : <Save size={13} />}
                <span>{editingSlug ? '保存修改并热更新' : '立即热注册 Skill'}</span>
              </button>
            </form>
          </aside>
        </div>
      </section>
    </div>
  )
}
