package dev.agentworkbench;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:billing-test;DB_CLOSE_DELAY=-1",
        "spring.sql.init.mode=always",
        "billing.initial-balance-fen=1000",
        "billing.model-prices=openai/gpt-4.1-mini:2:8",
        "billing.mock-topup-enabled=true"
})
class BillingServiceTest {
    @Autowired private BillingService billing;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void settlementChargesActualUsageOnceAndReleasesUnusedReservation() {
        String tenant = "settle-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        billing.reserve(tenant, user, "run-settle", "idem-settle", "workspace-a", "session-a",
                "openai", "gpt-4.1-mini");

        Map<String, Object> usage = Map.of("input_tokens", 1000, "output_tokens", 100,
                "precise", true);
        billing.settle(tenant, user, "run-settle", usage);
        billing.settle(tenant, user, "run-settle", usage);

        Map<String, Object> account = jdbc.queryForMap("SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?", tenant, user);
        assertThat(((Number) account.get("AVAILABLE_BALANCE_MICROS")).longValue()).isEqualTo(9_997_200L);
        assertThat(((Number) account.get("RESERVED_BALANCE_MICROS")).longValue()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM usage_records WHERE run_id = ?", Integer.class, "run-settle")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM billing_ledger WHERE reservation_id = (SELECT id FROM billing_reservations WHERE run_id = ?)", Integer.class, "run-settle")).isEqualTo(2);
    }

    @Test
    void failedRunRollbackReleasesReservationExactlyOnce() {
        String tenant = "rollback-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        billing.reserve(tenant, user, "run-rollback", "idem-rollback", "workspace-a", "session-a",
                "openai", "gpt-4.1-mini");

        billing.release(tenant, user, "run-rollback", "run failed");
        billing.release(tenant, user, "run-rollback", "duplicate failure callback");

        Map<String, Object> account = jdbc.queryForMap("SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?", tenant, user);
        assertThat(((Number) account.get("AVAILABLE_BALANCE_MICROS")).longValue()).isEqualTo(10_000_000L);
        assertThat(((Number) account.get("RESERVED_BALANCE_MICROS")).longValue()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM billing_reservations WHERE run_id = ?", String.class, "run-rollback")).isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM billing_ledger WHERE reservation_id = (SELECT id FROM billing_reservations WHERE run_id = ?)", Integer.class, "run-rollback")).isEqualTo(2);
    }

    @Test
    void overBudgetSettlementUsesAvailableFundsAndNeverCreatesNegativeBalance() {
        String tenant = "over-budget-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        billing.reserve(tenant, user, "run-over-budget", "idem-over-budget", "workspace-a", "session-a",
                "openai", "gpt-4.1-mini");

        billing.settle(tenant, user, "run-over-budget", Map.of(
                "input_tokens", 1_000_000, "output_tokens", 100_000, "precise", true));

        Map<String, Object> account = jdbc.queryForMap("SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?", tenant, user);
        assertThat(((Number) account.get("AVAILABLE_BALANCE_MICROS")).longValue()).isEqualTo(7_200_000L);
        assertThat(((Number) account.get("AVAILABLE_BALANCE_MICROS")).longValue()).isGreaterThanOrEqualTo(0);
        assertThat(((Number) account.get("RESERVED_BALANCE_MICROS")).longValue()).isZero();
        assertThat(jdbc.queryForObject("SELECT available_delta_micros FROM billing_ledger WHERE reservation_id = (SELECT id FROM billing_reservations WHERE run_id = ?) AND entry_type = 'SETTLE'", Long.class, "run-over-budget")).isEqualTo(-1_636_940L);
    }

    @Test
    void settlementBeyondAvailableBalanceStaysPendingForReconciliation() {
        String tenant = "unaffordable-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        billing.reserve(tenant, user, "run-unaffordable", "idem-unaffordable", "workspace-a", "session-a",
                "openai", "gpt-4.1-mini");

        billing.settle(tenant, user, "run-unaffordable", Map.of(
                "input_tokens", 6_000_000, "output_tokens", 0, "precise", true));

        Map<String, Object> account = jdbc.queryForMap("SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?", tenant, user);
        assertThat(jdbc.queryForObject("SELECT status FROM billing_reservations WHERE run_id = ?", String.class, "run-unaffordable")).isEqualTo("RECONCILING");
        assertThat(((Number) account.get("AVAILABLE_BALANCE_MICROS")).longValue()).isEqualTo(8_836_940L);
        assertThat(((Number) account.get("AVAILABLE_BALANCE_MICROS")).longValue()).isGreaterThanOrEqualTo(0);
        assertThat(((Number) account.get("RESERVED_BALANCE_MICROS")).longValue()).isEqualTo(1_163_060L);
    }

    @Test
    void concurrentReservationsCannotSpendTheSameBalanceTwice() throws Exception {
        String tenant = "concurrent-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        jdbc.update("UPDATE billing_accounts SET available_balance_micros = 1500000 WHERE tenant_id = ? AND user_id = ?", tenant, user);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = executor.submit(() -> reserveConcurrently(tenant, user, "run-a", ready, start));
            Future<Boolean> second = executor.submit(() -> reserveConcurrently(tenant, user, "run-b", ready, start));
            ready.await();
            start.countDown();
            assertThat((first.get() ? 1 : 0) + (second.get() ? 1 : 0)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
        Map<String, Object> account = jdbc.queryForMap("SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?", tenant, user);
        assertThat(((Number) account.get("AVAILABLE_BALANCE_MICROS")).longValue()).isGreaterThanOrEqualTo(0);
        assertThat(((Number) account.get("RESERVED_BALANCE_MICROS")).longValue()).isEqualTo(1_163_060L);
    }

    @Test
    void unknownUsageRemainsReservedUntilReconciliation() {
        String tenant = "unknown-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        billing.reserve(tenant, user, "run-unknown", "idem-unknown", "workspace-a", "session-a",
                "openai", "gpt-4.1-mini");
        billing.settle(tenant, user, "run-unknown", Map.of("input_tokens", 50, "output_tokens", 10, "precise", false));
        assertThat(jdbc.queryForObject("SELECT status FROM billing_reservations WHERE run_id = ?", String.class, "run-unknown")).isEqualTo("RECONCILING");
        assertThat(jdbc.queryForObject("SELECT reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?", Long.class, tenant, user)).isEqualTo(1_163_060L);
    }

    @Test
    void simulatedTopUpIsIdempotent() {
        String tenant = "topup-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        Map<String, Object> first = billing.topUp(tenant, user, 5000, "topup-key");
        Map<String, Object> retry = billing.topUp(tenant, user, 5000, "topup-key");
        assertThat(retry.get("id")).isEqualTo(first.get("id"));
        assertThat(((Number) billing.usage(tenant, user).get("available_balance")).doubleValue()).isEqualTo(60.0);
    }

    private boolean reserveConcurrently(String tenant, String user, String runId,
                                        CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        start.await();
        try {
            billing.reserve(tenant, user, runId, "idem-" + runId, "workspace-a", "session-a",
                    "openai", "gpt-4.1-mini");
            return true;
        } catch (IllegalStateException insufficientBalance) {
            return false;
        }
    }
}
