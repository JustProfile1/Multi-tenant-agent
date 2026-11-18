package dev.agentworkbench;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Settles terminal runs even when the browser tab that started them is closed. */
@Component
public class BillingReconciliationScheduler {
    private final BillingService billing;
    private final AiRuntimeClient ai;

    public BillingReconciliationScheduler(BillingService billing, AiRuntimeClient ai) {
        this.billing = billing;
        this.ai = ai;
    }

    @Scheduled(fixedDelayString = "${billing.reconcile-interval-ms:30000}")
    public void reconcilePendingRuns() {
        for (Map<String, Object> reservation : billing.pendingReservations()) {
            String tenantId = value(reservation, "tenant_id");
            String userId = value(reservation, "user_id");
            String runId = value(reservation, "run_id");
            try {
                Map<String, Object> result = ai.getRun(runId, tenantId);
                String status = String.valueOf(result.get("status"));
                if ("failed".equals(status) || "cancelled".equals(status)) {
                    billing.release(tenantId, userId, runId, "run " + status);
                } else if ("completed".equals(status) && result.get("usage") instanceof Map<?, ?> usage) {
                    Map<String, Object> safeUsage = new HashMap<>();
                    usage.forEach((key, item) -> safeUsage.put(String.valueOf(key), item));
                    billing.settle(tenantId, userId, runId, safeUsage);
                } else if ("completed".equals(status) || isOlderThanFiveMinutes(reservation.get("CREATED_AT"))) {
                    billing.markReconciling(tenantId, userId, runId);
                }
            } catch (RuntimeException ignored) {
                if (isOlderThanFiveMinutes(reservation.get("CREATED_AT"))) {
                    billing.markReconciling(tenantId, userId, runId);
                }
            }
        }
    }

    private String value(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null) value = row.get(key.toUpperCase());
        return String.valueOf(value);
    }

    private boolean isOlderThanFiveMinutes(Object created) {
        Instant instant = created instanceof Timestamp timestamp ? timestamp.toInstant() : null;
        return instant != null && instant.isBefore(Instant.now().minusSeconds(300));
    }
}
