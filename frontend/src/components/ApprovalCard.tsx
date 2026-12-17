import { useState } from 'react'
import { Check, ShieldAlert, X } from 'lucide-react'
import type { Approval } from '../types'

type ApprovalCardProps = {
  approval: Approval
  onDecide: (approved: boolean) => Promise<void>
}

export function ApprovalCard({ approval, onDecide }: ApprovalCardProps) {
  const [busy, setBusy] = useState(false)

  const handle = async (approved: boolean) => {
    setBusy(true)
    try {
      await onDecide(approved)
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="approval-card">
      <div className="approval-heading">
        <span className="approval-icon">
          <ShieldAlert size={16} />
        </span>
        <div>
          <strong>需要人工审批（Human-in-the-Loop）</strong>
          <span>该操作会修改工作区文件、写入长期记忆或触发受控技能，批准后将通过 SSE 实时恢复执行</span>
        </div>
      </div>

      <div className="approval-tool">
        <div>工具 / 技能：{approval.tool}</div>
        <pre>{JSON.stringify(approval.arguments, null, 2)}</pre>
      </div>

      <div className="approval-buttons">
        <button type="button" className="button-subtle" disabled={busy} onClick={() => void handle(false)}>
          <X size={13} />
          <span>拒绝执行</span>
        </button>
        <button type="button" className="button-primary" disabled={busy} onClick={() => void handle(true)}>
          <Check size={13} />
          <span>批准并继续</span>
        </button>
      </div>
    </section>
  )
}
