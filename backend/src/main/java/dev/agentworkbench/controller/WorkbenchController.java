package dev.agentworkbench.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import dev.agentworkbench.dto.ApiDtos.ApprovalDecisionRequest;
import dev.agentworkbench.dto.ApiDtos.ArchiveRequest;
import dev.agentworkbench.dto.ApiDtos.CreateWorkspaceRequest;
import dev.agentworkbench.exception.ApiException;
import dev.agentworkbench.repository.SqlRowUtils;
import dev.agentworkbench.security.JwtAuthenticationFilter;
import dev.agentworkbench.security.TenantContextResolver;
import dev.agentworkbench.service.AiRuntimeClient;
import dev.agentworkbench.service.BillingService;
import dev.agentworkbench.service.RunStreamService;
import dev.agentworkbench.service.SkillService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1")
public class WorkbenchController {
    private final JdbcTemplate jdbc;
    private final AiRuntimeClient ai;
    private final BillingService billing;
    private final SkillService skillService;
    private final RunStreamService runStreamService;
    private final TenantContextResolver tenantResolver;
    private final Path workspaceRoot;

    public WorkbenchController(
            JdbcTemplate jdbc,
            AiRuntimeClient ai,
            BillingService billing,
            SkillService skillService,
            RunStreamService runStreamService,
            TenantContextResolver tenantResolver,
            @Value("${workspaces.root:../.data/workspaces}") String workspaceRoot) {
        this.jdbc = jdbc;
        this.ai = ai;
        this.billing = billing;
        this.skillService = skillService;
        this.runStreamService = runStreamService;
        this.tenantResolver = tenantResolver;
        this.workspaceRoot = Path.of(workspaceRoot).toAbsolutePath().normalize();
    }

    @GetMapping("/workspaces")
    public List<Map<String, Object>> workspaces(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestParam(defaultValue = "false") boolean archived) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return jdbc.queryForList(
                "SELECT id AS \"id\", name AS \"name\", created_at AS \"created_at\", archived AS \"archived\" "
                        + "FROM workspaces WHERE tenant_id = ? AND archived = ? ORDER BY created_at DESC",
                tenantId, archived);
    }

    @PostMapping("/workspaces")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createWorkspace(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestBody CreateWorkspaceRequest body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        String name = body != null && body.name() != null ? body.name().trim() : "";
        if (name.isEmpty() || name.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_workspace_name", "Project name is required");
        }
        String slug = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-|-$", "");
        if (slug.isBlank()) {
            slug = "project";
        }
        if (slug.length() > 36) {
            slug = slug.substring(0, 36).replaceAll("-$", "");
        }
        String id = slug + "-" + UUID.randomUUID().toString().substring(0, 8);
        Path folder = workspaceRoot.resolve(tenantId).resolve(id).normalize();
        if (!folder.startsWith(workspaceRoot)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_workspace_path", "Invalid project path");
        }
        try {
            Files.createDirectories(folder);
        } catch (IOException error) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "workspace_storage_error",
                    "Could not create project folder", error);
        }
        jdbc.update(
                "INSERT INTO workspaces(id, tenant_id, name, archived) VALUES (?, ?, ?, FALSE)",
                id, tenantId, name);
        return workspaceRow(id, tenantId);
    }

    @PostMapping("/workspaces/{workspaceId}/archive")
    public Map<String, Object> archiveWorkspace(
            @PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestBody(required = false) ArchiveRequest body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireWorkspace(workspaceId, tenantId);
        boolean archived = body != null && Boolean.TRUE.equals(body.archived());
        jdbc.update("UPDATE workspaces SET archived = ? WHERE id = ? AND tenant_id = ?", archived, workspaceId, tenantId);
        return workspaceRow(workspaceId, tenantId);
    }

    @GetMapping("/workspaces/{workspaceId}/sessions")
    public List<Map<String, Object>> sessions(
            @PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestParam(defaultValue = "false") boolean archived) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireWorkspace(workspaceId, tenantId);
        return jdbc.queryForList(
                "SELECT id AS \"id\", workspace_id AS \"workspace_id\", title AS \"title\", "
                        + "created_at AS \"created_at\", archived AS \"archived\" FROM agent_sessions "
                        + "WHERE workspace_id = ? AND tenant_id = ? AND archived = ? ORDER BY created_at DESC",
                workspaceId, tenantId, archived);
    }

    @PostMapping("/sessions/{sessionId}/archive")
    public Map<String, Object> archiveSession(
            @PathVariable String sessionId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestBody(required = false) ArchiveRequest body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireSession(sessionId, tenantId);
        boolean archived = body != null && Boolean.TRUE.equals(body.archived());
        jdbc.update("UPDATE agent_sessions SET archived = ? WHERE id = ? AND tenant_id = ?", archived, sessionId, tenantId);
        return sessionRow(sessionId, tenantId);
    }

    /** Starts a run in an existing session, or creates the session lazily on the first real message. */
    @PostMapping("/workspaces/{workspaceId}/runs")
    public Map<String, Object> runInWorkspace(
            @PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId,
            @RequestBody Map<String, Object> body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireActiveWorkspace(workspaceId, tenantId);
        String message = requiredMessage(body);
        requiredValue(body, "provider");
        requiredValue(body, "model");

        Map<String, Object> replay = replayRun(tenantId, authUserId, body);
        if (replay != null) {
            return replay;
        }
        String requestedSessionId = stringValue(body.get("session_id"));
        String sessionId;
        if (requestedSessionId == null || requestedSessionId.isBlank() || requestedSessionId.startsWith("draft:")) {
            sessionId = UUID.randomUUID().toString();
            jdbc.update(
                    "INSERT INTO agent_sessions(id, tenant_id, workspace_id, title, archived) VALUES (?, ?, ?, ?, FALSE)",
                    sessionId, tenantId, workspaceId, titleFromMessage(message));
        } else {
            Map<String, Object> session = requireActiveSession(requestedSessionId, tenantId);
            if (!workspaceId.equals(SqlRowUtils.getString(session, "workspace_id"))) {
                throw new ApiException(HttpStatus.NOT_FOUND, "session_not_found", "Session not found in this project");
            }
            sessionId = requestedSessionId;
        }
        return startRun(workspaceId, sessionId, tenantId, authUserId, body);
    }

    @PostMapping("/sessions/{sessionId}/runs")
    public Map<String, Object> run(
            @PathVariable String sessionId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId,
            @RequestBody Map<String, Object> body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        Map<String, Object> replay = replayRun(tenantId, authUserId, body);
        if (replay != null) {
            return replay;
        }
        Map<String, Object> session = requireActiveSession(sessionId, tenantId);
        return startRun(SqlRowUtils.getString(session, "workspace_id"), sessionId, tenantId, authUserId, body);
    }

    @GetMapping(value = "/runs/{runId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRun(
            @PathVariable String runId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireRun(runId, tenantId);
        String userId = billing.userKey(authUserId, tenantId);
        return runStreamService.streamRun(runId, tenantId, userId);
    }

    @PostMapping("/runs/{runId}/approvals/{approvalId}")
    public Map<String, Object> approve(
            @PathVariable String runId,
            @PathVariable String approvalId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId,
            @RequestBody ApprovalDecisionRequest body) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireRun(runId, tenantId);
        Map<String, Object> result = new HashMap<>(ai.decideApproval(runId, approvalId, Map.of(
                "tenant_id", tenantId,
                "approved", body != null && Boolean.TRUE.equals(body.approved()))));
        settleTerminal(tenantId, billing.userKey(authUserId, tenantId), runId, result);
        return result;
    }

    @GetMapping("/runs/{runId}")
    public Map<String, Object> getRun(
            @PathVariable String runId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_USER_ID, required = false) String authUserId) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireRun(runId, tenantId);
        Map<String, Object> result = new HashMap<>(ai.getRun(runId, tenantId));
        settleTerminal(tenantId, billing.userKey(authUserId, tenantId), runId, result);
        return result;
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public List<Map<String, Object>> messages(
            @PathVariable String sessionId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        Map<String, Object> session = requireSession(sessionId, tenantId);
        return ai.getMessages(sessionId, SqlRowUtils.getString(session, "workspace_id"), tenantId);
    }

    @GetMapping("/models")
    public Map<String, Object> models(
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId) {
        tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        return ai.models();
    }

    @GetMapping("/workspaces/{workspaceId}/files")
    public List<Map<String, Object>> files(
            @PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestParam(defaultValue = "") String path) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireWorkspace(workspaceId, tenantId);
        return ai.listFiles(workspaceId, path, tenantId);
    }

    @GetMapping("/workspaces/{workspaceId}/file")
    public Map<String, Object> file(
            @PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", required = false) String headerTenantId,
            @RequestAttribute(value = JwtAuthenticationFilter.ATTR_TENANT_ID, required = false) String authTenantId,
            @RequestParam String path) {
        String tenantId = tenantResolver.resolveTenantId(authTenantId, headerTenantId);
        requireWorkspace(workspaceId, tenantId);
        return ai.readFile(workspaceId, path, tenantId);
    }

    private Map<String, Object> startRun(
            String workspaceId, String sessionId, String tenantId, String authUserId, Map<String, Object> body) {
        String message = requiredMessage(body);
        String runId = UUID.randomUUID().toString();
        String userId = billing.userKey(authUserId, tenantId);
        String idempotencyKey = stringValue(body.get("idempotency_key"));
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            idempotencyKey = runId;
        }
        String provider = requiredValue(body, "provider");
        String model = requiredValue(body, "model");

        Map<String, Object> reservation;
        try {
            reservation = billing.reserve(tenantId, userId, runId, idempotencyKey, workspaceId, sessionId, provider, model);
        } catch (IllegalStateException error) {
            throw new ApiException(HttpStatus.PAYMENT_REQUIRED, "insufficient_balance", error.getMessage(), error);
        } catch (IllegalArgumentException error) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_model_price", error.getMessage(), error);
        }

        String existingRun = SqlRowUtils.getString(reservation, "run_id");
        if (existingRun != null && !runId.equals(existingRun)) {
            String existingWorkspace = SqlRowUtils.getString(reservation, "workspace_id");
            String existingSession = SqlRowUtils.getString(reservation, "session_id");
            Map<String, Object> replay = new HashMap<>(ai.getRun(existingRun, tenantId));
            settleTerminal(tenantId, userId, existingRun, replay);
            replay.put("session_id", existingSession);
            replay.put("workspace_id", existingWorkspace);
            replay.put("session", sessionRow(existingSession, tenantId));
            return replay;
        }

        jdbc.update(
                "INSERT INTO agent_runs(id, tenant_id, workspace_id, session_id) VALUES (?, ?, ?, ?)",
                runId, tenantId, workspaceId, sessionId);

        Map<String, Object> request = new HashMap<>();
        request.put("run_id", runId);
        request.put("tenant_id", tenantId);
        request.put("workspace_id", workspaceId);
        request.put("session_id", sessionId);
        request.put("message", message);
        request.put("provider", provider);
        request.put("model", model);
        request.put("reasoning", body.getOrDefault("reasoning", "medium"));
        request.put("access_mode", body.getOrDefault("access_mode", "request_approval"));
        request.put("skill_instructions", skillService.activeSkillsForRun(tenantId));

        Map<String, Object> result;
        try {
            result = new HashMap<>(ai.startRun(request));
        } catch (RuntimeException error) {
            billing.markReconciling(tenantId, userId, runId);
            throw error;
        }
        settleTerminal(tenantId, userId, runId, result);
        result.put("session_id", sessionId);
        result.put("workspace_id", workspaceId);
        result.put("session", sessionRow(sessionId, tenantId));
        return result;
    }

    private Map<String, Object> replayRun(String tenantId, String authUserId, Map<String, Object> body) {
        String idempotencyKey = stringValue(body.get("idempotency_key"));
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String userId = billing.userKey(authUserId, tenantId);
        Map<String, Object> existing = billing.existingRun(tenantId, userId, idempotencyKey);
        if (existing == null) {
            return null;
        }
        String runId = SqlRowUtils.getString(existing, "run_id");
        String workspaceId = SqlRowUtils.getString(existing, "workspace_id");
        String sessionId = SqlRowUtils.getString(existing, "session_id");
        Map<String, Object> result = new HashMap<>(ai.getRun(runId, tenantId));
        settleTerminal(tenantId, userId, runId, result);
        result.put("run_id", runId);
        result.put("session_id", sessionId);
        result.put("workspace_id", workspaceId);
        result.put("session", sessionRow(sessionId, tenantId));
        return result;
    }

    private void settleTerminal(String tenantId, String userId, String runId, Map<String, Object> result) {
        String status = String.valueOf(result.get("status"));
        if (!"completed".equals(status) && !"failed".equals(status) && !"cancelled".equals(status)) {
            result.put("billing", billing.runBilling(tenantId, userId, runId));
            return;
        }
        if ("failed".equals(status) || "cancelled".equals(status)) {
            billing.release(tenantId, userId, runId, "run " + status);
            result.put("billing", billing.runBilling(tenantId, userId, runId));
            return;
        }
        if (!(result.get("usage") instanceof Map<?, ?> rawUsage)) {
            billing.markReconciling(tenantId, userId, runId);
            result.put("billing", billing.runBilling(tenantId, userId, runId));
            return;
        }
        Map<String, Object> usage = new HashMap<>();
        rawUsage.forEach((key, value) -> usage.put(String.valueOf(key), value));
        if (result.get("served_provider") != null) {
            usage.putIfAbsent("served_provider", result.get("served_provider"));
        }
        if (result.get("served_model") != null) {
            usage.putIfAbsent("served_model", result.get("served_model"));
        }
        billing.settle(tenantId, userId, runId, usage);
        result.put("billing", billing.runBilling(tenantId, userId, runId));
    }

    private String requiredMessage(Map<String, Object> body) {
        String message = stringValue(body.get("message"));
        if (message == null || message.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "missing_message", "Message is required");
        }
        return message.trim();
    }

    private String requiredValue(Map<String, Object> body, String field) {
        String value = stringValue(body.get(field));
        if (value == null || value.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "missing_" + field, field + " is required");
        }
        return value.trim();
    }

    private String titleFromMessage(String message) {
        String singleLine = message.replaceAll("\\s+", " ").trim();
        return singleLine.length() <= 40 ? singleLine : singleLine.substring(0, 40) + "…";
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private void requireWorkspace(String id, String tenantId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM workspaces WHERE id = ? AND tenant_id = ?",
                Integer.class, id, tenantId);
        if (count == null || count == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "workspace_not_found", "Project not found");
        }
    }

    private void requireActiveWorkspace(String id, String tenantId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM workspaces WHERE id = ? AND tenant_id = ? AND archived = FALSE",
                Integer.class, id, tenantId);
        if (count == null || count == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "workspace_not_active", "Active project not found");
        }
    }

    private Map<String, Object> requireSession(String id, String tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id AS \"id\", workspace_id AS \"workspace_id\", title AS \"title\", "
                        + "created_at AS \"created_at\", archived AS \"archived\" "
                        + "FROM agent_sessions WHERE id = ? AND tenant_id = ?",
                id, tenantId);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "session_not_found", "Session not found");
        }
        return rows.get(0);
    }

    private Map<String, Object> requireActiveSession(String id, String tenantId) {
        Map<String, Object> session = requireSession(id, tenantId);
        if (SqlRowUtils.getBoolean(session, "archived")) {
            throw new ApiException(HttpStatus.NOT_FOUND, "session_archived", "Archived session cannot receive messages");
        }
        requireActiveWorkspace(SqlRowUtils.getString(session, "workspace_id"), tenantId);
        return session;
    }

    private void requireRun(String id, String tenantId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_runs WHERE id = ? AND tenant_id = ?",
                Integer.class, id, tenantId);
        if (count == null || count == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "run_not_found", "Run not found");
        }
    }

    private Map<String, Object> workspaceRow(String id, String tenantId) {
        return jdbc.queryForMap(
                "SELECT id AS \"id\", name AS \"name\", created_at AS \"created_at\", archived AS \"archived\" "
                        + "FROM workspaces WHERE id = ? AND tenant_id = ?",
                id, tenantId);
    }

    private Map<String, Object> sessionRow(String id, String tenantId) {
        return jdbc.queryForMap(
                "SELECT id AS \"id\", workspace_id AS \"workspace_id\", title AS \"title\", "
                        + "created_at AS \"created_at\", archived AS \"archived\" "
                        + "FROM agent_sessions WHERE id = ? AND tenant_id = ?",
                id, tenantId);
    }
}
