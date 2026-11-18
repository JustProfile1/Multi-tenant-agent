package dev.agentworkbench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
public class WorkbenchController {
    private final JdbcTemplate jdbc;
    private final AiRuntimeClient ai;
    private final BillingService billing;
    private final Path workspaceRoot;
    @Value("${billing.mock-topup-enabled:false}")
    private boolean mockTopupEnabled;

    public WorkbenchController(JdbcTemplate jdbc, AiRuntimeClient ai, BillingService billing,
                               @Value("${workspaces.root:../.data/workspaces}") String workspaceRoot) {
        this.jdbc = jdbc;
        this.ai = ai;
        this.billing = billing;
        this.workspaceRoot = Path.of(workspaceRoot).toAbsolutePath().normalize();
    }

    @GetMapping("/workspaces")
    public List<Map<String, Object>> workspaces(
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestParam(defaultValue = "false") boolean archived) {
        return jdbc.queryForList("SELECT id AS \"id\", name AS \"name\", created_at AS \"created_at\", archived AS \"archived\" "
                + "FROM workspaces WHERE tenant_id = ? AND archived = ? ORDER BY created_at DESC", tenantId, archived);
    }

    @PostMapping("/workspaces")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createWorkspace(
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestBody Map<String, String> body) {
        String name = body.getOrDefault("name", "").trim();
        if (name.isEmpty() || name.length() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Project name is required");
        }
        if (!tenantId.matches("[A-Za-z0-9_-]{1,80}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid tenant id");
        }
        String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-|-$", "");
        if (slug.isBlank()) slug = "project";
        if (slug.length() > 36) slug = slug.substring(0, 36).replaceAll("-$", "");
        String id = slug + "-" + UUID.randomUUID().toString().substring(0, 8);
        Path folder = workspaceRoot.resolve(tenantId).resolve(id).normalize();
        if (!folder.startsWith(workspaceRoot)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid project path");
        }
        try {
            Files.createDirectories(folder);
        } catch (IOException error) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Could not create project folder", error);
        }
        jdbc.update("INSERT INTO workspaces(id, tenant_id, name, archived) VALUES (?, ?, ?, FALSE)",
                id, tenantId, name);
        return workspaceRow(id, tenantId);
    }

    @PostMapping("/workspaces/{workspaceId}/archive")
    public Map<String, Object> archiveWorkspace(@PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestBody(required = false) Map<String, Boolean> body) {
        requireWorkspace(workspaceId, tenantId);
        boolean archived = body != null && Boolean.TRUE.equals(body.get("archived"));
        jdbc.update("UPDATE workspaces SET archived = ? WHERE id = ? AND tenant_id = ?", archived, workspaceId, tenantId);
        return workspaceRow(workspaceId, tenantId);
    }

    @GetMapping("/workspaces/{workspaceId}/sessions")
    public List<Map<String, Object>> sessions(@PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestParam(defaultValue = "false") boolean archived) {
        requireWorkspace(workspaceId, tenantId);
        return jdbc.queryForList("SELECT id AS \"id\", workspace_id AS \"workspace_id\", title AS \"title\", "
                + "created_at AS \"created_at\", archived AS \"archived\" FROM agent_sessions "
                + "WHERE workspace_id = ? AND tenant_id = ? AND archived = ? ORDER BY created_at DESC",
                workspaceId, tenantId, archived);
    }

    @PostMapping("/sessions/{sessionId}/archive")
    public Map<String, Object> archiveSession(@PathVariable String sessionId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestBody(required = false) Map<String, Boolean> body) {
        requireSession(sessionId, tenantId);
        boolean archived = body != null && Boolean.TRUE.equals(body.get("archived"));
        jdbc.update("UPDATE agent_sessions SET archived = ? WHERE id = ? AND tenant_id = ?", archived, sessionId, tenantId);
        return sessionRow(sessionId, tenantId);
    }

    /** Starts a run in an existing session, or creates the session only when a real message is sent. */
    @PostMapping("/workspaces/{workspaceId}/runs")
    public Map<String, Object> runInWorkspace(@PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestAttribute(value = "authTenantId", required = false) String authTenantId,
            @RequestAttribute(value = "authUserId", required = false) String authUserId,
            @RequestBody Map<String, Object> body) {
        if (authTenantId != null) tenantId = authTenantId;
        requireActiveWorkspace(workspaceId, tenantId);
        requiredMessage(body);
        requiredValue(body, "provider");
        requiredValue(body, "model");
        Map<String, Object> replay = replayRun(tenantId, authUserId, body);
        if (replay != null) return replay;
        String requestedSessionId = stringValue(body.get("session_id"));
        String sessionId;
        if (requestedSessionId == null || requestedSessionId.isBlank() || requestedSessionId.startsWith("draft:")) {
            String message = requiredMessage(body);
            sessionId = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO agent_sessions(id, tenant_id, workspace_id, title, archived) VALUES (?, ?, ?, ?, FALSE)",
                    sessionId, tenantId, workspaceId, titleFromMessage(message));
        } else {
            Map<String, Object> session = requireActiveSession(requestedSessionId, tenantId);
            if (!workspaceId.equals(String.valueOf(session.get("workspace_id")))) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found in this project");
            }
            sessionId = requestedSessionId;
        }
        return startRun(workspaceId, sessionId, tenantId, authUserId, body);
    }

    @PostMapping("/sessions/{sessionId}/runs")
    public Map<String, Object> run(@PathVariable String sessionId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestAttribute(value = "authTenantId", required = false) String authTenantId,
            @RequestAttribute(value = "authUserId", required = false) String authUserId,
            @RequestBody Map<String, Object> body) {
        if (authTenantId != null) tenantId = authTenantId;
        Map<String, Object> replay = replayRun(tenantId, authUserId, body);
        if (replay != null) return replay;
        Map<String, Object> session = requireActiveSession(sessionId, tenantId);
        return startRun(String.valueOf(session.get("workspace_id")), sessionId, tenantId, authUserId, body);
    }

    @PostMapping("/runs/{runId}/approvals/{approvalId}")
    public Map<String, Object> approve(@PathVariable String runId, @PathVariable String approvalId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestAttribute(value = "authTenantId", required = false) String authTenantId,
            @RequestAttribute(value = "authUserId", required = false) String authUserId,
            @RequestBody Map<String, Boolean> body) {
        if (authTenantId != null) tenantId = authTenantId;
        requireRun(runId, tenantId);
        Map<String, Object> result = ai.decideApproval(runId, approvalId, Map.of("tenant_id", tenantId,
                "approved", Boolean.TRUE.equals(body.get("approved"))));
        settleTerminal(tenantId, billing.userKey(authUserId, tenantId), runId, result);
        return result;
    }

    @GetMapping("/runs/{runId}")
    public Map<String, Object> getRun(@PathVariable String runId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestAttribute(value = "authTenantId", required = false) String authTenantId,
            @RequestAttribute(value = "authUserId", required = false) String authUserId) {
        if (authTenantId != null) tenantId = authTenantId;
        requireRun(runId, tenantId);
        Map<String, Object> result = ai.getRun(runId, tenantId);
        settleTerminal(tenantId, billing.userKey(authUserId, tenantId), runId, result);
        return result;
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public List<Map<String, Object>> messages(@PathVariable String sessionId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId) {
        Map<String, Object> session = requireSession(sessionId, tenantId);
        return ai.getMessages(sessionId, String.valueOf(session.get("workspace_id")), tenantId);
    }

    @GetMapping("/models")
    public Map<String, Object> models() {
        return ai.models();
    }

    @GetMapping("/account")
    public Map<String, Object> account(@RequestAttribute(value = "authTenantId", required = false) String tenantId,
            @RequestAttribute(value = "authUserId", required = false) String authUserId) {
        requireBillingUser(tenantId, authUserId);
        return billing.usage(tenantId, authUserId);
    }

    @GetMapping("/account/usage")
    public Map<String, Object> usage(@RequestAttribute(value = "authTenantId", required = false) String tenantId,
            @RequestAttribute(value = "authUserId", required = false) String authUserId) {
        requireBillingUser(tenantId, authUserId);
        return billing.usage(tenantId, authUserId);
    }

    @PostMapping("/account/topups")
    public Map<String, Object> topUp(@RequestAttribute(value = "authTenantId", required = false) String tenantId,
            @RequestAttribute(value = "authUserId", required = false) String authUserId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody Map<String, Object> body) {
        requireBillingUser(tenantId, authUserId);
        if (!mockTopupEnabled) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "模拟充值未启用；接入真实支付后才能充值");
        String key = idempotencyKey == null || idempotencyKey.isBlank() ? UUID.randomUUID().toString() : idempotencyKey;
        Object amount = body.get("amount_fen");
        long fen = amount instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(amount));
        return billing.topUp(tenantId, authUserId, fen, key);
    }

    @GetMapping("/workspaces/{workspaceId}/files")
    public List<Map<String, Object>> files(@PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestParam(defaultValue = "") String path) {
        requireWorkspace(workspaceId, tenantId);
        return ai.listFiles(workspaceId, path, tenantId);
    }

    @GetMapping("/workspaces/{workspaceId}/file")
    public Map<String, Object> file(@PathVariable String workspaceId,
            @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
            @RequestParam String path) {
        requireWorkspace(workspaceId, tenantId);
        return ai.readFile(workspaceId, path, tenantId);
    }

    private Map<String, Object> startRun(String workspaceId, String sessionId, String tenantId, String authUserId,
                                         Map<String, Object> body) {
        String message = requiredMessage(body);
        String runId = UUID.randomUUID().toString();
        String userId = billing.userKey(authUserId, tenantId);
        String idempotencyKey = stringValue(body.get("idempotency_key"));
        if (idempotencyKey == null || idempotencyKey.isBlank()) idempotencyKey = runId;
        Map<String, Object> reservation;
        try {
            reservation = billing.reserve(tenantId, userId, runId, idempotencyKey, workspaceId, sessionId,
                    requiredValue(body, "provider"), requiredValue(body, "model"));
        } catch (IllegalStateException error) {
            throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, error.getMessage(), error);
        } catch (IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage(), error);
        }
        Object existingRun = reservation.getOrDefault("RUN_ID", reservation.get("run_id"));
        if (existingRun != null && !runId.equals(String.valueOf(existingRun))) {
            String existingWorkspace = String.valueOf(reservation.getOrDefault("WORKSPACE_ID", reservation.get("workspace_id")));
            String existingSession = String.valueOf(reservation.getOrDefault("SESSION_ID", reservation.get("session_id")));
            Map<String, Object> replay = new HashMap<>(ai.getRun(String.valueOf(existingRun), tenantId));
            settleTerminal(tenantId, userId, String.valueOf(existingRun), replay);
            replay.put("session_id", existingSession);
            replay.put("workspace_id", existingWorkspace);
            replay.put("session", sessionRow(existingSession, tenantId));
            return replay;
        }
        jdbc.update("INSERT INTO agent_runs(id, tenant_id, workspace_id, session_id) VALUES (?, ?, ?, ?)",
                runId, tenantId, workspaceId, sessionId);
        Map<String, Object> request = new HashMap<>();
        request.put("run_id", runId);
        request.put("tenant_id", tenantId);
        request.put("workspace_id", workspaceId);
        request.put("session_id", sessionId);
        request.put("message", message);
        request.put("provider", requiredValue(body, "provider"));
        request.put("model", requiredValue(body, "model"));
        request.put("reasoning", body.getOrDefault("reasoning", "medium"));
        request.put("access_mode", body.getOrDefault("access_mode", "request_approval"));
        request.put("skill_instructions", jdbc.query("SELECT name, instructions FROM skills WHERE tenant_id = ? AND installed = TRUE ORDER BY updated_at DESC",
                (rs, rowNum) -> Map.of("name", rs.getString("name"), "instructions", rs.getString("instructions")), tenantId));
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
        if (idempotencyKey == null || idempotencyKey.isBlank()) return null;
        String userId = billing.userKey(authUserId, tenantId);
        Map<String, Object> existing = billing.existingRun(tenantId, userId, idempotencyKey);
        if (existing == null) return null;
        String runId = String.valueOf(existing.getOrDefault("RUN_ID", existing.get("run_id")));
        String workspaceId = String.valueOf(existing.getOrDefault("WORKSPACE_ID", existing.get("workspace_id")));
        String sessionId = String.valueOf(existing.getOrDefault("SESSION_ID", existing.get("session_id")));
        Map<String, Object> result = new HashMap<>(ai.getRun(runId, tenantId));
        settleTerminal(tenantId, userId, runId, result);
        result.put("run_id", runId);
        result.put("session_id", sessionId);
        result.put("workspace_id", workspaceId);
        result.put("session", sessionRow(sessionId, tenantId));
        return result;
    }

    private String requiredMessage(Map<String, Object> body) {
        String message = stringValue(body.get("message"));
        if (message == null || message.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Message is required");
        }
        return message.trim();
    }

    private String requiredValue(Map<String, Object> body, String field) {
        String value = stringValue(body.get(field));
        if (value == null || value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " is required");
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

    private void requireBillingUser(String tenantId, String authUserId) {
        if (authUserId == null || authUserId.isBlank() || tenantId == null || tenantId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录后查看账户或充值");
        }
    }

    private void settleTerminal(String tenantId, String userId, String runId, Map<String, Object> result) {
        String status = String.valueOf(result.get("status"));
        if (!"completed".equals(status) && !"failed".equals(status) && !"cancelled".equals(status)) {
            result.put("billing", billing.runBilling(tenantId, userId, runId));
            return;
        }
        // A terminal failure/cancellation is a rollback.  Do not turn a failed
        // request into a bill merely because the runtime happened to return a
        // partial usage object before it stopped.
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
        billing.settle(tenantId, userId, runId, usage);
        result.put("billing", billing.runBilling(tenantId, userId, runId));
    }

    private void requireWorkspace(String id, String tenantId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM workspaces WHERE id = ? AND tenant_id = ?",
                Integer.class, id, tenantId);
        if (count == null || count == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Project not found");
    }

    private void requireActiveWorkspace(String id, String tenantId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM workspaces WHERE id = ? AND tenant_id = ? AND archived = FALSE",
                Integer.class, id, tenantId);
        if (count == null || count == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Active project not found");
    }

    private Map<String, Object> requireSession(String id, String tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id AS \"id\", workspace_id AS \"workspace_id\", "
                + "title AS \"title\", created_at AS \"created_at\", archived AS \"archived\" "
                + "FROM agent_sessions WHERE id = ? AND tenant_id = ?", id, tenantId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found");
        return rows.get(0);
    }

    private Map<String, Object> requireActiveSession(String id, String tenantId) {
        Map<String, Object> session = requireSession(id, tenantId);
        if (Boolean.TRUE.equals(session.get("archived"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Archived session cannot receive messages");
        }
        requireActiveWorkspace(String.valueOf(session.get("workspace_id")), tenantId);
        return session;
    }

    private void requireRun(String id, String tenantId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_runs WHERE id = ? AND tenant_id = ?",
                Integer.class, id, tenantId);
        if (count == null || count == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Run not found");
    }

    private Map<String, Object> workspaceRow(String id, String tenantId) {
        return jdbc.queryForMap("SELECT id AS \"id\", name AS \"name\", created_at AS \"created_at\", archived AS \"archived\" "
                + "FROM workspaces WHERE id = ? AND tenant_id = ?", id, tenantId);
    }

    private Map<String, Object> sessionRow(String id, String tenantId) {
        return jdbc.queryForMap("SELECT id AS \"id\", workspace_id AS \"workspace_id\", title AS \"title\", "
                + "created_at AS \"created_at\", archived AS \"archived\" FROM agent_sessions WHERE id = ? AND tenant_id = ?",
                id, tenantId);
    }
}
