package dev.agentworkbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.agentworkbench.repository.SqlRowUtils;
import dev.agentworkbench.service.BillingService;
import dev.agentworkbench.service.DistributedLockService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:billing-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.sql.init.mode=always",
        "app.redis.enabled=false",
        "app.auth.enforce=false",
        "billing.initial-balance-fen=1000",
        "billing.model-prices=openai/gpt-4.1-mini:2:8,deepseek/deepseek-chat:1:4",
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

        Map<String, Object> usage = Map.of("input_tokens", 1000, "output_tokens", 100, "precise", true);
        billing.settle(tenant, user, "run-settle", usage);
        billing.settle(tenant, user, "run-settle", usage);

        Map<String, Object> account = jdbc.queryForMap(
                "SELECT available_balance_micros, reserved_balance_micros, version FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                tenant, user);
        assertThat(SqlRowUtils.getLong(account, "available_balance_micros")).isEqualTo(9_997_200L);
        assertThat(SqlRowUtils.getLong(account, "reserved_balance_micros")).isZero();
        assertThat(SqlRowUtils.getLong(account, "version")).isGreaterThanOrEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM usage_records WHERE run_id = ?", Integer.class, "run-settle")).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_ledger WHERE reservation_id = (SELECT id FROM billing_reservations WHERE run_id = ?)",
                Integer.class, "run-settle")).isEqualTo(2);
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

        Map<String, Object> account = jdbc.queryForMap(
                "SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                tenant, user);
        assertThat(SqlRowUtils.getLong(account, "available_balance_micros")).isEqualTo(10_000_000L);
        assertThat(SqlRowUtils.getLong(account, "reserved_balance_micros")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM billing_reservations WHERE run_id = ?", String.class, "run-rollback"))
                .isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM billing_ledger WHERE reservation_id = (SELECT id FROM billing_reservations WHERE run_id = ?)",
                Integer.class, "run-rollback")).isEqualTo(2);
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

        Map<String, Object> account = jdbc.queryForMap(
                "SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                tenant, user);
        assertThat(SqlRowUtils.getLong(account, "available_balance_micros")).isEqualTo(7_200_000L);
        assertThat(SqlRowUtils.getLong(account, "reserved_balance_micros")).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT available_delta_micros FROM billing_ledger WHERE reservation_id = (SELECT id FROM billing_reservations WHERE run_id = ?) AND entry_type = 'SETTLE'",
                Long.class, "run-over-budget")).isEqualTo(-1_636_940L);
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

        Map<String, Object> account = jdbc.queryForMap(
                "SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                tenant, user);
        assertThat(jdbc.queryForObject("SELECT status FROM billing_reservations WHERE run_id = ?", String.class, "run-unaffordable"))
                .isEqualTo("RECONCILING");
        assertThat(SqlRowUtils.getLong(account, "available_balance_micros")).isEqualTo(8_836_940L);
        assertThat(SqlRowUtils.getLong(account, "reserved_balance_micros")).isEqualTo(1_163_060L);
    }

    @Test
    void unknownUsageRemainsReservedUntilReconciliation() {
        String tenant = "unknown-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        billing.reserve(tenant, user, "run-unknown", "idem-unknown", "workspace-a", "session-a",
                "openai", "gpt-4.1-mini");
        billing.settle(tenant, user, "run-unknown", Map.of("input_tokens", 50, "output_tokens", 10, "precise", false));
        assertThat(jdbc.queryForObject("SELECT status FROM billing_reservations WHERE run_id = ?", String.class, "run-unknown"))
                .isEqualTo("RECONCILING");
        assertThat(jdbc.queryForObject(
                "SELECT reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                Long.class, tenant, user)).isEqualTo(1_163_060L);
    }

    @Test
    void simulatedTopUpIsIdempotentAndDashboardIncludesModelBreakdownAndLedger() {
        String tenant = "dash-" + UUID.randomUUID();
        String user = "user-a";
        billing.usage(tenant, user);
        Map<String, Object> first = billing.topUp(tenant, user, 5000, "topup-key");
        Map<String, Object> retry = billing.topUp(tenant, user, 5000, "topup-key");
        assertThat(retry.get("id")).isEqualTo(first.get("id"));

        billing.reserve(tenant, user, "run-m1", "idem-m1", "ws-1", "sess-1", "openai", "gpt-4.1-mini");
        billing.settle(tenant, user, "run-m1", Map.of("input_tokens", 5000, "output_tokens", 500, "precise", true));

        billing.reserve(tenant, user, "run-m2", "idem-m2", "ws-1", "sess-1", "openai", "gpt-4.1-mini");
        billing.settle(tenant, user, "run-m2", Map.of(
                "input_tokens", 2000, "output_tokens", 1000, "precise", true,
                "served_provider", "deepseek", "served_model", "deepseek-chat"));

        Map<String, Object> dashboard = billing.usage(tenant, user);
        assertThat(((Number) dashboard.get("total_input_tokens")).longValue()).isEqualTo(7000L);
        assertThat(((Number) dashboard.get("total_output_tokens")).longValue()).isEqualTo(1500L);
        assertThat(((Number) dashboard.get("total_tokens")).longValue()).isEqualTo(8500L);
        assertThat((List<?>) dashboard.get("by_model")).hasSize(2);
        assertThat((List<?>) dashboard.get("daily")).isNotEmpty();
        assertThat((List<?>) dashboard.get("recent")).hasSize(2);
        assertThat((List<?>) dashboard.get("ledger")).hasSizeGreaterThanOrEqualTo(5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisDistributedLockUsesSetNxPxAndAtomicLuaUnlock() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(Boolean.TRUE);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);

        DistributedLockService lockService = new DistributedLockService(provider, true, 5000L, 1000L);
        assertThat(lockService.isRedisEnabled()).isTrue();
        String result = lockService.executeWithLock("billing:acct:t1:u1", () -> "locked-ok");
        assertThat(result).isEqualTo("locked-ok");

        verify(valueOps).setIfAbsent(anyString(), anyString(), any(Duration.class));
        verify(redisTemplate).execute(any(RedisScript.class), anyList(), any());
    }
}
