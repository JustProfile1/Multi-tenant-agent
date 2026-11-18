package dev.agentworkbench;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Java is the source of truth for money. All amounts are integer micros of CNY. */
@Service
public class BillingService {
    private record Price(BigDecimal input, BigDecimal output) {}

    private final JdbcTemplate jdbc;
    private final long initialBalanceMicros;
    private final int maxInputTokens;
    private final long maxOutputTokens;
    private final int maxAgentSteps;
    private final BigDecimal reserveMargin;
    private final boolean mockTopupEnabled;
    private final Map<String, Price> prices = new HashMap<>();

    public BillingService(JdbcTemplate jdbc,
            @Value("${billing.initial-balance-fen:1000}") long initialBalanceFen,
            @Value("${billing.max-input-tokens:24000}") int maxInputTokens,
            @Value("${billing.max-output-tokens:4096}") long maxOutputTokens,
            @Value("${billing.max-agent-steps:12}") int maxAgentSteps,
            @Value("${billing.reserve-margin:1.2}") BigDecimal reserveMargin,
            @Value("${billing.mock-topup-enabled:false}") boolean mockTopupEnabled,
            @Value("${billing.model-prices:openai/gpt-4.1-mini:20000:80000}") String modelPrices) {
        this.jdbc = jdbc;
        this.initialBalanceMicros = Math.max(0, initialBalanceFen) * 10_000L;
        this.maxInputTokens = Math.max(1, maxInputTokens);
        this.maxOutputTokens = Math.max(1, maxOutputTokens);
        this.maxAgentSteps = Math.max(1, maxAgentSteps);
        this.reserveMargin = reserveMargin.max(BigDecimal.ONE);
        this.mockTopupEnabled = mockTopupEnabled;
        for (String entry : modelPrices.split(",")) {
            String[] parts = entry.trim().split(":", -1);
            if (parts.length == 3 && parts[0].contains("/")) {
                try { prices.put(parts[0].trim(), new Price(new BigDecimal(parts[1]), new BigDecimal(parts[2]))); }
                catch (NumberFormatException ignored) { }
            }
        }
    }

    public String userKey(String authUserId, String tenantId) {
        return authUserId == null || authUserId.isBlank() ? "anonymous:" + tenantId : authUserId;
    }

    public List<Map<String, Object>> pendingReservations() {
        return jdbc.queryForList("SELECT run_id, tenant_id, user_id, created_at FROM billing_reservations WHERE status IN ('RESERVED', 'RECONCILING') ORDER BY created_at ASC");
    }

    public void markReconciling(String tenantId, String userId, String runId) {
        jdbc.update("UPDATE billing_reservations SET status = 'RECONCILING' WHERE tenant_id = ? AND user_id = ? AND run_id = ? AND status = 'RESERVED'", tenantId, userId, runId);
    }

    public Map<String, Object> existingRun(String tenantId, String userId, String idempotencyKey) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT run_id, workspace_id, session_id FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?", tenantId, userId, idempotencyKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void ensureAccount(String tenantId, String userId) {
        jdbc.update("INSERT INTO billing_accounts(tenant_id, user_id, available_balance_micros, reserved_balance_micros) SELECT ?, ?, ?, 0 WHERE NOT EXISTS (SELECT 1 FROM billing_accounts WHERE tenant_id = ? AND user_id = ?)",
                tenantId, userId, initialBalanceMicros, tenantId, userId);
    }

    private void lockAccount(String tenantId, String userId) {
        jdbc.queryForObject("SELECT available_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ? FOR UPDATE", Long.class, tenantId, userId);
    }

    private long cost(Price price, long inputTokens, long outputTokens) {
        BigDecimal input = price.input().multiply(BigDecimal.valueOf(Math.max(0, inputTokens)))
                .setScale(0, RoundingMode.CEILING);
        BigDecimal output = price.output().multiply(BigDecimal.valueOf(Math.max(0, outputTokens)))
                .setScale(0, RoundingMode.CEILING);
        return input.add(output).longValueExact();
    }

    private long estimate(Price price) {
        long inputBudget = Math.multiplyExact((long) maxInputTokens, maxAgentSteps);
        long outputBudget = Math.multiplyExact(maxOutputTokens, maxAgentSteps);
        return BigDecimal.valueOf(cost(price, inputBudget, outputBudget)).multiply(reserveMargin)
                .setScale(0, RoundingMode.CEILING).longValueExact();
    }

    @Transactional
    public Map<String, Object> reserve(String tenantId, String userId, String runId, String idempotencyKey,
                                       String workspaceId, String sessionId, String provider, String model) {
        ensureAccount(tenantId, userId);
        lockAccount(tenantId, userId);
        List<Map<String, Object>> existing = jdbc.queryForList("SELECT id, run_id, workspace_id, session_id, status, reserved_micros FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?",
                tenantId, userId, idempotencyKey);
        if (!existing.isEmpty()) return existing.get(0);
        Price price = prices.get(provider + "/" + model);
        if (price == null) price = prices.get(provider + "/*");
        if (price == null) throw new IllegalArgumentException("未配置模型价格：" + provider + "/" + model + "（请在 .env 的 MODEL_PRICES_CNY_PER_MILLION 中设置）");
        long reserved = estimate(price);
        int updated = jdbc.update("UPDATE billing_accounts SET available_balance_micros = available_balance_micros - ?, reserved_balance_micros = reserved_balance_micros + ?, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND available_balance_micros >= ?",
                reserved, reserved, tenantId, userId, reserved);
        if (updated != 1) throw new IllegalStateException("余额不足，请先充值或降低本次任务预算");
        String reservationId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO billing_reservations(id, tenant_id, user_id, run_id, idempotency_key, workspace_id, session_id, provider, model, input_rate_cny_per_million, output_rate_cny_per_million, reserved_micros) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                reservationId, tenantId, userId, runId, idempotencyKey, workspaceId, sessionId, provider, model,
                price.input(), price.output(), reserved);
        jdbc.update("INSERT INTO billing_ledger(id, tenant_id, user_id, reservation_id, entry_type, idempotency_key, available_delta_micros, reserved_delta_micros, amount_micros, details) VALUES (?, ?, ?, ?, 'RESERVE', ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), tenantId, userId, reservationId, "reserve:" + idempotencyKey,
                -reserved, reserved, reserved, "conservative token budget");
        return Map.of("id", reservationId, "status", "RESERVED", "reserved_micros", reserved);
    }

    @Transactional
    public void release(String tenantId, String userId, String runId, String reason) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, reserved_micros, status, input_rate_cny_per_million, output_rate_cny_per_million FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND run_id = ? FOR UPDATE", tenantId, userId, runId);
        if (rows.isEmpty()) return;
        Map<String, Object> row = rows.get(0);
        if (!"RESERVED".equals(row.get("STATUS")) && !"RECONCILING".equals(row.get("STATUS"))) return;
        String reservationId = String.valueOf(row.get("ID"));
        long amount = ((Number) row.get("RESERVED_MICROS")).longValue();
        jdbc.update("UPDATE billing_accounts SET available_balance_micros = available_balance_micros + ?, reserved_balance_micros = reserved_balance_micros - ?, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ?",
                amount, amount, tenantId, userId);
        jdbc.update("UPDATE billing_reservations SET status = 'RELEASED', settled_at = CURRENT_TIMESTAMP WHERE id = ?", reservationId);
        jdbc.update("INSERT INTO billing_ledger(id, tenant_id, user_id, reservation_id, entry_type, idempotency_key, available_delta_micros, reserved_delta_micros, amount_micros, details) VALUES (?, ?, ?, ?, 'RELEASE', ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), tenantId, userId, reservationId, "release:" + runId,
                amount, -amount, amount, reason == null ? "run failed" : reason);
    }

    @Transactional
    public void settle(String tenantId, String userId, String runId, Map<String, Object> usage) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, reserved_micros, status, input_rate_cny_per_million, output_rate_cny_per_million FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND run_id = ? FOR UPDATE", tenantId, userId, runId);
        if (rows.isEmpty()) return;
        Map<String, Object> row = rows.get(0);
        if (!"RESERVED".equals(row.get("STATUS")) && !"RECONCILING".equals(row.get("STATUS"))) return;
        String reservationId = String.valueOf(row.get("ID"));
        long reserved = ((Number) row.get("RESERVED_MICROS")).longValue();
        long input = number(usage.get("input_tokens"));
        long output = number(usage.get("output_tokens"));
        Price price = new Price(new BigDecimal(String.valueOf(row.get("INPUT_RATE_CNY_PER_MILLION"))),
                new BigDecimal(String.valueOf(row.get("OUTPUT_RATE_CNY_PER_MILLION"))));
        if (!Boolean.TRUE.equals(usage.get("precise"))) {
            jdbc.update("UPDATE billing_reservations SET status = 'RECONCILING', actual_input_tokens = ?, actual_output_tokens = ? WHERE id = ?", input, output, reservationId);
            return;
        }
        long actual = cost(price, input, output);
        long shortage = Math.max(0, actual - reserved);
        long refund = Math.max(0, reserved - actual);
        int updated = jdbc.update("UPDATE billing_accounts SET reserved_balance_micros = reserved_balance_micros - ?, available_balance_micros = available_balance_micros + ?, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ? AND available_balance_micros >= ?",
                reserved, refund - shortage, tenantId, userId, shortage);
        if (updated != 1) {
            jdbc.update("UPDATE billing_reservations SET status = 'RECONCILING', actual_input_tokens = ?, actual_output_tokens = ?, actual_cost_micros = ? WHERE id = ?", input, output, actual, reservationId);
            return;
        }
        jdbc.update("UPDATE billing_reservations SET status = 'SETTLED', actual_input_tokens = ?, actual_output_tokens = ?, actual_cost_micros = ?, settled_at = CURRENT_TIMESTAMP WHERE id = ?", input, output, actual, reservationId);
        jdbc.update("INSERT INTO usage_records(run_id, reservation_id, tenant_id, user_id, workspace_id, session_id, provider, model, input_tokens, output_tokens, total_tokens, cost_micros, status, usage_precise) SELECT run_id, id, tenant_id, user_id, workspace_id, session_id, provider, model, ?, ?, ?, ?, 'SETTLED', ? FROM billing_reservations WHERE id = ?",
                input, output, input + output, actual, Boolean.TRUE.equals(usage.get("precise")), reservationId);
        jdbc.update("INSERT INTO billing_ledger(id, tenant_id, user_id, reservation_id, entry_type, idempotency_key, available_delta_micros, reserved_delta_micros, amount_micros, details) VALUES (?, ?, ?, ?, 'SETTLE', ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), tenantId, userId, reservationId, "settle:" + runId,
                refund - shortage, -reserved, actual, "actual token usage");
    }

    private long number(Object value) { return value instanceof Number n ? Math.max(0, n.longValue()) : 0; }

    @Transactional
    public Map<String, Object> topUp(String tenantId, String userId, long amountFen, String idempotencyKey) {
        if (!mockTopupEnabled) throw new IllegalStateException("模拟充值未启用；请配置真实支付或启用开发模拟充值");
        if (amountFen <= 0 || amountFen > 1_000_000) throw new IllegalArgumentException("充值金额必须为 1 到 1000000 分");
        ensureAccount(tenantId, userId);
        lockAccount(tenantId, userId);
        List<Map<String, Object>> prior = jdbc.queryForList("SELECT id, amount_fen, status FROM billing_topups WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?", tenantId, userId, idempotencyKey);
        if (!prior.isEmpty()) return prior.get(0);
        long micros = amountFen * 10_000L;
        jdbc.update("UPDATE billing_accounts SET available_balance_micros = available_balance_micros + ?, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND user_id = ?", micros, tenantId, userId);
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO billing_topups(id, tenant_id, user_id, idempotency_key, amount_fen, status) VALUES (?, ?, ?, ?, ?, 'SIMULATED')", id, tenantId, userId, idempotencyKey, amountFen);
        jdbc.update("INSERT INTO billing_ledger(id, tenant_id, user_id, entry_type, idempotency_key, available_delta_micros, reserved_delta_micros, amount_micros, details) VALUES (?, ?, ?, 'TOPUP', ?, ?, 0, ?, ?)", UUID.randomUUID().toString(), tenantId, userId, "topup:" + idempotencyKey, micros, micros, "开发模式模拟充值");
        return Map.of("id", id, "amount_fen", amountFen, "status", "SIMULATED");
    }

    public Map<String, Object> account(String tenantId, String userId) {
        ensureAccount(tenantId, userId);
        return jdbc.queryForMap("SELECT available_balance_micros / 1000000.0 AS \"available_balance\", reserved_balance_micros / 1000000.0 AS \"reserved_balance\" FROM billing_accounts WHERE tenant_id = ? AND user_id = ?", tenantId, userId);
    }

    /** A compact, user-safe billing result attached to a terminal run response. */
    public Map<String, Object> runBilling(String tenantId, String userId, String runId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status AS \"status\", reserved_micros / 1000000.0 AS \"reserved\", "
                        + "actual_cost_micros / 1000000.0 AS \"actual_cost\", actual_input_tokens AS \"input_tokens\", "
                        + "actual_output_tokens AS \"output_tokens\" FROM billing_reservations "
                        + "WHERE tenant_id = ? AND user_id = ? AND run_id = ?", tenantId, userId, runId);
        if (rows.isEmpty()) return Map.of("status", "UNRESERVED");
        Map<String, Object> result = new HashMap<>(rows.get(0));
        result.putAll(account(tenantId, userId));
        return result;
    }

    public Map<String, Object> usage(String tenantId, String userId) {
        Map<String, Object> result = new HashMap<>(account(tenantId, userId));
        result.put("currency", "CNY");
        result.put("simulated_topup", mockTopupEnabled);
        result.put("recent", jdbc.queryForList("SELECT created_at AS \"created_at\", provider AS \"provider\", model AS \"model\", input_tokens AS \"input_tokens\", output_tokens AS \"output_tokens\", total_tokens AS \"total_tokens\", cost_micros / 1000000.0 AS \"cost\", status AS \"status\" FROM usage_records WHERE tenant_id = ? AND user_id = ? ORDER BY created_at DESC LIMIT 30", tenantId, userId));
        result.put("daily", jdbc.queryForList("SELECT CAST(created_at AS DATE) AS \"usage_day\", SUM(input_tokens) AS \"input_tokens\", SUM(output_tokens) AS \"output_tokens\", SUM(total_tokens) AS \"total_tokens\", SUM(cost_micros) / 1000000.0 AS \"cost\" FROM usage_records WHERE tenant_id = ? AND user_id = ? GROUP BY CAST(created_at AS DATE) ORDER BY CAST(created_at AS DATE) DESC LIMIT 14", tenantId, userId));
        result.put("total_input_tokens", jdbc.queryForObject("SELECT COALESCE(SUM(input_tokens), 0) FROM usage_records WHERE tenant_id = ? AND user_id = ?", Long.class, tenantId, userId));
        result.put("total_output_tokens", jdbc.queryForObject("SELECT COALESCE(SUM(output_tokens), 0) FROM usage_records WHERE tenant_id = ? AND user_id = ?", Long.class, tenantId, userId));
        result.put("total_cost", jdbc.queryForObject("SELECT COALESCE(SUM(cost_micros), 0) / 1000000.0 FROM usage_records WHERE tenant_id = ? AND user_id = ?", Double.class, tenantId, userId));
        result.put("pending_reconciliation", jdbc.queryForObject("SELECT COUNT(*) FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND status = 'RECONCILING'", Integer.class, tenantId, userId));
        return result;
    }
}
