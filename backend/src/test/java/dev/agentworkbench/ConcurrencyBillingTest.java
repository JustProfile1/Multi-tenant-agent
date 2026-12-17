package dev.agentworkbench;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import dev.agentworkbench.repository.SqlRowUtils;
import dev.agentworkbench.service.BillingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 200-concurrency stress test proving 0 over-deduction, 0 negative balances,
 * and 0 duplicate billing across DistributedLock + Idempotency + Optimistic Locking.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:concurrency-billing-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.sql.init.mode=always",
        "app.redis.enabled=false",
        "app.redis.lock-wait-ms=15000",
        "app.auth.enforce=false",
        "billing.initial-balance-fen=1000",
        "billing.max-input-tokens=1000",
        "billing.max-output-tokens=1000",
        "billing.max-agent-steps=1",
        "billing.reserve-margin=1.0",
        "billing.model-prices=openai/gpt-4.1-mini:10:10",
        "billing.mock-topup-enabled=true"
})
class ConcurrencyBillingTest {
    @Autowired private BillingService billing;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void twoHundredConcurrentReservationsHaveZeroOverDeductionAndExactFundConservation() throws Exception {
        // Each reservation costs (1000*10 + 1000*10) * 1.0 = 20,000 micros.
        // Give the user exactly 1,000,000 micros (= 50 reservations worth) and launch 200 concurrent threads!
        String tenant = "conc200-" + UUID.randomUUID();
        String user = "stress-user";
        billing.account(tenant, user);
        jdbc.update("UPDATE billing_accounts SET available_balance_micros = 1000000 WHERE tenant_id = ? AND user_id = ?",
                tenant, user);

        int threads = 200;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        AtomicInteger unexpectedErrors = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        billing.reserve(tenant, user, "run-200-" + idx, "idem-200-" + idx,
                                "ws-stress", "sess-stress", "openai", "gpt-4.1-mini");
                        succeeded.incrementAndGet();
                    } catch (IllegalStateException insufficient) {
                        rejected.incrementAndGet();
                    } catch (Throwable other) {
                        unexpectedErrors.incrementAndGet();
                    }
                }));
            }
            ready.await();
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpectedErrors.get()).isZero();
        assertThat(succeeded.get()).isEqualTo(50);
        assertThat(rejected.get()).isEqualTo(150);

        Map<String, Object> account = jdbc.queryForMap(
                "SELECT available_balance_micros, reserved_balance_micros, version FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                tenant, user);
        long available = SqlRowUtils.getLong(account, "available_balance_micros");
        long reserved = SqlRowUtils.getLong(account, "reserved_balance_micros");
        assertThat(available).isEqualTo(0L);
        assertThat(reserved).isEqualTo(1_000_000L);
        assertThat(SqlRowUtils.getLong(account, "version")).isEqualTo(50L);

        Integer reservationRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_reservations WHERE tenant_id = ? AND user_id = ?",
                Integer.class, tenant, user);
        assertThat(reservationRows).isEqualTo(50);
    }

    @Test
    void twoHundredConcurrentIdempotentRetriesAndSettlementsCauseZeroDuplicateBilling() throws Exception {
        String tenant = "idem200-" + UUID.randomUUID();
        String user = "idem-user";
        billing.account(tenant, user);
        jdbc.update("UPDATE billing_accounts SET available_balance_micros = 5000000 WHERE tenant_id = ? AND user_id = ?",
                tenant, user);

        // 200 concurrent threads sharing only 10 distinct idempotency keys (20x duplicate storm per key!)
        int threads = 200;
        int uniqueKeys = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger unexpectedErrors = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<String>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int keyIdx = i % uniqueKeys;
                final int attemptIdx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        Map<String, Object> res = billing.reserve(
                                tenant, user,
                                "run-k" + keyIdx + "-" + attemptIdx,
                                "shared-idem-key-" + keyIdx,
                                "ws-idem", "sess-idem", "openai", "gpt-4.1-mini");
                        return SqlRowUtils.getString(res, "run_id");
                    } catch (Throwable error) {
                        unexpectedErrors.incrementAndGet();
                        return null;
                    }
                }));
            }
            ready.await();
            start.countDown();
            List<String> winningRunIds = new ArrayList<>();
            for (Future<String> f : futures) {
                String runId = f.get();
                if (runId != null && !winningRunIds.contains(runId)) {
                    winningRunIds.add(runId);
                }
            }
            assertThat(unexpectedErrors.get()).isZero();
            assertThat(winningRunIds).hasSize(uniqueKeys);

            // Now fire 200 concurrent duplicate settlements across those 10 winning runs!
            CountDownLatch settleReady = new CountDownLatch(threads);
            CountDownLatch settleStart = new CountDownLatch(1);
            List<Future<?>> settleFutures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                final String targetRunId = winningRunIds.get(i % uniqueKeys);
                settleFutures.add(pool.submit(() -> {
                    settleReady.countDown();
                    try {
                        settleStart.await();
                        billing.settle(tenant, user, targetRunId,
                                Map.of("input_tokens", 300, "output_tokens", 200, "precise", true));
                    } catch (Throwable error) {
                        unexpectedErrors.incrementAndGet();
                    }
                }));
            }
            settleReady.await();
            settleStart.countDown();
            for (Future<?> f : settleFutures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpectedErrors.get()).isZero();
        // Each of the 10 runs costs 300*10 + 200*10 = 5,000 micros => total cost = 50,000 micros!
        Map<String, Object> account = jdbc.queryForMap(
                "SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                tenant, user);
        assertThat(SqlRowUtils.getLong(account, "available_balance_micros")).isEqualTo(5_000_000L - 50_000L);
        assertThat(SqlRowUtils.getLong(account, "reserved_balance_micros")).isZero();

        Integer usageCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM usage_records WHERE tenant_id = ? AND user_id = ?",
                Integer.class, tenant, user);
        assertThat(usageCount).isEqualTo(uniqueKeys);
    }
}
