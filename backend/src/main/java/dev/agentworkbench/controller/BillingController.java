package dev.agentworkbench.controller;

import java.util.Map;
import java.util.UUID;

import dev.agentworkbench.dto.ApiDtos.TopUpRequest;
import dev.agentworkbench.exception.ApiException;
import dev.agentworkbench.security.JwtAuthenticationFilter;
import dev.agentworkbench.security.TenantContextResolver;
import dev.agentworkbench.service.BillingService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/account")
public class BillingController {
    private final BillingService billing;
    private final TenantContextResolver tenantResolver;
    private final boolean mockTopupEnabled;

    public BillingController(
            BillingService billing,
            TenantContextResolver tenantResolver,
            @Value("${billing.mock-topup-enabled:false}") boolean mockTopupEnabled) {
        this.billing = billing;
        this.tenantResolver = tenantResolver;
        this.mockTopupEnabled = mockTopupEnabled;
    }

    @GetMapping
    public Map<String, Object> account(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId) {
        tenantResolver.requireAuthenticatedUser(authTenantId, authUserId);
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return billing.usage(tenantId, authUserId);
    }

    @GetMapping("/usage")
    public Map<String, Object> usage(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId) {
        tenantResolver.requireAuthenticatedUser(authTenantId, authUserId);
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return billing.usage(tenantId, authUserId);
    }

    @PostMapping("/topups")
    public Map<String, Object> topUp(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody TopUpRequest body) {
        tenantResolver.requireAuthenticatedUser(authTenantId, authUserId);
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        if (!mockTopupEnabled) {
            throw new ApiException(HttpStatus.FORBIDDEN, "mock_topup_disabled", "模拟充值未启用；接入真实支付后才能充值");
        }
        if (body == null || body.amount_fen() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_amount", "amount_fen is required");
        }
        String key = (idempotencyKey == null || idempotencyKey.isBlank())
                ? UUID.randomUUID().toString()
                : idempotencyKey.trim();
        return billing.topUp(tenantId, authUserId, body.amount_fen(), key);
    }
}
