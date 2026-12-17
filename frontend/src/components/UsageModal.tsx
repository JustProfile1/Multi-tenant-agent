import { useState } from 'react'
import { Coins, Cpu, LoaderCircle, PlusCircle, Receipt, Wallet, X } from 'lucide-react'
import { api } from '../api'
import type { AccountUsage } from '../types'

type UsageModalProps = {
  usage: AccountUsage | null
  loading: boolean
  onRefresh: () => Promise<void>
  onClose: () => void
}

function formatCny(val: number | undefined): string {
  const num = Number(val ?? 0)
  return `¥${num.toFixed(num < 0.01 && num > 0 ? 6 : 4)}`
}

export function UsageModal({ usage, loading, onRefresh, onClose }: UsageModalProps) {
  const [tab, setTab] = useState<'overview' | 'models' | 'recent'>('overview')
  const [customYuan, setCustomYuan] = useState('10')
  const [toppingUp, setToppingUp] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const handleTopUp = async (fen: number) => {
    setError(null)
    setToppingUp(true)
    try {
      await api.topUp(fen)
      await onRefresh()
    } catch (err) {
      setError(err instanceof Error ? err.message : '充值失败')
    } finally {
      setToppingUp(false)
    }
  }

  const dailyReversed = [...(usage?.daily ?? [])].reverse()
  const maxDayTokens = Math.max(
    1,
    ...dailyReversed.map((d) => Number(d.input_tokens ?? 0) + Number(d.output_tokens ?? 0)),
  )

  return (
    <div className="usage-overlay" onClick={onClose}>
      <section className="usage-dialog usage-dialog-wide" onClick={(e) => e.stopPropagation()}>
        <div className="usage-header">
          <div>
            <div className="usage-eyebrow">TOKEN METERING &amp; BILLING LEDGER</div>
            <h2>
              <Wallet size={19} />
              <span>余额与 Token 成本监控</span>
            </h2>
          </div>
          <button type="button" className="icon-button" onClick={onClose} aria-label="关闭">
            <X size={16} />
          </button>
        </div>

        {loading && !usage ? (
          <div className="usage-empty" style={{ padding: 48 }}>
            <LoaderCircle size={18} className="spin" /> 正在加载账务与用量数据...
          </div>
        ) : usage ? (
          <>
            <div className="usage-summary usage-summary-4">
              <article>
                <span>可用余额</span>
                <strong>{formatCny(usage.available_balance)}</strong>
              </article>
              <article>
                <span>预扣冻结中</span>
                <strong>{formatCny(usage.reserved_balance)}</strong>
              </article>
              <article>
                <span>账户总资产</span>
                <strong>
                  {formatCny(usage.total_balance ?? usage.available_balance + usage.reserved_balance)}
                </strong>
              </article>
              <article>
                <span>累计实际消耗</span>
                <strong>{formatCny(usage.total_cost)}</strong>
              </article>
            </div>

            {usage.pending_reconciliation > 0 && (
              <div className="usage-warning">
                当前有 {usage.pending_reconciliation} 笔运行处于 RECONCILING 异步对账状态，调度器会自动核对并释放多余预扣。
              </div>
            )}

            <div className="usage-tabs">
              <button
                type="button"
                className={tab === 'overview' ? 'active' : ''}
                onClick={() => setTab('overview')}
              >
                <Coins size={13} />
                <span>近 14 日用量趋势</span>
              </button>
              <button
                type="button"
                className={tab === 'models' ? 'active' : ''}
                onClick={() => setTab('models')}
              >
                <Cpu size={13} />
                <span>按模型成本拆分 ({usage.by_model?.length ?? 0})</span>
              </button>
              <button
                type="button"
                className={tab === 'recent' ? 'active' : ''}
                onClick={() => setTab('recent')}
              >
                <Receipt size={13} />
                <span>最近 30 条明细 ({usage.recent.length})</span>
              </button>
            </div>

            {tab === 'overview' && (
              <div className="usage-section">
                <div className="usage-section-title">
                  <div>
                    <strong>14 天 Input / Output Token 堆叠柱状图</strong>
                    <span>悬停柱体查看当日 Token 及人民币费用</span>
                  </div>
                </div>

                <div className="usage-chart">
                  {dailyReversed.length === 0 ? (
                    <div className="usage-empty">暂无已结算用量记录</div>
                  ) : (
                    dailyReversed.map((day) => {
                      const inTok = Number(day.input_tokens ?? 0)
                      const outTok = Number(day.output_tokens ?? 0)
                      const total = inTok + outTok
                      const totalPx = Math.max(6, Math.round((total / maxDayTokens) * 104))
                      const inPx = Math.round((inTok / Math.max(1, total)) * totalPx)
                      const outPx = Math.max(0, totalPx - inPx)
                      const costCny = Number(day.cost_cny ?? day.cost ?? 0)
                      const label = String(day.usage_day).slice(5)
                      return (
                        <div
                          key={String(day.usage_day)}
                          className="usage-day"
                          title={`${day.usage_day}\n输入: ${inTok.toLocaleString()} | 输出: ${outTok.toLocaleString()}\n费用: ¥${costCny.toFixed(6)}`}
                        >
                          <div className="usage-day-cost">¥{costCny.toFixed(3)}</div>
                          <div className="usage-bar-stack" style={{ height: totalPx }}>
                            <i className="usage-bar-output" style={{ height: outPx }} />
                            <i className="usage-bar-input" style={{ height: inPx }} />
                          </div>
                          <span>{label}</span>
                        </div>
                      )
                    })
                  )}
                </div>

                <div className="usage-legend">
                  <span>
                    <i className="usage-bar-input" /> Input Tokens
                  </span>
                  <span>
                    <i className="usage-bar-output" /> Output Tokens
                  </span>
                </div>

                <div className="usage-totals">
                  <span>
                    累计输入<b>{Number(usage.total_input_tokens ?? 0).toLocaleString()}</b>
                  </span>
                  <span>
                    累计输出<b>{Number(usage.total_output_tokens ?? 0).toLocaleString()}</b>
                  </span>
                  <span>
                    总计 Token
                    <b>
                      {Number(
                        usage.total_tokens ?? (usage.total_input_tokens ?? 0) + (usage.total_output_tokens ?? 0),
                      ).toLocaleString()}
                    </b>
                  </span>
                </div>
              </div>
            )}

            {tab === 'models' && (
              <div className="usage-section">
                {!usage.by_model || usage.by_model.length === 0 ? (
                  <div className="usage-empty">暂无按模型统计记录</div>
                ) : (
                  <div className="usage-table-wrap">
                    <table className="usage-table">
                      <thead>
                        <tr>
                          <th>厂商 / 模型</th>
                          <th>调用次数</th>
                          <th>Input</th>
                          <th>Output</th>
                          <th>费用 (CNY)</th>
                        </tr>
                      </thead>
                      <tbody>
                        {usage.by_model.map((row) => (
                          <tr key={`${row.provider}/${row.model}`}>
                            <td>
                              <code>
                                {row.provider}/{row.model}
                              </code>
                            </td>
                            <td>{row.run_count}</td>
                            <td>{Number(row.input_tokens).toLocaleString()}</td>
                            <td>{Number(row.output_tokens).toLocaleString()}</td>
                            <td>{formatCny(row.cost_cny ?? row.cost)}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            )}

            {tab === 'recent' && (
              <div className="usage-section">
                {usage.recent.length === 0 ? (
                  <div className="usage-empty">暂无最近运行账单记录</div>
                ) : (
                  <div className="usage-table-wrap">
                    <table className="usage-table">
                      <thead>
                        <tr>
                          <th>时间</th>
                          <th>实际服务模型</th>
                          <th>In / Out</th>
                          <th>费用</th>
                          <th>状态</th>
                        </tr>
                      </thead>
                      <tbody>
                        {usage.recent.map((row, idx) => (
                          <tr key={row.run_id ?? String(idx)}>
                            <td>{new Date(row.created_at).toLocaleString()}</td>
                            <td>
                              <code>
                                {row.provider}/{row.model}
                              </code>
                            </td>
                            <td>
                              {Number(row.input_tokens).toLocaleString()} / {Number(row.output_tokens).toLocaleString()}
                            </td>
                            <td>{formatCny(row.cost_cny ?? row.cost)}</td>
                            <td>
                              <span className={`status-chip ${String(row.status).toLowerCase()}`}>{row.status}</span>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            )}

            {error && <div className="usage-warning">{error}</div>}

            <div className="topup-section">
              <div>
                <strong>{usage.simulated_topup ? '开发模式模拟充值（幂等防重）' : '账户充值'}</strong>
                <span>
                  {usage.simulated_topup
                    ? '仅用于本地测试预扣与实扣对账，不会产生真实扣款'
                    : '当前环境未启用模拟充值（设置 BILLING_MOCK_TOPUP_ENABLED=true 可开启）'}
                </span>
              </div>
              {usage.simulated_topup && (
                <div className="topup-options">
                  <button type="button" disabled={toppingUp} onClick={() => void handleTopUp(1000)}>
                    +¥10
                  </button>
                  <button type="button" disabled={toppingUp} onClick={() => void handleTopUp(5000)}>
                    +¥50
                  </button>
                  <input
                    type="number"
                    min={1}
                    max={10000}
                    value={customYuan}
                    onChange={(e) => setCustomYuan(e.target.value)}
                  />
                  <button
                    type="button"
                    disabled={toppingUp}
                    onClick={() => {
                      const fen = Math.round(Number(customYuan) * 100)
                      if (fen > 0) void handleTopUp(fen)
                    }}
                  >
                    <PlusCircle size={12} /> 充值
                  </button>
                </div>
              )}
            </div>
          </>
        ) : null}
      </section>
    </div>
  )
}
