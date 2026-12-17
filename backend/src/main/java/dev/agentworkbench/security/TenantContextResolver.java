package dev.agentworkbench.security;

import dev.agentworkbench.exception.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Authoritative multi-tenant boundary resolver.
 * For any authenticated request, the JWT's tenant_id claim ALWAYS takes precedence;
 * omitting X-Tenant-Id NEVER falls back to "local" for an authenticated user.
 */
@Component
public class TenantContextResolver {
    private static final String TENANT_PATTERN = "[A-Za-z0-9_-]{1,80}";
    private final boolean authEnforce;

    public TenantContextResolver(@Value("${app.auth.enforce:${auth.enforce:true}}") boolean authEnforce) {
        this.authEnforce = authEnforce;
    }

    public String resolveTenantId(String authTenantId, String headerTenantId) {
        if (authTenantId != null && !authTenantId.isBlank()) {
            if (headerTenantId != null && !headerTenantId.isBlank() && !headerTenantId.equals(authTenantId)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "tenant_mismatch",
                        "X-Tenant-Id header does not match authenticated JWT tenant");
            }
            validateTenantId(authTenantId);
            return authTenantId;
        }
        if (authEnforce) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "auth_required", "Bearer JWT authentication is required");
        }
        String effective = (headerTenantId == null || headerTenantId.isBlank()) ? "local" : headerTenantId.trim();
        validateTenantId(effective);
        return effective;
    }

    public void validateTenantId(String tenantId) {
        if (tenantId == null || !tenantId.matches(TENANT_PATTERN)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_tenant", "Invalid tenant id");
        }
    }

    public void requireAuthenticatedUser(String authTenantId, String authUserId) {
        if (authTenantId == null || authTenantId.isBlank() || authUserId == null || authUserId.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "auth_required", "请先登录后查看账户或执行该操作");
        }
    }
}
