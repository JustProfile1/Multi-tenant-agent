package dev.agentworkbench;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final BillingService billing;

    public AuthController(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtService jwtService, BillingService billing) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.billing = billing;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> register(@RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
                                        @RequestBody Map<String, String> body) {
        String username = clean(body.get("username"));
        String password = body.getOrDefault("password", "");
        validateCredentials(tenantId, username, password);
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM app_users WHERE tenant_id = ? AND username = ?",
                Integer.class, tenantId, username);
        if (exists != null && exists > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Username already exists");
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO app_users(id, tenant_id, username, password_hash, roles) VALUES (?, ?, ?, ?, ?)",
                id, tenantId, username, passwordEncoder.encode(password), "USER");
        billing.usage(tenantId, id);
        return tokenResponse(id, tenantId, username, "USER");
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
                                     @RequestBody Map<String, String> body) {
        String username = clean(body.get("username"));
        String password = body.getOrDefault("password", "");
        var users = jdbc.queryForList("SELECT id AS \"id\", tenant_id AS \"tenant_id\", username AS \"username\", password_hash AS \"password_hash\", roles AS \"roles\" FROM app_users WHERE tenant_id = ? AND username = ?",
                tenantId, username);
        if (users.isEmpty() || !passwordEncoder.matches(password, String.valueOf(users.get(0).get("password_hash")))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid username or password");
        }
        var user = users.get(0);
        billing.usage(tenantId, String.valueOf(user.get("id")));
        return tokenResponse(String.valueOf(user.get("id")), tenantId, username, String.valueOf(user.get("roles")));
    }

    @GetMapping("/me")
    public Map<String, Object> me(@RequestAttribute(value = "authTenantId", required = false) String tenantId,
                                  @RequestAttribute(value = "authUsername", required = false) String username,
                                  @RequestAttribute(value = "authUserId", required = false) String userId) {
        if (tenantId == null || username == null || userId == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Not authenticated");
        return Map.of("tenant_id", tenantId, "username", username);
    }

    private Map<String, Object> tokenResponse(String id, String tenantId, String username, String roles) {
        return Map.of("access_token", jwtService.issue(id, username, tenantId, roles), "token_type", "Bearer",
                "expires_in", 86400, "tenant_id", tenantId, "username", username, "roles", roles);
    }

    private void validateCredentials(String tenantId, String username, String password) {
        if (!tenantId.matches("[A-Za-z0-9_-]{1,80}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid tenant id");
        if (!username.matches("[A-Za-z0-9._-]{3,80}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Username must be 3-80 characters");
        if (password.length() < 8 || password.length() > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must be 8-200 characters");
    }

    private String clean(String value) { return value == null ? "" : value.trim(); }
}
