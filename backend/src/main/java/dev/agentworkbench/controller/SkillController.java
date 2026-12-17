package dev.agentworkbench.controller;

import java.util.List;
import java.util.Map;

import dev.agentworkbench.dto.ApiDtos.CreateSkillRequest;
import dev.agentworkbench.dto.ApiDtos.ToggleSkillRequest;
import dev.agentworkbench.dto.ApiDtos.UpdateSkillRequest;
import dev.agentworkbench.security.JwtAuthenticationFilter;
import dev.agentworkbench.security.TenantContextResolver;
import dev.agentworkbench.service.SkillService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/skills")
public class SkillController {
    private final SkillService skillService;
    private final TenantContextResolver tenantResolver;

    public SkillController(SkillService skillService, TenantContextResolver tenantResolver) {
        this.skillService = skillService;
        this.tenantResolver = tenantResolver;
    }

    @GetMapping
    public List<Map<String, Object>> list(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return skillService.list(tenantId);
    }

    @PostMapping("/{slug}/install")
    public Map<String, Object> install(
            @PathVariable String slug,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return skillService.installBuiltIn(tenantId, slug);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestBody CreateSkillRequest body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return skillService.create(tenantId, body);
    }

    @PutMapping("/{idOrSlug}")
    public Map<String, Object> update(
            @PathVariable String idOrSlug,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestBody UpdateSkillRequest body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return skillService.update(tenantId, idOrSlug, body);
    }

    @PatchMapping("/{idOrSlug}/toggle")
    public Map<String, Object> toggle(
            @PathVariable String idOrSlug,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestBody(required = false) ToggleSkillRequest body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        boolean enabled = body != null && Boolean.TRUE.equals(body.enabled());
        return skillService.toggle(tenantId, idOrSlug, enabled);
    }

    @DeleteMapping("/{idOrSlug}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(
            @PathVariable String idOrSlug,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        skillService.delete(tenantId, idOrSlug);
    }
}
