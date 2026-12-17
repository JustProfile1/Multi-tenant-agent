package dev.agentworkbench.dto;

import java.util.Map;

public final class ApiDtos {
    private ApiDtos() {}

    public record AuthRequest(String username, String password) {}

    public record AuthResponse(
            String access_token,
            String token_type,
            long expires_in,
            String tenant_id,
            String username,
            String roles
    ) {}

    public record CreateWorkspaceRequest(String name) {}

    public record ArchiveRequest(Boolean archived) {}

    public record ApprovalDecisionRequest(Boolean approved) {}

    public record TopUpRequest(Long amount_fen) {}

    public record CreateSkillRequest(
            String name,
            String slug,
            String description,
            String instructions,
            Object parameters_schema,
            Boolean requires_approval,
            Boolean enabled
    ) {}

    public record UpdateSkillRequest(
            String name,
            String description,
            String instructions,
            Object parameters_schema,
            Boolean requires_approval,
            Boolean enabled
    ) {}

    public record ToggleSkillRequest(Boolean enabled) {}

    public record BillingAccountSnapshot(
            String tenantId,
            String userId,
            long availableBalanceMicros,
            long reservedBalanceMicros,
            long version
    ) {}

    public record BillingReservationRecord(
            String id,
            String tenantId,
            String userId,
            String runId,
            String idempotencyKey,
            String workspaceId,
            String sessionId,
            String provider,
            String model,
            String servedProvider,
            String servedModel,
            java.math.BigDecimal inputRateCnyPerMillion,
            java.math.BigDecimal outputRateCnyPerMillion,
            long reservedMicros,
            String status,
            long actualInputTokens,
            long actualOutputTokens,
            long actualCostMicros,
            java.time.Instant createdAt
    ) {}

    public record UserRecord(
            String id,
            String tenantId,
            String username,
            String passwordHash,
            String roles
    ) {}

    public record SkillRecord(
            String id,
            String tenantId,
            String slug,
            String name,
            String description,
            String instructions,
            String parametersSchema,
            boolean requiresApproval,
            boolean enabled,
            String source,
            boolean installed,
            java.time.Instant createdAt,
            java.time.Instant updatedAt
    ) {
        public Map<String, Object> toMap() {
            var map = new java.util.LinkedHashMap<String, Object>();
            map.put("id", id);
            map.put("slug", slug);
            map.put("name", name);
            map.put("description", description);
            map.put("instructions", instructions);
            map.put("parameters_schema", parametersSchema);
            map.put("requires_approval", requiresApproval);
            map.put("enabled", enabled);
            map.put("source", source);
            map.put("installed", installed);
            if (createdAt != null) {
                map.put("created_at", createdAt.toString());
            }
            if (updatedAt != null) {
                map.put("updated_at", updatedAt.toString());
            }
            return map;
        }
    }
}
