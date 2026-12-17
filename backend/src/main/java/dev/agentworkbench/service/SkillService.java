package dev.agentworkbench.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.dto.ApiDtos.CreateSkillRequest;
import dev.agentworkbench.dto.ApiDtos.UpdateSkillRequest;
import dev.agentworkbench.exception.ApiException;
import dev.agentworkbench.repository.SqlRowUtils;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Hot-registration Skill Registry Service with full tenant-isolated CRUD,
 * JSON Schema validation, approval gating, and Python runtime synchronization.
 */
@Service
public class SkillService {
    private static final List<Map<String, Object>> BUILT_INS = List.of(
            Map.of(
                    "slug", "code-review",
                    "name", "代码审查",
                    "description", "检查正确性、边界条件和安全风险",
                    "instructions", "审查代码时先理解上下文，再按严重程度列出问题、证据和修复建议。",
                    "requires_approval", false),
            Map.of(
                    "slug", "web-research",
                    "name", "联网研究",
                    "description", "搜索资料并整理可核对的来源",
                    "instructions", "需要最新信息时使用联网搜索，区分事实、推断和来源，最后给出简洁结论。",
                    "requires_approval", false),
            Map.of(
                    "slug", "frontend-design",
                    "name", "前端设计",
                    "description", "规划可用、稳定的界面与交互",
                    "instructions", "先检查现有组件和布局，再提出小步可验证的 UI 修改，优先保证可访问性和响应式。",
                    "requires_approval", false),
            Map.of(
                    "slug", "file-organizer",
                    "name", "文件整理",
                    "description", "安全地整理工作区文件",
                    "instructions", "先列出目标文件并说明计划，写入、移动或删除前检查路径、冲突和用户审批要求。",
                    "requires_approval", true)
    );

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AiRuntimeClient aiRuntimeClient;

    public SkillService(JdbcTemplate jdbc, ObjectMapper objectMapper, AiRuntimeClient aiRuntimeClient) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.aiRuntimeClient = aiRuntimeClient;
    }

    public List<Map<String, Object>> list(String tenantId) {
        List<Map<String, Object>> installed = jdbc.queryForList(
                "SELECT id AS \"id\", slug AS \"slug\", name AS \"name\", description AS \"description\", "
                        + "instructions AS \"instructions\", parameters_schema AS \"parameters_schema\", "
                        + "requires_approval AS \"requires_approval\", enabled AS \"enabled\", "
                        + "source AS \"source\", installed AS \"installed\", "
                        + "created_at AS \"created_at\", updated_at AS \"updated_at\" "
                        + "FROM skills WHERE tenant_id = ? AND installed = TRUE ORDER BY updated_at DESC",
                tenantId);
        List<Map<String, Object>> normalizedInstalled = installed.stream().map(this::normalizeRow).toList();
        var installedSlugs = normalizedInstalled.stream().map(item -> String.valueOf(item.get("slug"))).toList();

        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> builtIn : BUILT_INS) {
            String slug = String.valueOf(builtIn.get("slug"));
            if (!installedSlugs.contains(slug)) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", "builtin:" + slug);
                entry.put("slug", slug);
                entry.put("name", builtIn.get("name"));
                entry.put("description", builtIn.get("description"));
                entry.put("instructions", builtIn.get("instructions"));
                entry.put("parameters_schema", null);
                entry.put("requires_approval", builtIn.get("requires_approval"));
                entry.put("enabled", false);
                entry.put("source", "builtin");
                entry.put("installed", false);
                result.add(entry);
            }
        }
        result.addAll(normalizedInstalled);
        return result;
    }

    public Map<String, Object> installBuiltIn(String tenantId, String slug) {
        Map<String, Object> builtIn = BUILT_INS.stream()
                .filter(item -> slug.equals(item.get("slug")))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "skill_not_found", "Built-in skill not found"));
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM skills WHERE tenant_id = ? AND slug = ?",
                Integer.class, tenantId, slug);
        if (exists == null || exists == 0) {
            jdbc.update(
                    "INSERT INTO skills(id, tenant_id, slug, name, description, instructions, parameters_schema, requires_approval, enabled, source, installed) "
                            + "VALUES (?, ?, ?, ?, ?, ?, NULL, ?, TRUE, 'builtin', TRUE)",
                    UUID.randomUUID().toString(), tenantId, slug,
                    builtIn.get("name"), builtIn.get("description"), builtIn.get("instructions"),
                    builtIn.get("requires_approval"));
        } else {
            jdbc.update(
                    "UPDATE skills SET installed = TRUE, enabled = TRUE, updated_at = CURRENT_TIMESTAMP "
                            + "WHERE tenant_id = ? AND slug = ?",
                    tenantId, slug);
        }
        Map<String, Object> skill = findBySlug(tenantId, slug);
        aiRuntimeClient.syncSkillBestEffort(tenantId, skill);
        return skill;
    }

    public Map<String, Object> create(String tenantId, CreateSkillRequest request) {
        String name = clean(request.name());
        String description = clean(request.description());
        String instructions = clean(request.instructions());
        if (name.isBlank() || name.length() > 200 || instructions.isBlank() || instructions.length() > 20_000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_skill", "Skill name and instructions are required");
        }
        String slug = clean(request.slug());
        if (slug.isBlank()) {
            slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        }
        if (!slug.matches("[a-z0-9][a-z0-9-]{1,119}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_slug",
                    "Invalid skill slug (2-120 lowercase alphanumeric/hyphen chars)");
        }
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM skills WHERE tenant_id = ? AND slug = ?",
                Integer.class, tenantId, slug);
        if (exists != null && exists > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "skill_exists", "Skill slug already exists");
        }
        String schemaJson = normalizeParametersSchema(request.parameters_schema());
        boolean requiresApproval = Boolean.TRUE.equals(request.requires_approval());
        boolean enabled = request.enabled() == null || Boolean.TRUE.equals(request.enabled());

        jdbc.update(
                "INSERT INTO skills(id, tenant_id, slug, name, description, instructions, parameters_schema, requires_approval, enabled, source, installed) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'custom', TRUE)",
                UUID.randomUUID().toString(), tenantId, slug, name, description, instructions,
                schemaJson, requiresApproval, enabled);
        Map<String, Object> skill = findBySlug(tenantId, slug);
        aiRuntimeClient.syncSkillBestEffort(tenantId, skill);
        return skill;
    }

    public Map<String, Object> update(String tenantId, String idOrSlug, UpdateSkillRequest request) {
        Map<String, Object> existing = findByIdOrSlug(tenantId, idOrSlug);
        String id = SqlRowUtils.getString(existing, "id");
        String slug = SqlRowUtils.getString(existing, "slug");

        String name = request.name() != null ? clean(request.name()) : SqlRowUtils.getString(existing, "name");
        String description = request.description() != null ? clean(request.description()) : SqlRowUtils.getString(existing, "description");
        String instructions = request.instructions() != null ? clean(request.instructions()) : SqlRowUtils.getString(existing, "instructions");
        if (name == null || name.isBlank() || name.length() > 200 || instructions == null || instructions.isBlank() || instructions.length() > 20_000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_skill", "Skill name and instructions are required");
        }
        String schemaJson = request.parameters_schema() != null
                ? normalizeParametersSchema(request.parameters_schema())
                : SqlRowUtils.getString(existing, "parameters_schema");
        boolean requiresApproval = request.requires_approval() != null
                ? request.requires_approval()
                : SqlRowUtils.getBoolean(existing, "requires_approval");
        boolean enabled = request.enabled() != null
                ? request.enabled()
                : SqlRowUtils.getBoolean(existing, "enabled");

        jdbc.update(
                "UPDATE skills SET name = ?, description = ?, instructions = ?, parameters_schema = ?, "
                        + "requires_approval = ?, enabled = ?, updated_at = CURRENT_TIMESTAMP "
                        + "WHERE id = ? AND tenant_id = ?",
                name, description, instructions, schemaJson, requiresApproval, enabled, id, tenantId);
        Map<String, Object> updated = findBySlug(tenantId, slug);
        if (enabled) {
            aiRuntimeClient.syncSkillBestEffort(tenantId, updated);
        } else {
            aiRuntimeClient.deleteSkillBestEffort(tenantId, slug);
        }
        return updated;
    }

    public Map<String, Object> toggle(String tenantId, String idOrSlug, boolean enabled) {
        Map<String, Object> existing = findByIdOrSlug(tenantId, idOrSlug);
        String id = SqlRowUtils.getString(existing, "id");
        String slug = SqlRowUtils.getString(existing, "slug");
        jdbc.update(
                "UPDATE skills SET enabled = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND tenant_id = ?",
                enabled, id, tenantId);
        Map<String, Object> updated = findBySlug(tenantId, slug);
        if (enabled) {
            aiRuntimeClient.syncSkillBestEffort(tenantId, updated);
        } else {
            aiRuntimeClient.deleteSkillBestEffort(tenantId, slug);
        }
        return updated;
    }

    public void delete(String tenantId, String idOrSlug) {
        Map<String, Object> existing = findByIdOrSlug(tenantId, idOrSlug);
        String id = SqlRowUtils.getString(existing, "id");
        String slug = SqlRowUtils.getString(existing, "slug");
        jdbc.update("DELETE FROM skills WHERE id = ? AND tenant_id = ?", id, tenantId);
        aiRuntimeClient.deleteSkillBestEffort(tenantId, slug);
    }

    /**
     * Returns all enabled and installed skills for injection into the Python execution plane.
     */
    public List<Map<String, Object>> activeSkillsForRun(String tenantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT slug AS \"slug\", name AS \"name\", description AS \"description\", "
                        + "instructions AS \"instructions\", parameters_schema AS \"parameters_schema\", "
                        + "requires_approval AS \"requires_approval\" "
                        + "FROM skills WHERE tenant_id = ? AND installed = TRUE AND enabled = TRUE "
                        + "ORDER BY updated_at DESC",
                tenantId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("slug", SqlRowUtils.getString(row, "slug"));
            item.put("name", SqlRowUtils.getString(row, "name"));
            item.put("description", SqlRowUtils.getString(row, "description"));
            item.put("instructions", SqlRowUtils.getString(row, "instructions"));
            item.put("requires_approval", SqlRowUtils.getBoolean(row, "requires_approval"));
            String schemaStr = SqlRowUtils.getString(row, "parameters_schema");
            if (schemaStr != null && !schemaStr.isBlank()) {
                try {
                    item.put("parameters_schema", objectMapper.readValue(schemaStr, Map.class));
                } catch (Exception ignored) {
                    // Ignore malformed legacy schema
                }
            }
            out.add(item);
        }
        return out;
    }

    private Map<String, Object> findBySlug(String tenantId, String slug) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id AS \"id\", slug AS \"slug\", name AS \"name\", description AS \"description\", "
                        + "instructions AS \"instructions\", parameters_schema AS \"parameters_schema\", "
                        + "requires_approval AS \"requires_approval\", enabled AS \"enabled\", "
                        + "source AS \"source\", installed AS \"installed\", "
                        + "created_at AS \"created_at\", updated_at AS \"updated_at\" "
                        + "FROM skills WHERE tenant_id = ? AND slug = ?",
                tenantId, slug);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "skill_not_found", "Skill not found");
        }
        return normalizeRow(rows.get(0));
    }

    private Map<String, Object> findByIdOrSlug(String tenantId, String idOrSlug) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id AS \"id\", slug AS \"slug\", name AS \"name\", description AS \"description\", "
                        + "instructions AS \"instructions\", parameters_schema AS \"parameters_schema\", "
                        + "requires_approval AS \"requires_approval\", enabled AS \"enabled\", "
                        + "source AS \"source\", installed AS \"installed\", "
                        + "created_at AS \"created_at\", updated_at AS \"updated_at\" "
                        + "FROM skills WHERE tenant_id = ? AND (id = ? OR slug = ?)",
                tenantId, idOrSlug, idOrSlug);
        if (rows.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "skill_not_found", "Skill not found");
        }
        return normalizeRow(rows.get(0));
    }

    private Map<String, Object> normalizeRow(Map<String, Object> raw) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", SqlRowUtils.getString(raw, "id"));
        map.put("slug", SqlRowUtils.getString(raw, "slug"));
        map.put("name", SqlRowUtils.getString(raw, "name"));
        map.put("description", SqlRowUtils.getString(raw, "description"));
        map.put("instructions", SqlRowUtils.getString(raw, "instructions"));
        String schemaStr = SqlRowUtils.getString(raw, "parameters_schema");
        if (schemaStr != null && !schemaStr.isBlank()) {
            try {
                map.put("parameters_schema", objectMapper.readValue(schemaStr, Map.class));
            } catch (Exception ignored) {
                map.put("parameters_schema", schemaStr);
            }
        } else {
            map.put("parameters_schema", null);
        }
        map.put("requires_approval", SqlRowUtils.getBoolean(raw, "requires_approval"));
        map.put("enabled", SqlRowUtils.getBoolean(raw, "enabled"));
        map.put("source", SqlRowUtils.getString(raw, "source"));
        map.put("installed", SqlRowUtils.getBoolean(raw, "installed"));
        map.put("created_at", SqlRowUtils.getIgnoreCase(raw, "created_at"));
        map.put("updated_at", SqlRowUtils.getIgnoreCase(raw, "updated_at"));
        return map;
    }

    private String normalizeParametersSchema(Object rawSchema) {
        if (rawSchema == null) {
            return null;
        }
        try {
            JsonNode node;
            if (rawSchema instanceof String str) {
                if (str.isBlank()) {
                    return null;
                }
                node = objectMapper.readTree(str);
            } else {
                node = objectMapper.valueToTree(rawSchema);
            }
            if (!node.isObject()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_schema",
                        "parameters_schema must be a JSON Schema object");
            }
            if (node.has("type") && !"object".equals(node.get("type").asText())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_schema",
                        "parameters_schema root type must be 'object'");
            }
            return objectMapper.writeValueAsString(node);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception error) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_schema",
                    "parameters_schema is not valid JSON: " + error.getMessage());
        }
    }

    private String clean(String value) {
        return value == null ? "" : value.trim();
    }
}
