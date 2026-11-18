package dev.agentworkbench;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.test.web.client.TestRestTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:auth-skill-test;DB_CLOSE_DELAY=-1",
        "spring.sql.init.mode=always",
        "workspaces.root=./.data/test-auth-skill",
        "ai-runtime.base-url=http://127.0.0.1:9"
})
class AuthAndSkillTest {
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean AiRuntimeClient ai;

    @Test
    void registrationUsesBcryptAndLoginIssuesJwt() {
        HttpHeaders headers = jsonHeaders("tenant-auth");
        ResponseEntity<Map> register = http.exchange("/api/v1/auth/register", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "alice", "password", "correct-horse"), headers), Map.class);
        assertThat(register.getStatusCode().value()).isEqualTo(201);
        assertThat(String.valueOf(register.getBody().get("access_token"))).isNotBlank();
        String hash = jdbc.queryForObject("SELECT password_hash FROM app_users WHERE tenant_id = ? AND username = ?",
                String.class, "tenant-auth", "alice");
        assertThat(hash).startsWith("$2");

        ResponseEntity<Map> login = http.exchange("/api/v1/auth/login", HttpMethod.POST,
                new HttpEntity<>(Map.of("username", "alice", "password", "correct-horse"), headers), Map.class);
        assertThat(login.getStatusCode().value()).isEqualTo(200);
        String token = String.valueOf(login.getBody().get("access_token"));
        assertThat(token).contains(".");

        HttpHeaders bearer = jsonHeaders("tenant-auth");
        bearer.setBearerAuth(token);
        ResponseEntity<String> me = http.exchange("/api/v1/auth/me", HttpMethod.GET,
                new HttpEntity<>(bearer), String.class);
        assertThat(me.getStatusCode().value()).isEqualTo(200);
        assertThat(me.getBody()).contains("alice", "tenant-auth");

        HttpHeaders wrongTenantHeaders = jsonHeaders("tenant-other");
        wrongTenantHeaders.setBearerAuth(token);
        ResponseEntity<String> wrongTenant = http.exchange("/api/v1/auth/me", HttpMethod.GET,
                new HttpEntity<>(wrongTenantHeaders), String.class);
        assertThat(wrongTenant.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void tenantCanInstallBuiltInAndCreateCustomSkill() {
        HttpHeaders headers = jsonHeaders("tenant-skills");
        ResponseEntity<String> builtIns = http.exchange("/api/v1/skills", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
        assertThat(builtIns.getStatusCode().value()).isEqualTo(200);
        assertThat(builtIns.getBody()).contains("code-review");

        ResponseEntity<String> install = http.exchange("/api/v1/skills/code-review/install", HttpMethod.POST,
                new HttpEntity<>(headers), String.class);
        assertThat(install.getStatusCode().value()).isEqualTo(200);
        assertThat(install.getBody()).contains("代码审查");

        ResponseEntity<String> custom = http.exchange("/api/v1/skills", HttpMethod.POST,
                new HttpEntity<>(Map.of("name", "发布检查", "slug", "release-check",
                        "description", "发布前检查", "instructions", "检查测试、构建和回滚方案"), headers), String.class);
        assertThat(custom.getStatusCode().value()).isEqualTo(201);
        assertThat(custom.getBody()).contains("release-check");
    }

    private HttpHeaders jsonHeaders(String tenant) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Tenant-Id", tenant);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
