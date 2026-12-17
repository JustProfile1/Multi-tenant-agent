import { useState } from 'react'
import {
  AlertTriangle,
  ArrowRightLeft,
  Check,
  ChevronDown,
  Clock,
  Cpu,
  LoaderCircle,
  Sparkles,
  Wrench,
  X,
} from 'lucide-react'
import type { SessionRunState } from '../types'

type ActivityTimelineProps = {
  run: SessionRunState
}

export function ActivityTimeline({ run }: ActivityTimelineProps) {
  const [expanded, setExpanded] = useState(true)
  if (!run.events.length && !run.fallbackNotice && run.ttftMs == null) {
    return null
  }

  const isRunning = run.status === 'running'
  const isWaiting = run.status === 'pending_approval'

  return (
    <section className="activity-panel">
      <button type="button" className="activity-toggle" onClick={() => setExpanded((v) => !v)}>
        <span>
          {isRunning ? (
            <LoaderCircle size={13} className="spin" />
          ) : isWaiting ? (
            <AlertTriangle size={13} />
          ) : (
            <Sparkles size={13} />
          )}
          <span>
            {isRunning
              ? 'SSE 实时执行轨迹'
              : isWaiting
                ? '等待人工审批（HITL）'
                : `执行轨迹（${run.events.length} 步）`}
          </span>

          {run.servedProvider && run.servedModel && (
            <span className="meta-pill">
              <Cpu size={10} />
              {run.servedProvider}/{run.servedModel}
            </span>
          )}

          {run.ttftMs != null && (
            <span className="meta-pill ttft-pill">
              <Clock size={10} />
              TTFT {run.ttftMs}ms
            </span>
          )}

          {run.fallbackNotice && (
            <span className="meta-pill fallback-pill">
              <ArrowRightLeft size={10} />
              已降级：{run.fallbackNotice}
            </span>
          )}

          {run.contextStats && run.contextStats.saved_ratio > 0.05 && (
            <span className="meta-pill compress-pill">
              上下文压缩 -{Math.round(run.contextStats.saved_ratio * 100)}%
            </span>
          )}
        </span>

        <span>
          <ChevronDown size={13} className={expanded ? '' : 'collapsed'} />
        </span>
      </button>

      {expanded && (
        <ol className="activity-list">
          {run.events.map((ev) => (
            <li key={ev.id} className={`activity-item ${ev.status} ${ev.type}`}>
              <span className="activity-marker">
                {ev.status === 'running' ? (
                  <LoaderCircle size={12} className="spin" />
                ) : ev.status === 'failed' ? (
                  <X size={12} />
                ) : ev.type === 'fallback' ? (
                  <ArrowRightLeft size={12} />
                ) : ev.type === 'tool' ? (
                  <Wrench size={12} />
                ) : (
                  <Check size={12} />
                )}
              </span>
              <div>
                <strong>{ev.title}</strong>
                {ev.detail && <span className="activity-detail">{ev.detail}</span>}
              </div>
            </li>
          ))}
        </ol>
      )}
    </section>
  )
}
