package dev.agentworkbench.service;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import dev.agentworkbench.repository.SqlRowUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Reconciles pending billing reservations (RESERVED -> SETTLED | RELEASED | RECONCILING)
 * even if the browser tab closed or SSE stream disconnected mid-run.
 */
@Component
public class BillingReconciliationScheduler {
    private static final Logger log = LoggerFactory.getLogger(BillingReconciliationScheduler.class);

    private final BillingService billing;
    private final AiRuntimeClient ai;

    public BillingReconciliationScheduler(BillingService billing, AiRuntimeClient ai) {
        this.billing = billing;
        this.ai = ai;
    }

    @Scheduled(fixedDelayString = "${billing.reconcile-interval-ms:30000}")
    public void reconcilePendingRuns() {
        for (Map<String, Object> reservation : billing.pendingReservations()) {
            String tenantId = SqlRowUtils.getString(reservation, "tenant_id");
            String userId = SqlRowUtils.getString(reservation, "user_id");
            String runId = SqlRowUtils.getString(reservation, "run_id");
            Instant createdAt = SqlRowUtils.getInstant(reservation, "created_at");
            try {
                Map<String, Object> result = ai.getRun(runId, tenantId);
                String status = String.valueOf(result.get("status"));
                if ("failed".equals(status) || "cancelled".equals(status)) {
                    billing.release(tenantId, userId, runId, "run " + status);
                } else if ("completed".equals(status) && result.get("usage") instanceof Map<?, ?> usage) {
                    Map<String, Object> safeUsage = new HashMap<>();
                    usage.forEach((key, item) -> safeUsage.put(String.valueOf(key), item));
                    billing.settle(tenantId, userId, runId, safeUsage);
                } else if ("completed".equals(status) || isOlderThanFiveMinutes(createdAt)) {
                    billing.markReconciling(tenantId, userId, runId);
                }
            } catch (RuntimeException error) {
                log.debug("Reconciliation check deferred for run {}: {}", runId, error.getMessage());
                if (isOlderThanFiveMinutes(createdAt)) {
                    billing.markReconciling(tenantId, userId, runId);
                }
            }
        }
    }

    private boolean isOlderThanFiveMinutes(Instant createdAt) {
        return createdAt != null && createdAt.isBefore(Instant.now().minusSeconds(300));
    }
}
