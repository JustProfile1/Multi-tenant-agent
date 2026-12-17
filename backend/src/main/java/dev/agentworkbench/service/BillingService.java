package dev.agentworkbench.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.agentworkbench.dto.ApiDtos.BillingAccountSnapshot;
import dev.agentworkbench.repository.SqlRowUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Authoritative financial ledger & token metering service.
 * All balances are stored as integer micros of CNY (1 CNY = 1,000,000 micros).
 * Concurrency guarantee:
 *   Redis distributed lock (SET NX PX + Lua unlock, striped fallback)
 *   + Idempotency keys (UNIQUE tenant_id, user_id, idempotency_key)
 *   + Database transactions + Optimistic locking (version = version + 1) with bounded retry
 *   + Reconciliation state machine (RESERVED -> SETTLED | RELEASED | RECONCILING).
 */
@Service
public class BillingService {
    private record Price(BigDecimal input, BigDecimal output) {}

    private final JdbcTemplate jdbc;
    private final DistributedLockService lockService;
    private final TransactionTemplate txTemplate;
    private final long initialBalanceMicros;
    private final int maxInputTokens;
    private final long maxOutputTokens;
    private final int maxAgentSteps;
    private final BigDecimal reserveMargin;
    private final boolean mockTopupEnabled;
    private final int maxOptimisticRetries;
    private final Map<String, Price> prices = new HashMap<>();

    public BillingService(
            JdbcTemplate jdbc,
            DistributedLockService lockService,
            PlatformTransactionManager transactionManager,
            @Value("${billing.initial-balance-fen:1000}") long initialBalanceFen,
            @Value("${billing.max-input-tokens:24000}") int maxInputTokens,
            @Value("${billing.max-output-tokens:4096}") long maxOutputTokens,
            @Value("${billing.max-agent-steps:12}") int maxAgentSteps,
            @Value("${billing.reserve-margin:1.2}") BigDecimal reserveMargin,
            @Value("${billing.mock-topup-enabled:false}") boolean mockTopupEnabled,
            @Value("${billing.optimistic-lock-retries:6}") int maxOptimisticRetries,
            @Value("${billing.model-prices:openai/gpt-4.1-mini:2:8,self_hosted/*:0:0}") String modelPrices) {
        this.jdbc = jdbc;
        this.lockService = lockService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.initialBalanceMicros = Math.max(0, initialBalanceFen) * 10_000L;
        this.maxInputTokens = Math.max(1, maxInputTokens);
        this.maxOutputTokens = Math.max(1, maxOutputTokens);
        this.maxAgentSteps = Math.max(1, maxAgentSteps);
        this.reserveMargin = reserveMargin.max(BigDecimal.ONE);
        this.mockTopupEnabled = mockTopupEnabled;
        this.maxOptimisticRetries = Math.max(1, maxOptimisticRetries);
        for (String entry : modelPrices.split(",")) {
            String[] parts = entry.trim().split(":", -1);
            if (parts.length == 3 && parts[0].contains("/")) {
                try {
                    prices.put(parts[0].trim(), new Price(new BigDecimal(parts[1]), new BigDecimal(parts[2])));
                } catch (NumberFormatException ignored) {
                    // Ignore malformed price entry
                }
            }
        }
    }

    public String userKey(String authUserId, String tenantId) {
        return authUserId == null || authUserId.isBlank() ? "anonymous:" + tenantId : authUserId;
    }

    private String accountLockKey(String tenantId, String userId) {
        return "billing:acct:" + tenantId + ":" + userId;
    }

    public List<Map<String, Object>> pendingReservations() {
        return jdbc.queryForList(
                "SELECT run_id AS \"run_id\", tenant_id AS \"tenant_id\", user_id AS \"user_id\", "
                        + "created_at AS \"created_at\" FROM billing_reservations "
                        + "WHERE status IN ('RESERVED', 'RECONCILING') ORDER BY created_at ASC");
    }

    public void markReconciling(String tenantId, String userId, String runId) {
        lockService.executeWithLockVoid(accountLockKey(tenantId, userId), () -> txTemplate.executeWithoutResult(status ->
                jdbc.update(
                        "UPDATE billing_reservations SET status = 'RECONCILING' "
                                + "WHERE tenant_id = ? AND user_id = ? AND run_id = ? AND status = 'RESERVED'",
                        tenantId, userId, runId)));
    }

    public Map<String, Object> existingRun(String tenantId, String userId, String idempotencyKey) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT run_id AS \"run_id\", workspace_id AS \"workspace_id\", session_id AS \"session_id\" "
                        + "FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?",
                tenantId, userId, idempotencyKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void ensureAccount(String tenantId, String userId) {
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                Integer.class, tenantId, userId);
        if (exists != null && exists > 0) {
            return;
        }
        try {
            jdbc.update(
                    "INSERT INTO billing_accounts(tenant_id, user_id, available_balance_micros, reserved_balance_micros, version) "
                            + "VALUES (?, ?, ?, 0, 0)",
                    tenantId, userId, initialBalanceMicros);
        } catch (DataIntegrityViolationException ignored) {
            // Concurrent account initialization succeeded on another thread.
        }
    }

    private BillingAccountSnapshot readAccount(String tenantId, String userId) {
        return jdbc.queryForObject(
                "SELECT tenant_id, user_id, available_balance_micros, reserved_balance_micros, version "
                        + "FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                (rs, rowNum) -> new BillingAccountSnapshot(
                        rs.getString("tenant_id"),
                        rs.getString("user_id"),
                        rs.getLong("available_balance_micros"),
                        rs.getLong("reserved_balance_micros"),
                        rs.getLong("version")),
                tenantId, userId);
    }

    private Price resolvePrice(String provider, String model) {
        if (provider == null || model == null) {
            return null;
        }
        Price exact = prices.get(provider + "/" + model);
        return exact != null ? exact : prices.get(provider + "/*");
    }

    private long cost(Price price, long inputTokens, long outputTokens) {
        BigDecimal input = price.input().multiply(BigDecimal.valueOf(Math.max(0, inputTokens)))
                .setScale(0, RoundingMode.CEILING);
        BigDecimal output = price.output().multiply(BigDecimal.valueOf(Math.max(0, outputTokens)))
                .setScale(0, RoundingMode.CEILING);
        return input.add(output).longValueExact();
    }

    public long estimateReservationMicros(String provider, String model) {
        Price price = resolvePrice(provider, model);
        if (price == null) {
            throw new IllegalArgumentException("未配置模型价格：" + provider + "/" + model
                    + "（请在 .env 的 MODEL_PRICES_CNY_PER_MILLION 中设置）");
        }
        return estimate(price);
    }

    private long estimate(Price price) {
        long inputBudget = Math.multiplyExact((long) maxInputTokens, maxAgentSteps);
        long outputBudget = Math.multiplyExact(maxOutputTokens, maxAgentSteps);
        return BigDecimal.valueOf(cost(price, inputBudget, outputBudget))
                .multiply(reserveMargin)
                .setScale(0, RoundingMode.CEILING)
                .longValueExact();
    }

    /**
     * Atomically reserves estimated budget using Distributed Lock + Idempotency Key + Optimistic Locking.
     */
    public Map<String, Object> reserve(
            String tenantId, String userId, String runId, String idempotencyKey,
            String workspaceId, String sessionId, String provider, String model) {
        return lockService.executeWithLock(accountLockKey(tenantId, userId), () ->
                txTemplate.execute(txStatus -> reserveInternal(
                        tenantId, userId, runId, idempotencyKey, workspaceId, sessionId, provider, model)));
    }

    private Map<String, Object> reserveInternal(
            String tenantId, String userId, String runId, String idempotencyKey,
            String workspaceId, String sessionId, String provider, String model) {
        ensureAccount(tenantId, userId);
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id AS \"id\", run_id AS \"run_id\", workspace_id AS \"workspace_id\", "
                        + "session_id AS \"session_id\", status AS \"status\", reserved_micros AS \"reserved_micros\" "
                        + "FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?",
                tenantId, userId, idempotencyKey);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }

        Price price = resolvePrice(provider, model);
        if (price == null) {
            throw new IllegalArgumentException("未配置模型价格：" + provider + "/" + model
                    + "（请在 .env 的 MODEL_PRICES_CNY_PER_MILLION 中设置）");
        }
        long reserved = estimate(price);

        boolean deducted = false;
        for (int attempt = 0; attempt < maxOptimisticRetries; attempt++) {
            BillingAccountSnapshot snapshot = readAccount(tenantId, userId);
            if (snapshot.availableBalanceMicros() < reserved) {
                throw new IllegalStateException("余额不足，请先充值或降低本次任务预算");
            }
            int updated = jdbc.update(
                    "UPDATE billing_accounts "
                            + "SET available_balance_micros = available_balance_micros - ?, "
                            + "    reserved_balance_micros = reserved_balance_micros + ?, "
                            + "    version = version + 1, "
                            + "    updated_at = CURRENT_TIMESTAMP "
                            + "WHERE tenant_id = ? AND user_id = ? AND version = ? AND available_balance_micros >= ?",
                    reserved, reserved, tenantId, userId, snapshot.version(), reserved);
            if (updated == 1) {
                deducted = true;
                break;
            }
        }
        if (!deducted) {
            throw new IllegalStateException("账户余额并发冲突，请重试");
        }

        String reservationId = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO billing_reservations("
                        + "id, tenant_id, user_id, run_id, idempotency_key, workspace_id, session_id, "
                        + "provider, model, input_rate_cny_per_million, output_rate_cny_per_million, reserved_micros"
                        + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                reservationId, tenantId, userId, runId, idempotencyKey, workspaceId, sessionId,
                provider, model, price.input(), price.output(), reserved);
        jdbc.update(
                "INSERT INTO billing_ledger("
                        + "id, tenant_id, user_id, reservation_id, entry_type, idempotency_key, "
                        + "available_delta_micros, reserved_delta_micros, amount_micros, details"
                        + ") VALUES (?, ?, ?, ?, 'RESERVE', ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), tenantId, userId, reservationId, "reserve:" + idempotencyKey,
                -reserved, reserved, reserved, "conservative token budget");
        return Map.of(
                "id", reservationId,
                "run_id", runId,
                "status", "RESERVED",
                "reserved_micros", reserved);
    }

    /**
     * Releases a pending reservation back to available balance exactly once (idempotent).
     */
    public void release(String tenantId, String userId, String runId, String reason) {
        lockService.executeWithLockVoid(accountLockKey(tenantId, userId), () ->
                txTemplate.executeWithoutResult(txStatus -> releaseInternal(tenantId, userId, runId, reason)));
    }

    private void releaseInternal(String tenantId, String userId, String runId, String reason) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id AS \"id\", reserved_micros AS \"reserved_micros\", status AS \"status\" "
                        + "FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND run_id = ?",
                tenantId, userId, runId);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.get(0);
        String status = SqlRowUtils.getString(row, "status");
        if (!"RESERVED".equals(status) && !"RECONCILING".equals(status)) {
            return;
        }
        String reservationId = SqlRowUtils.getString(row, "id");
        long amount = SqlRowUtils.getLong(row, "reserved_micros");

        int transitioned = jdbc.update(
                "UPDATE billing_reservations SET status = 'RELEASED', settled_at = CURRENT_TIMESTAMP "
                        + "WHERE id = ? AND status IN ('RESERVED', 'RECONCILING')",
                reservationId);
        if (transitioned != 1) {
            return;
        }

        boolean released = false;
        for (int attempt = 0; attempt < maxOptimisticRetries; attempt++) {
            BillingAccountSnapshot snapshot = readAccount(tenantId, userId);
            int updated = jdbc.update(
                    "UPDATE billing_accounts "
                            + "SET available_balance_micros = available_balance_micros + ?, "
                            + "    reserved_balance_micros = reserved_balance_micros - ?, "
                            + "    version = version + 1, "
                            + "    updated_at = CURRENT_TIMESTAMP "
                            + "WHERE tenant_id = ? AND user_id = ? AND version = ? AND reserved_balance_micros >= ?",
                    amount, amount, tenantId, userId, snapshot.version(), amount);
            if (updated == 1) {
                released = true;
                break;
            }
        }
        if (!released) {
            throw new IllegalStateException("Release optimistic lock conflict for run " + runId);
        }

        jdbc.update(
                "INSERT INTO billing_ledger("
                        + "id, tenant_id, user_id, reservation_id, entry_type, idempotency_key, "
                        + "available_delta_micros, reserved_delta_micros, amount_micros, details"
                        + ") VALUES (?, ?, ?, ?, 'RELEASE', ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), tenantId, userId, reservationId, "release:" + runId,
                amount, -amount, amount, reason == null ? "run failed" : reason);
    }

    /**
     * Settles exact token usage against a reservation (refund excess or debit shortage) using optimistic locking.
     */
    public void settle(String tenantId, String userId, String runId, Map<String, Object> usage) {
        lockService.executeWithLockVoid(accountLockKey(tenantId, userId), () ->
                txTemplate.executeWithoutResult(txStatus -> settleInternal(tenantId, userId, runId, usage)));
    }

    private void settleInternal(String tenantId, String userId, String runId, Map<String, Object> usage) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id AS \"id\", reserved_micros AS \"reserved_micros\", status AS \"status\", "
                        + "provider AS \"provider\", model AS \"model\", "
                        + "input_rate_cny_per_million AS \"input_rate_cny_per_million\", "
                        + "output_rate_cny_per_million AS \"output_rate_cny_per_million\" "
                        + "FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND run_id = ?",
                tenantId, userId, runId);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.get(0);
        String status = SqlRowUtils.getString(row, "status");
        if (!"RESERVED".equals(status) && !"RECONCILING".equals(status)) {
            return;
        }
        String reservationId = SqlRowUtils.getString(row, "id");
        long reserved = SqlRowUtils.getLong(row, "reserved_micros");
        long input = number(usage.get("input_tokens"));
        long output = number(usage.get("output_tokens"));
        String origProvider = SqlRowUtils.getString(row, "provider");
        String origModel = SqlRowUtils.getString(row, "model");
        String servedProvider = usage.get("served_provider") != null ? String.valueOf(usage.get("served_provider")) : origProvider;
        String servedModel = usage.get("served_model") != null ? String.valueOf(usage.get("served_model")) : origModel;

        Price price = new Price(
                SqlRowUtils.getBigDecimal(row, "input_rate_cny_per_million"),
                SqlRowUtils.getBigDecimal(row, "output_rate_cny_per_million"));
        if (!servedProvider.equals(origProvider) || !servedModel.equals(origModel)) {
            Price fallbackPrice = resolvePrice(servedProvider, servedModel);
            if (fallbackPrice != null) {
                price = fallbackPrice;
            }
        }

        if (!Boolean.TRUE.equals(usage.get("precise"))) {
            jdbc.update(
                    "UPDATE billing_reservations SET status = 'RECONCILING', served_provider = ?, served_model = ?, "
                            + "actual_input_tokens = ?, actual_output_tokens = ? WHERE id = ?",
                    servedProvider, servedModel, input, output, reservationId);
            return;
        }

        long actual = cost(price, input, output);
        long shortage = Math.max(0, actual - reserved);
        long refund = Math.max(0, reserved - actual);

        boolean settledAccount = false;
        boolean unaffordable = false;
        for (int attempt = 0; attempt < maxOptimisticRetries; attempt++) {
            BillingAccountSnapshot snapshot = readAccount(tenantId, userId);
            if (snapshot.availableBalanceMicros() < shortage) {
                unaffordable = true;
                break;
            }
            int updated = jdbc.update(
                    "UPDATE billing_accounts "
                            + "SET reserved_balance_micros = reserved_balance_micros - ?, "
                            + "    available_balance_micros = available_balance_micros + ?, "
                            + "    version = version + 1, "
                            + "    updated_at = CURRENT_TIMESTAMP "
                            + "WHERE tenant_id = ? AND user_id = ? AND version = ? "
                            + "  AND reserved_balance_micros >= ? AND available_balance_micros >= ?",
                    reserved, refund - shortage, tenantId, userId, snapshot.version(), reserved, shortage);
            if (updated == 1) {
                settledAccount = true;
                break;
            }
        }

        if (unaffordable || !settledAccount) {
            jdbc.update(
                    "UPDATE billing_reservations SET status = 'RECONCILING', served_provider = ?, served_model = ?, "
                            + "actual_input_tokens = ?, actual_output_tokens = ?, actual_cost_micros = ? WHERE id = ?",
                    servedProvider, servedModel, input, output, actual, reservationId);
            return;
        }

        jdbc.update(
                "UPDATE billing_reservations SET status = 'SETTLED', served_provider = ?, served_model = ?, "
                        + "actual_input_tokens = ?, actual_output_tokens = ?, actual_cost_micros = ?, "
                        + "settled_at = CURRENT_TIMESTAMP WHERE id = ?",
                servedProvider, servedModel, input, output, actual, reservationId);
        jdbc.update(
                "INSERT INTO usage_records("
                        + "run_id, reservation_id, tenant_id, user_id, workspace_id, session_id, "
                        + "provider, model, input_tokens, output_tokens, total_tokens, cost_micros, status, usage_precise"
                        + ") SELECT run_id, id, tenant_id, user_id, workspace_id, session_id, ?, ?, ?, ?, ?, ?, 'SETTLED', ? "
                        + "FROM billing_reservations WHERE id = ?",
                servedProvider, servedModel, input, output, input + output, actual, true, reservationId);
        jdbc.update(
                "INSERT INTO billing_ledger("
                        + "id, tenant_id, user_id, reservation_id, entry_type, idempotency_key, "
                        + "available_delta_micros, reserved_delta_micros, amount_micros, details"
                        + ") VALUES (?, ?, ?, ?, 'SETTLE', ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), tenantId, userId, reservationId, "settle:" + runId,
                refund - shortage, -reserved, actual, "actual token usage (" + servedProvider + "/" + servedModel + ")");
    }

    public Map<String, Object> topUp(String tenantId, String userId, long amountFen, String idempotencyKey) {
        if (!mockTopupEnabled) {
            throw new IllegalStateException("模拟充值未启用；请配置真实支付或启用开发模拟充值");
        }
        if (amountFen <= 0 || amountFen > 1_000_000) {
            throw new IllegalArgumentException("充值金额必须为 1 到 1000000 分");
        }
        return lockService.executeWithLock(accountLockKey(tenantId, userId), () ->
                txTemplate.execute(txStatus -> topUpInternal(tenantId, userId, amountFen, idempotencyKey)));
    }

    private Map<String, Object> topUpInternal(String tenantId, String userId, long amountFen, String idempotencyKey) {
        ensureAccount(tenantId, userId);
        List<Map<String, Object>> prior = jdbc.queryForList(
                "SELECT id AS \"id\", amount_fen AS \"amount_fen\", status AS \"status\" "
                        + "FROM billing_topups WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?",
                tenantId, userId, idempotencyKey);
        if (!prior.isEmpty()) {
            return prior.get(0);
        }
        long micros = amountFen * 10_000L;
        boolean credited = false;
        for (int attempt = 0; attempt < maxOptimisticRetries; attempt++) {
            BillingAccountSnapshot snapshot = readAccount(tenantId, userId);
            int updated = jdbc.update(
                    "UPDATE billing_accounts SET available_balance_micros = available_balance_micros + ?, "
                            + "version = version + 1, updated_at = CURRENT_TIMESTAMP "
                            + "WHERE tenant_id = ? AND user_id = ? AND version = ?",
                    micros, tenantId, userId, snapshot.version());
            if (updated == 1) {
                credited = true;
                break;
            }
        }
        if (!credited) {
            throw new IllegalStateException("充值并发冲突，请重试");
        }
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO billing_topups(id, tenant_id, user_id, idempotency_key, amount_fen, status) "
                        + "VALUES (?, ?, ?, ?, ?, 'SIMULATED')",
                id, tenantId, userId, idempotencyKey, amountFen);
        jdbc.update(
                "INSERT INTO billing_ledger("
                        + "id, tenant_id, user_id, entry_type, idempotency_key, "
                        + "available_delta_micros, reserved_delta_micros, amount_micros, details"
                        + ") VALUES (?, ?, ?, 'TOPUP', ?, ?, 0, ?, ?)",
                UUID.randomUUID().toString(), tenantId, userId, "topup:" + idempotencyKey,
                micros, micros, "开发模式模拟充值");
        return Map.of("id", id, "amount_fen", amountFen, "status", "SIMULATED");
    }

    public Map<String, Object> account(String tenantId, String userId) {
        ensureAccount(tenantId, userId);
        BillingAccountSnapshot snap = readAccount(tenantId, userId);
        double available = snap.availableBalanceMicros() / 1_000_000.0;
        double reserved = snap.reservedBalanceMicros() / 1_000_000.0;
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("available_balance", available);
        map.put("reserved_balance", reserved);
        map.put("total_balance", (snap.availableBalanceMicros() + snap.reservedBalanceMicros()) / 1_000_000.0);
        map.put("available_balance_micros", snap.availableBalanceMicros());
        map.put("reserved_balance_micros", snap.reservedBalanceMicros());
        map.put("version", snap.version());
        return map;
    }

    public Map<String, Object> runBilling(String tenantId, String userId, String runId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status AS \"status\", reserved_micros / 1000000.0 AS \"reserved\", "
                        + "actual_cost_micros / 1000000.0 AS \"actual_cost\", "
                        + "actual_input_tokens AS \"input_tokens\", actual_output_tokens AS \"output_tokens\", "
                        + "provider AS \"provider\", model AS \"model\", "
                        + "COALESCE(served_provider, provider) AS \"served_provider\", "
                        + "COALESCE(served_model, model) AS \"served_model\" "
                        + "FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND run_id = ?",
                tenantId, userId, runId);
        if (rows.isEmpty()) {
            return Map.of("status", "UNRESERVED");
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.putAll(account(tenantId, userId));
        return result;
    }

    /**
     * Token Cost Dashboard payload: balance/frozen/available, 14-day daily usage,
     * per-model breakdown, recent 30 usage records, and recent 30 ledger items.
     */
    public Map<String, Object> usage(String tenantId, String userId) {
        Map<String, Object> result = new LinkedHashMap<>(account(tenantId, userId));
        result.put("currency", "CNY");
        result.put("simulated_topup", mockTopupEnabled);

        Long totalInput = jdbc.queryForObject(
                "SELECT COALESCE(SUM(input_tokens), 0) FROM usage_records WHERE tenant_id = ? AND user_id = ?",
                Long.class, tenantId, userId);
        Long totalOutput = jdbc.queryForObject(
                "SELECT COALESCE(SUM(output_tokens), 0) FROM usage_records WHERE tenant_id = ? AND user_id = ?",
                Long.class, tenantId, userId);
        Double totalCost = jdbc.queryForObject(
                "SELECT COALESCE(SUM(cost_micros), 0) / 1000000.0 FROM usage_records WHERE tenant_id = ? AND user_id = ?",
                Double.class, tenantId, userId);
        Integer pendingRecon = jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND status = 'RECONCILING'",
                Integer.class, tenantId, userId);

        long inTok = totalInput != null ? totalInput : 0L;
        long outTok = totalOutput != null ? totalOutput : 0L;
        result.put("total_input_tokens", inTok);
        result.put("total_output_tokens", outTok);
        result.put("total_tokens", inTok + outTok);
        result.put("total_cost", totalCost != null ? totalCost : 0.0);
        result.put("pending_reconciliation", pendingRecon != null ? pendingRecon : 0);

        List<Map<String, Object>> daily = jdbc.queryForList(
                "SELECT CAST(created_at AS DATE) AS \"usage_day\", "
                        + "SUM(input_tokens) AS \"input_tokens\", "
                        + "SUM(output_tokens) AS \"output_tokens\", "
                        + "SUM(total_tokens) AS \"total_tokens\", "
                        + "SUM(cost_micros) / 1000000.0 AS \"cost\", "
                        + "SUM(cost_micros) / 1000000.0 AS \"cost_cny\", "
                        + "COUNT(*) AS \"run_count\" "
                        + "FROM usage_records WHERE tenant_id = ? AND user_id = ? "
                        + "GROUP BY CAST(created_at AS DATE) ORDER BY CAST(created_at AS DATE) DESC LIMIT 14",
                tenantId, userId);
        result.put("daily", daily);

        List<Map<String, Object>> byModel = jdbc.queryForList(
                "SELECT provider AS \"provider\", model AS \"model\", "
                        + "SUM(input_tokens) AS \"input_tokens\", "
                        + "SUM(output_tokens) AS \"output_tokens\", "
                        + "SUM(total_tokens) AS \"total_tokens\", "
                        + "SUM(cost_micros) / 1000000.0 AS \"cost\", "
                        + "SUM(cost_micros) / 1000000.0 AS \"cost_cny\", "
                        + "COUNT(*) AS \"run_count\" "
                        + "FROM usage_records WHERE tenant_id = ? AND user_id = ? "
                        + "GROUP BY provider, model ORDER BY SUM(cost_micros) DESC, SUM(total_tokens) DESC",
                tenantId, userId);
        result.put("by_model", byModel);

        List<Map<String, Object>> recent = jdbc.queryForList(
                "SELECT run_id AS \"run_id\", created_at AS \"created_at\", provider AS \"provider\", "
                        + "model AS \"model\", input_tokens AS \"input_tokens\", output_tokens AS \"output_tokens\", "
                        + "total_tokens AS \"total_tokens\", cost_micros / 1000000.0 AS \"cost\", "
                        + "cost_micros / 1000000.0 AS \"cost_cny\", status AS \"status\" "
                        + "FROM usage_records WHERE tenant_id = ? AND user_id = ? ORDER BY created_at DESC LIMIT 30",
                tenantId, userId);
        result.put("recent", recent);

        List<Map<String, Object>> ledger = jdbc.queryForList(
                "SELECT id AS \"id\", entry_type AS \"entry_type\", reservation_id AS \"reservation_id\", "
                        + "available_delta_micros / 1000000.0 AS \"available_delta_cny\", "
                        + "reserved_delta_micros / 1000000.0 AS \"reserved_delta_cny\", "
                        + "amount_micros / 1000000.0 AS \"amount_cny\", "
                        + "details AS \"details\", created_at AS \"created_at\" "
                        + "FROM billing_ledger WHERE tenant_id = ? AND user_id = ? ORDER BY created_at DESC LIMIT 30",
                tenantId, userId);
        result.put("ledger", ledger);
        return result;
    }

    private long number(Object value) {
        return value instanceof Number n ? Math.max(0, n.longValue()) : 0L;
    }
}
