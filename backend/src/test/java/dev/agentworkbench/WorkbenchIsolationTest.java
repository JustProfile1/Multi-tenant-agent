package dev.agentworkbench;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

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
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:workbench-test;DB_CLOSE_DELAY=-1",
        "spring.sql.init.mode=always",
        "billing.initial-balance-fen=1000",
        "billing.model-prices=openai/gpt-4.1-mini:2:8,self_hosted/*:0:0",
        "workspaces.root=./.data/test-workspaces",
        "ai-runtime.base-url=http://127.0.0.1:9"
})
class WorkbenchIsolationTest {
    @Autowired
    private TestRestTemplate http;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @MockitoBean
    private AiRuntimeClient ai;

    @Test
    void workspaceAndSessionsAreHiddenFromOtherTenant() {
        String workspaceId = createWorkspace("tenant-a");
        HttpHeaders tenantAHeaders = headers("tenant-a");
        ResponseEntity<String> ownSessions = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(tenantAHeaders), String.class);
        ResponseEntity<String> otherTenantSessions = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(headers("tenant-b")), String.class);

        assertThat(ownSessions.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(otherTenantSessions.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void archiveAndRestoreWorkspaceAndSession() {
        String workspaceId = createWorkspace("tenant-archive");
        HttpHeaders headers = headers("tenant-archive");
        String sessionId = sendFirstMessage(workspaceId, headers);

        ResponseEntity<String> archivedSession = http.exchange("/api/v1/sessions/" + sessionId + "/archive",
                HttpMethod.POST, new HttpEntity<>(Map.of("archived", true), headers), String.class);
        assertThat(archivedSession.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> archivedSessionList = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions?archived=true",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(archivedSessionList.getBody()).contains(sessionId);

        http.exchange("/api/v1/sessions/" + sessionId + "/archive", HttpMethod.POST,
                new HttpEntity<>(Map.of("archived", false), headers), String.class);
        ResponseEntity<String> archivedWorkspace = http.exchange("/api/v1/workspaces/" + workspaceId + "/archive",
                HttpMethod.POST, new HttpEntity<>(Map.of("archived", true), headers), String.class);
        assertThat(archivedWorkspace.getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> archivedWorkspaceSessions = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(archivedWorkspaceSessions.getBody()).contains(sessionId);
        ResponseEntity<String> activeWorkspaceList = http.exchange("/api/v1/workspaces",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(activeWorkspaceList.getBody()).doesNotContain(workspaceId);

        http.exchange("/api/v1/workspaces/" + workspaceId + "/archive", HttpMethod.POST,
                new HttpEntity<>(Map.of("archived", false), headers), String.class);
        ResponseEntity<String> restoredWorkspaceList = http.exchange("/api/v1/workspaces",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(restoredWorkspaceList.getBody()).contains(workspaceId);
        ResponseEntity<String> restoredWorkspaceSessions = http.exchange(
                "/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(restoredWorkspaceSessions.getBody()).contains(sessionId);
    }

    @Test
    void firstMessageCreatesSessionButOpeningDraftDoesNotCallCreateEndpoint() {
        String workspaceId = createWorkspace("tenant-draft");
        HttpHeaders headers = headers("tenant-draft");
        when(ai.startRun(anyMap())).thenReturn(Map.of("run_id", "draft-run", "status", "completed", "message", "ok"));

        ResponseEntity<String> beforeSend = http.exchange("/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(beforeSend.getBody()).isEqualTo("[]");

        ResponseEntity<String> emptyMessage = http.exchange("/api/v1/workspaces/" + workspaceId + "/runs",
                HttpMethod.POST, new HttpEntity<>(Map.of("session_id", "draft:" + workspaceId, "message", "  "),
                        jsonHeaders("tenant-draft")), String.class);
        assertThat(emptyMessage.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_sessions WHERE workspace_id = ?", Integer.class,
                workspaceId)).isZero();

        Map<String, Object> request = Map.of("session_id", "draft:" + workspaceId, "message", "First message",
                "provider", "openai", "model", "gpt-4.1-mini", "reasoning", "medium",
                "access_mode", "request_approval");
        ResponseEntity<Map> response = http.exchange("/api/v1/workspaces/" + workspaceId + "/runs",
                HttpMethod.POST, new HttpEntity<>(request, jsonHeaders("tenant-draft")), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsKey("session_id");
        assertThat(response.getBody().get("session").toString()).contains("First message");
        ResponseEntity<String> afterSend = http.exchange("/api/v1/workspaces/" + workspaceId + "/sessions",
                HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(afterSend.getBody()).contains("First message");
    }

    @Test
    void topUpCorsPreflightAllowsIdempotencyKeyHeader() {
        HttpHeaders preflight = new HttpHeaders();
        preflight.setOrigin("http://localhost:5173");
        preflight.setAccessControlRequestMethod(HttpMethod.POST);
        preflight.setAccessControlRequestHeaders(java.util.List.of(
                "content-type", "authorization", "x-tenant-id", "idempotency-key"));

        ResponseEntity<String> response = http.exchange("/api/v1/account/topups", HttpMethod.OPTIONS,
                new HttpEntity<>(preflight), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getAccessControlAllowHeaders())
                .anyMatch(header -> header.equalsIgnoreCase("Idempotency-Key"));
    }

    private String createWorkspace(String tenantId) {
        HttpHeaders headers = headers(tenantId);
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> response = http.exchange(
                "/api/v1/workspaces", HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "isolation-test"), headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(response.getBody().get("id"));
    }

    private String sendFirstMessage(String workspaceId, HttpHeaders headers) {
        when(ai.startRun(anyMap())).thenReturn(Map.of("run_id", "archive-run", "status", "completed", "message", "ok"));
        ResponseEntity<Map> response = http.exchange("/api/v1/workspaces/" + workspaceId + "/runs",
                HttpMethod.POST, new HttpEntity<>(Map.of("session_id", "draft:" + workspaceId, "message", "archive test",
                        "provider", "openai", "model", "gpt-4.1-mini"), jsonHeaders(headers)), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return String.valueOf(response.getBody().get("session_id"));
    }

    private HttpHeaders jsonHeaders(String tenantId) {
        HttpHeaders headers = headers(tenantId);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private HttpHeaders jsonHeaders(HttpHeaders headers) {
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private HttpHeaders headers(String tenantId) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Tenant-Id", tenantId);
        return headers;
    }
}
