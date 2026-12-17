package dev.agentworkbench.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.agentworkbench.dto.ApiDtos.AuthRequest;
import dev.agentworkbench.dto.ApiDtos.AuthResponse;
import dev.agentworkbench.exception.ApiException;
import dev.agentworkbench.repository.SqlRowUtils;
import dev.agentworkbench.security.JwtAuthenticationFilter;
import dev.agentworkbench.security.JwtService;
import dev.agentworkbench.security.TenantContextResolver;
import dev.agentworkbench.service.BillingService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final BillingService billing;
    private final TenantContextResolver tenantResolver;

    public AuthController(
            JdbcTemplate jdbc,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            BillingService billing,
            TenantContextResolver tenantResolver) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.billing = billing;
        this.tenantResolver = tenantResolver;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthResponse register(
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestBody AuthRequest body) {
        String cleanTenant = clean(tenantId).isEmpty() ? "local" : clean(tenantId);
        String username = clean(body != null ? body.username() : null);
        String password = body != null && body.password() != null ? body.password() : "";
        validateCredentials(cleanTenant, username, password);

        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM app_users WHERE tenant_id = ? AND username = ?",
                Integer.class, cleanTenant, username);
        if (exists != null && exists > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "username_exists", "Username already exists");
        }
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO app_users(id, tenant_id, username, password_hash, roles) VALUES (?, ?, ?, ?, ?)",
                id, cleanTenant, username, passwordEncoder.encode(password), "USER");
        billing.account(cleanTenant, id);
        return issueResponse(id, cleanTenant, username, "USER");
    }

    @PostMapping("/login")
    public AuthResponse login(
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestBody AuthRequest body) {
        String cleanTenant = clean(tenantId).isEmpty() ? "local" : clean(tenantId);
        tenantResolver.validateTenantId(cleanTenant);
        String username = clean(body != null ? body.username() : null);
        String password = body != null && body.password() != null ? body.password() : "";

        List<Map<String, Object>> users = jdbc.queryForList(
                "SELECT id AS \"id\", tenant_id AS \"tenant_id\", username AS \"username\", "
                        + "password_hash AS \"password_hash\", roles AS \"roles\" "
                        + "FROM app_users WHERE tenant_id = ? AND username = ?",
                cleanTenant, username);
        if (users.isEmpty() || !passwordEncoder.matches(password, SqlRowUtils.getString(users.get(0), "password_hash"))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Invalid username or password");
        }
        Map<String, Object> user = users.get(0);
        String userId = SqlRowUtils.getString(user, "id");
        String roles = SqlRowUtils.getString(user, "roles");
        billing.account(cleanTenant, userId);
        return issueResponse(userId, cleanTenant, username, roles);
    }

    @GetMapping("/me")
    public Map<String, Object> me(
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String tenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USERNAME, required = false) String username,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String userId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_ROLES, required = false) String roles) {
        if (tenantId == null || username == null || userId == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "not_authenticated", "Not authenticated");
        }
        return Map.of(
                "user_id", userId,
                "tenant_id", tenantId,
                "username", username,
                "roles", roles != null ? roles : "USER");
    }

    private AuthResponse issueResponse(String id, String tenantId, String username, String roles) {
        return new AuthResponse(
                jwtService.issue(id, username, tenantId, roles),
                "Bearer",
                jwtService.getExpirationSeconds(),
                tenantId,
                username,
                roles);
    }

    private void validateCredentials(String tenantId, String username, String password) {
        tenantResolver.validateTenantId(tenantId);
        if (!username.matches("[A-Za-z0-9._-]{3,80}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_username", "Username must be 3-80 characters");
        }
        if (password.length() < 8 || password.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_password", "Password must be 8-200 characters");
        }
    }

    private String clean(String value) {
        return value == null ? "" : value.trim();
    }
}
