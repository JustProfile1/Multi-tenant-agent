package dev.agentworkbench;

import static org.assertj.core.api.Assertions.assertThat;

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
        "spring.datasource.url=jdbc:h2:mem:auth-skill-test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.sql.init.mode=always",
        "app.redis.enabled=false",
        "app.auth.enforce=true",
        "workspaces.root=./.data/test-auth-skill",
        "ai-runtime.base-url=http://127.0.0.1:9"
})
class AuthAndSkillTest {
    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AiRuntimeClient ai;

    @Test
    void registrationUsesBcryptAndLoginIssuesJwt() {
        HttpHeaders headers = tenantHeaders("tenant-auth");
        ResponseEntity<Map> register = http.exchange("/api/v1/auth/register", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "alice", "password", "correct-horse"), headers), Map.class);
        assertThat(register.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(String.valueOf(register.getBody().get("access_token"))).isNotBlank();
        String hash = jdbc.queryForObject(
                "SELECT password_hash FROM app_users WHERE tenant_id = ? AND username = ?",
                String.class, "tenant-auth", "alice");
        assertThat(hash).startsWith("$2");

        ResponseEntity<Map> login = http.exchange("/api/v1/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "alice", "password", "correct-horse"), headers), Map.class);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String token = String.valueOf(login.getBody().get("access_token"));
        assertThat(token).contains(".");

        HttpHeaders bearer = tenantHeaders("tenant-auth");
        bearer.setBearerAuth(token);
        ResponseEntity<String> me = http.exchange("/api/v1/auth/me", HttpMethod.GET,
                new HttpEntity<>(bearer), String.class);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody()).contains("alice", "tenant-auth");

        HttpHeaders wrongTenantHeaders = tenantHeaders("tenant-other");
        wrongTenantHeaders.setBearerAuth(token);
        ResponseEntity<String> wrongTenant = http.exchange("/api/v1/auth/me", HttpMethod.GET,
                new HttpEntity<>(wrongTenantHeaders), String.class);
        assertThat(wrongTenant.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void skillsHotRegistrationSupportsFullCrudToggleAndTenantIsolation() {
        String tokenA = registerToken("tenant-skills-a", "skill-user-a");
        String tokenB = registerToken("tenant-skills-b", "skill-user-b");
        HttpHeaders headersA = bearerHeaders(tokenA, "tenant-skills-a");
        HttpHeaders headersB = bearerHeaders(tokenB, "tenant-skills-b");

        // List built-ins
        ResponseEntity<String> builtIns = http.exchange("/api/v1/skills", HttpMethod.GET,
                new HttpEntity<>(headersA), String.class);
        assertThat(builtIns.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(builtIns.getBody()).contains("code-review");

        // Install built-in
        ResponseEntity<Map> install = http.exchange("/api/v1/skills/code-review/install", HttpMethod.POST,
                new HttpEntity<>(headersA), Map.class);
        assertThat(install.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(install.getBody().get("installed")).isEqualTo(true);

        // Create custom skill with JSON Schema & requires_approval
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of("target_env", Map.of("type", "string")),
                "required", List.of("target_env"));
        ResponseEntity<Map> custom = http.exchange("/api/v1/skills", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "name", "发布检查",
                        "slug", "release-check",
                        "description", "发布前检查",
                        "instructions", "检查测试、构建和回滚方案",
                        "parameters_schema", schema,
                        "requires_approval", true), headersA), Map.class);
        assertThat(custom.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(custom.getBody().get("slug")).isEqualTo("release-check");
        assertThat(custom.getBody().get("requires_approval")).isEqualTo(true);
        assertThat(custom.getBody().get("enabled")).isEqualTo(true);

        // Tenant B cannot see Tenant A's custom skill
        ResponseEntity<String> tenantBSkills = http.exchange("/api/v1/skills", HttpMethod.GET,
                new HttpEntity<>(headersB), String.class);
        assertThat(tenantBSkills.getBody()).doesNotContain("release-check");

        // Update custom skill
        ResponseEntity<Map> updated = http.exchange("/api/v1/skills/release-check", HttpMethod.PUT,
                new HttpEntity<>(Map.of("description", "更新后的发布检查"), headersA), Map.class);
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody().get("description")).isEqualTo("更新后的发布检查");

        // Toggle disabled -> enabled
        ResponseEntity<Map> toggledOff = http.exchange("/api/v1/skills/release-check/toggle", HttpMethod.PATCH,
                new HttpEntity<>(Map.of("enabled", false), headersA), Map.class);
        assertThat(toggledOff.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(toggledOff.getBody().get("enabled")).isEqualTo(false);

        // Delete custom skill
        ResponseEntity<Void> deleted = http.exchange("/api/v1/skills/release-check", HttpMethod.DELETE,
                new HttpEntity<>(headersA), Void.class);
        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<String> afterDelete = http.exchange("/api/v1/skills", HttpMethod.GET,
                new HttpEntity<>(headersA), String.class);
        assertThat(afterDelete.getBody()).doesNotContain("release-check");
    }

    private String registerToken(String tenant, String username) {
        HttpHeaders headers = tenantHeaders(tenant);
        ResponseEntity<Map> res = http.exchange("/api/v1/auth/register", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", username, "password", "secret-pass-99"), headers), Map.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return String.valueOf(res.getBody().get("access_token"));
    }

    private HttpHeaders tenantHeaders(String tenant) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Tenant-Id", tenant);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private HttpHeaders bearerHeaders(String token, String tenant) {
        HttpHeaders headers = tenantHeaders(tenant);
        headers.setBearerAuth(token);
        return headers;
    }
}
