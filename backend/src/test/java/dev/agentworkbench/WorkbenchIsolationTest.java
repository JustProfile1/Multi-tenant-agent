package dev.agentworkbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import dev.agentworkbench.service.AiRuntimeClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:workbench-isolation-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.sql.init.mode=always",
        "app.redis.enabled=false",
        "app.auth.enforce=true",
        "billing.initial-balance-fen=1000",
        "billing.model-prices=openai/gpt-4.1-mini:2:8,self_hosted/*:0:0",
        "workspaces.root=./.data/test-workspaces",
        "ai-runtime.base-url=http://127.0.0.1:9"
})
class WorkbenchIsolationTest {
    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AiRuntimeClient ai;

    @Test
    void unauthenticatedRequestsAreBlockedWhenAuthEnforceIsEnabled() {
        ResponseEntity<String> res = http.exchange(
                "/api/v1/workspaces", HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void omittingTenantHeaderUsesJwtTenantAndNeverFallsBackToLocal() {
        String tokenLocal = registerAndGetToken("local", "local-user");
        String tokenAcme = registerAndGetToken("tenant-acme", "acme-user");

        // Create workspace in "local" tenant
        String localWsId = createWorkspace(bearerHeaders(tokenLocal, "local"), "local-secret-proj");

        // Now call GET /api/v1/workspaces as tenant-acme WITHOUT X-Tenant-Id header!
        HttpHeaders acmeWithoutTenantHeader = new HttpHeaders();
        acmeWithoutTenantHeader.setBearerAuth(tokenAcme);
        ResponseEntity<String> acmeWorkspaces = http.exchange(
                "/api/v1/workspaces", HttpMethod.GET, new HttpEntity<>(acmeWithoutTenantHeader), String.class);
        assertThat(acmeWorkspaces.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(acmeWorkspaces.getBody()).doesNotContain(localWsId);

        // Attempt to read local workspace sessions using acme JWT without X-Tenant-Id header -> MUST be 404!
        ResponseEntity<String> crossAccess = http.exchange(
                "/api/v1/workspaces/" + localWsId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(acmeWithoutTenantHeader), String.class);
        assertThat(crossAccess.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // Attempt to spoof X-Tenant-Id: local with acme JWT -> MUST be 403!
        HttpHeaders spoofed = bearerHeaders(tokenAcme, "local");
        ResponseEntity<String> spoofRes = http.exchange(
                "/api/v1/workspaces", HttpMethod.GET, new HttpEntity<>(spoofed), String.class);
        assertThat(spoofRes.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void workspaceAndSessionsAreIsolatedAndSupportArchiveRestore() {
        String tokenA = registerAndGetToken("tenant-iso-a", "alice-iso");
        String tokenB = registerAndGetToken("tenant-iso-b", "bob-iso");
        HttpHeaders headersA = bearerHeaders(tokenA, "tenant-iso-a");
        HttpHeaders headersB = bearerHeaders(tokenB, "tenant-iso-b");

        String workspaceId = createWorkspace(headersA, "isolation-project");
        ResponseEntity<String> ownSessions = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(headersA), String.class);
        ResponseEntity<String> otherTenantSessions = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(headersB), String.class);
        assertThat(ownSessions.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(otherTenantSessions.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // Send first message (lazy session creation)
        when(ai.startRun(anyMap())).thenReturn(Map.of(
                "run_id", "archive-run", "status", "completed", "message", "ok",
                "usage", Map.of("input_tokens", 100, "output_tokens", 50, "precise", true)));
        ResponseEntity<Map> runResp = http.exchange("/api/v1/workspaces/" + workspaceId + "/runs",
                HttpMethod.POST, new HttpEntity<>(Map.of(
                        "session_id", "draft:" + workspaceId, "message", "First archive message",
                        "provider", "openai", "model", "gpt-4.1-mini"), headersA), Map.class);
        assertThat(runResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        String sessionId = String.valueOf(runResp.getBody().get("session_id"));

        // Archive & restore session
        ResponseEntity<String> archivedSession = http.exchange("/api/v1/sessions/" + sessionId + "/archive",
                HttpMethod.POST, new HttpEntity<>(Map.of("archived", true), headersA), String.class);
        assertThat(archivedSession.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> archivedList = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions?archived=true",
                HttpMethod.GET, new HttpEntity<>(headersA), String.class);
        assertThat(archivedList.getBody()).contains(sessionId);

        // Archive & restore workspace
        http.exchange("/api/v1/workspaces/" + workspaceId + "/archive",
                HttpMethod.POST, new HttpEntity<>(Map.of("archived", true), headersA), String.class);
        ResponseEntity<String> activeList = http.exchange("/api/v1/workspaces",
                HttpMethod.GET, new HttpEntity<>(headersA), String.class);
        assertThat(activeList.getBody()).doesNotContain(workspaceId);

        http.exchange("/api/v1/workspaces/" + workspaceId + "/archive",
                HttpMethod.POST, new HttpEntity<>(Map.of("archived", false), headersA), String.class);
        ResponseEntity<String> restoredList = http.exchange("/api/v1/workspaces",
                HttpMethod.GET, new HttpEntity<>(headersA), String.class);
        assertThat(restoredList.getBody()).contains(workspaceId);
    }

    @Test
    void sseRunStreamRelaysEventsAndSettlesBillingInRealTime() throws Exception {
        String token = registerAndGetToken("tenant-sse", "sse-user");
        HttpHeaders headers = bearerHeaders(token, "tenant-sse");
        String workspaceId = createWorkspace(headers, "sse-proj");

        // Start a run that stays "running" initially
        when(ai.startRun(anyMap())).thenAnswer(inv -> {
            Map<String, Object> req = inv.getArgument(0);
            return Map.of("run_id", req.get("run_id"), "status", "running", "events", List.of());
        });
        ResponseEntity<Map> startResp = http.exchange("/api/v1/workspaces/" + workspaceId + "/runs",
                HttpMethod.POST, new HttpEntity<>(Map.of(
                        "session_id", "draft:" + workspaceId,
                        "message", "Stream hello",
                        "provider", "openai",
                        "model", "gpt-4.1-mini"), headers), Map.class);
        assertThat(startResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        String runId = String.valueOf(startResp.getBody().get("run_id"));

        // Mock upstream Python SSE stream emitting delta + done with precise usage
        String ssePayload = ""
                + "event: step\n"
                + "data: {\"title\":\"正在分析任务\",\"status\":\"running\"}\n\n"
                + "event: delta\n"
                + "data: {\"delta\":\"Hello \",\"ttft_ms\":42}\n\n"
                + "event: done\n"
                + "data: {\"run_id\":\"" + runId + "\",\"status\":\"completed\",\"message\":\"Hello world\","
                + "\"usage\":{\"input_tokens\":500,\"output_tokens\":200,\"total_tokens\":700,\"precise\":true}}\n\n";
        when(ai.openRunStream(eq(runId), eq("tenant-sse")))
                .thenReturn(new ByteArrayInputStream(ssePayload.getBytes(StandardCharsets.UTF_8)));

        HttpHeaders streamHeaders = bearerHeaders(token, "tenant-sse");
        streamHeaders.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));
        ResponseEntity<String> streamResp = http.exchange(
                "/api/v1/runs/" + runId + "/stream", HttpMethod.GET, new HttpEntity<>(streamHeaders), String.class);
        assertThat(streamResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(streamResp.getBody()).contains("event:delta", "Hello ", "event:done", "\"status\":\"SETTLED\"");

        // Verify billing was settled in DB: 500*2 + 200*8 = 2600 micros deducted from 10,000,000
        String status = jdbc.queryForObject(
                "SELECT status FROM billing_reservations WHERE run_id = ?", String.class, runId);
        Long actualCost = jdbc.queryForObject(
                "SELECT actual_cost_micros FROM billing_reservations WHERE run_id = ?", Long.class, runId);
        assertThat(status).isEqualTo("SETTLED");
        assertThat(actualCost).isEqualTo(2600L);
    }

    @Test
    void corsPreflightAllowsIdempotencyKeyAndCrudMethods() {
        HttpHeaders preflight = new HttpHeaders();
        preflight.setOrigin("http://localhost:5173");
        preflight.setAccessControlRequestMethod(HttpMethod.POST);
        preflight.setAccessControlRequestHeaders(List.of(
                "content-type", "authorization", "x-tenant-id", "idempotency-key"));

        ResponseEntity<String> response = http.exchange("/api/v1/account/topups", HttpMethod.OPTIONS,
                new HttpEntity<>(preflight), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getAccessControlAllowHeaders())
                .anyMatch(header -> header.equalsIgnoreCase("Idempotency-Key"));
    }

    private String registerAndGetToken(String tenantId, String username) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Tenant-Id", tenantId);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> res = http.exchange("/api/v1/auth/register", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", username, "password", "strong-pass-123"), headers), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(res.getBody().get("access_token"));
    }

    private HttpHeaders bearerHeaders(String token, String tenantId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        if (tenantId != null) {
            headers.set("X-Tenant-Id", tenantId);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private String createWorkspace(HttpHeaders headers, String name) {
        ResponseEntity<Map> res = http.exchange("/api/v1/workspaces", HttpMethod.POST,
                new HttpEntity<>(Map.of("name", name), headers), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(res.getBody().get("id"));
    }
}
