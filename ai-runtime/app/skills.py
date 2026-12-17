from __future__ import annotations

import json
import re
from collections import defaultdict
from dataclasses import dataclass, field
from typing import Any

import jsonschema


SLUG_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{1,119}$")


@dataclass
class SkillDefinition:
    slug: str
    name: str
    description: str
    instructions: str
    parameters_schema: dict[str, Any] | None = None
    requires_approval: bool = False
    enabled: bool = True

    @property
    def tool_name(self) -> str:
        safe = re.sub(r"[^a-z0-9_]+", "_", self.slug.lower().replace("-", "_")).strip("_")
        return f"skill_{safe}"

    def to_tool_definition(self) -> dict[str, Any] | None:
        if not self.parameters_schema or not self.enabled:
            return None
        return {
            "type": "function",
            "function": {
                "name": self.tool_name,
                "description": f"[Skill: {self.name}] {self.description or self.instructions[:180]}",
                "parameters": self.parameters_schema,
            },
        }


class SkillRegistry:
    """
    Tenant-scoped dynamic Skills hot-registration registry with JSON Schema validation.
    Skills without `parameters_schema` act as task-guidance prompt policies;
    Skills WITH `parameters_schema` are dynamically exposed as callable, schema-validated tools
    that honor `requires_approval` HITL gating.
    """

    def __init__(self) -> None:
        self._skills: dict[str, dict[str, SkillDefinition]] = defaultdict(dict)

    @staticmethod
    def validate_schema(schema: dict[str, Any] | None) -> dict[str, Any] | None:
        if schema is None:
            return None
        if not isinstance(schema, dict):
            raise ValueError("parameters_schema must be a JSON object")
        if schema.get("type") not in (None, "object"):
            raise ValueError("parameters_schema root type must be 'object'")
        try:
            jsonschema.Draft202012Validator.check_schema(schema)
        except jsonschema.SchemaError as error:
            raise ValueError(f"Invalid JSON Schema: {error.message}") from error
        normalized = dict(schema)
        normalized.setdefault("type", "object")
        normalized.setdefault("properties", {})
        return normalized

    def register(self, tenant_id: str, raw: dict[str, Any]) -> SkillDefinition:
        slug = str(raw.get("slug", "")).strip().lower()
        if not SLUG_RE.match(slug):
            raise ValueError(f"Invalid skill slug: {slug}")
        name = str(raw.get("name", "")).strip()
        instructions = str(raw.get("instructions", "")).strip()
        if not name or not instructions:
            raise ValueError("Skill name and instructions are required")
        description = str(raw.get("description", "")).strip()
        raw_schema = raw.get("parameters_schema")
        if isinstance(raw_schema, str):
            raw_schema = json.loads(raw_schema) if raw_schema.strip() else None
        validated_schema = self.validate_schema(raw_schema)
        skill = SkillDefinition(
            slug=slug,
            name=name,
            description=description,
            instructions=instructions,
            parameters_schema=validated_schema,
            requires_approval=bool(raw.get("requires_approval", False)),
            enabled=bool(raw.get("enabled", True)),
        )
        self._skills[tenant_id][slug] = skill
        return skill

    def unregister(self, tenant_id: str, slug: str) -> bool:
        return self._skills.get(tenant_id, {}).pop(slug, None) is not None

    def list_skills(self, tenant_id: str, *, enabled_only: bool = True) -> list[SkillDefinition]:
        items = list(self._skills.get(tenant_id, {}).values())
        return [s for s in items if s.enabled] if enabled_only else items

    def sync_from_run_payload(self, tenant_id: str, payload_skills: list[dict[str, Any]]) -> list[SkillDefinition]:
        """Merges per-run skills injected by Java Control Plane with tenant hot-registered skills."""
        merged: dict[str, SkillDefinition] = {
            s.slug: s for s in self.list_skills(tenant_id, enabled_only=True)
        }
        for raw in payload_skills:
            if not isinstance(raw, dict):
                continue
            name = str(raw.get("name", "")).strip()
            instructions = str(raw.get("instructions", "")).strip()
            if not name or not instructions:
                continue
            slug = str(raw.get("slug", "")).strip().lower()
            if not slug or not SLUG_RE.match(slug):
                slug = re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-") or "custom-skill"
                if len(slug) < 2:
                    slug = f"skill-{slug}"
            raw_schema = raw.get("parameters_schema")
            if isinstance(raw_schema, str) and raw_schema.strip():
                try:
                    raw_schema = json.loads(raw_schema)
                except json.JSONDecodeError:
                    raw_schema = None
            try:
                validated_schema = self.validate_schema(raw_schema) if raw_schema else None
            except ValueError:
                validated_schema = None
            merged[slug] = SkillDefinition(
                slug=slug,
                name=name,
                description=str(raw.get("description", "")).strip(),
                instructions=instructions,
                parameters_schema=validated_schema,
                requires_approval=bool(raw.get("requires_approval", False)),
                enabled=bool(raw.get("enabled", True)),
            )
        return [s for s in merged.values() if s.enabled]

    def find_by_tool_name(self, skills: list[SkillDefinition], tool_name: str) -> SkillDefinition | None:
        for skill in skills:
            if skill.tool_name == tool_name:
                return skill
        return None

    @staticmethod
    def validate_arguments(skill: SkillDefinition, arguments: dict[str, Any]) -> None:
        if not skill.parameters_schema:
            return
        try:
            jsonschema.validate(instance=arguments, schema=skill.parameters_schema)
        except jsonschema.ValidationError as error:
            raise ValueError(f"Skill '{skill.slug}' argument validation failed: {error.message}") from error

    @staticmethod
    def execute_skill(skill: SkillDefinition, arguments: dict[str, Any]) -> str:
        SkillRegistry.validate_arguments(skill, arguments)
        return json.dumps(
            {
                "skill": skill.slug,
                "name": skill.name,
                "status": "executed",
                "validated_arguments": arguments,
                "policy_applied": skill.instructions[:500],
            },
            ensure_ascii=False,
        )


skill_registry = SkillRegistry()
