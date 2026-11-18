package dev.agentworkbench;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/skills")
public class SkillController {
    private final JdbcTemplate jdbc;

    private static final List<Map<String, String>> BUILT_INS = List.of(
            Map.of("slug", "code-review", "name", "代码审查", "description", "检查正确性、边界条件和安全风险", "instructions", "审查代码时先理解上下文，再按严重程度列出问题、证据和修复建议。"),
            Map.of("slug", "web-research", "name", "联网研究", "description", "搜索资料并整理可核对的来源", "instructions", "需要最新信息时使用联网搜索，区分事实、推断和来源，最后给出简洁结论。"),
            Map.of("slug", "frontend-design", "name", "前端设计", "description", "规划可用、稳定的界面与交互", "instructions", "先检查现有组件和布局，再提出小步可验证的 UI 修改，优先保证可访问性和响应式。"),
            Map.of("slug", "file-organizer", "name", "文件整理", "description", "安全地整理工作区文件", "instructions", "先列出目标文件并说明计划，写入、移动或删除前检查路径、冲突和用户审批要求。")
    );

    public SkillController(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @GetMapping
    public List<Map<String, Object>> list(@RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId) {
        List<Map<String, Object>> installed = jdbc.queryForList("SELECT id AS \"id\", slug AS \"slug\", name AS \"name\", description AS \"description\", instructions AS \"instructions\", source AS \"source\", installed AS \"installed\", created_at AS \"created_at\", updated_at AS \"updated_at\" "
                + "FROM skills WHERE tenant_id = ? AND installed = TRUE ORDER BY updated_at DESC", tenantId);
        var installedSlugs = installed.stream().map(item -> String.valueOf(item.get("slug"))).toList();
        var result = new java.util.ArrayList<Map<String, Object>>();
        for (Map<String, String> builtIn : BUILT_INS) {
            if (!installedSlugs.contains(builtIn.get("slug"))) {
                result.add(Map.of("id", "builtin:" + builtIn.get("slug"), "slug", builtIn.get("slug"),
                        "name", builtIn.get("name"), "description", builtIn.get("description"),
                        "instructions", builtIn.get("instructions"), "source", "builtin", "installed", false));
            }
        }
        result.addAll(installed);
        return result;
    }

    @PostMapping("/{slug}/install")
    public Map<String, Object> install(@PathVariable String slug,
                                       @RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId) {
        Map<String, String> builtIn = BUILT_INS.stream().filter(item -> item.get("slug").equals(slug)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Built-in skill not found"));
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM skills WHERE tenant_id = ? AND slug = ?", Integer.class, tenantId, slug);
        if (exists == null || exists == 0) {
            jdbc.update("INSERT INTO skills(id, tenant_id, slug, name, description, instructions, source, installed) VALUES (?, ?, ?, ?, ?, ?, 'builtin', TRUE)",
                    UUID.randomUUID().toString(), tenantId, slug, builtIn.get("name"), builtIn.get("description"), builtIn.get("instructions"));
        } else {
            jdbc.update("UPDATE skills SET installed = TRUE, updated_at = CURRENT_TIMESTAMP WHERE tenant_id = ? AND slug = ?", tenantId, slug);
        }
        return findInstalled(tenantId, slug);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestHeader(value = "X-Tenant-Id", defaultValue = "local") String tenantId,
                                      @RequestBody Map<String, String> body) {
        String name = clean(body.get("name"));
        String description = clean(body.get("description"));
        String instructions = clean(body.get("instructions"));
        if (name.isBlank() || name.length() > 200 || instructions.isBlank() || instructions.length() > 20_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Skill name and instructions are required");
        }
        String slug = clean(body.get("slug"));
        if (slug.isBlank()) slug = name.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (!slug.matches("[a-z0-9][a-z0-9-]{1,119}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid skill slug");
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM skills WHERE tenant_id = ? AND slug = ?", Integer.class, tenantId, slug);
        if (exists != null && exists > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Skill slug already exists");
        jdbc.update("INSERT INTO skills(id, tenant_id, slug, name, description, instructions, source, installed) VALUES (?, ?, ?, ?, ?, ?, 'custom', TRUE)",
                UUID.randomUUID().toString(), tenantId, slug, name, description, instructions);
        return findInstalled(tenantId, slug);
    }

    private Map<String, Object> findInstalled(String tenantId, String slug) {
        return jdbc.queryForMap("SELECT id AS \"id\", slug AS \"slug\", name AS \"name\", description AS \"description\", instructions AS \"instructions\", source AS \"source\", installed AS \"installed\", created_at AS \"created_at\", updated_at AS \"updated_at\" FROM skills WHERE tenant_id = ? AND slug = ?", tenantId, slug);
    }

    private String clean(String value) { return value == null ? "" : value.trim(); }
}
