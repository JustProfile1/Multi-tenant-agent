from __future__ import annotations

import asyncio
import json
from typing import Any

import httpx

from app.file_tools import edit_file, list_files, read_file, write_file
from app.memory import MemoryService, memory_service
from app.skills import SkillDefinition, SkillRegistry


TOOL_DEFINITIONS = [
    {
        "type": "function",
        "function": {
            "name": "web_search",
            "description": "Search the public web for current information.",
            "parameters": {
                "type": "object",
                "properties": {"query": {"type": "string"}},
                "required": ["query"],
                "additionalProperties": False,
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "list_files",
            "description": "List files in the active workspace folder.",
            "parameters": {
                "type": "object",
                "properties": {"path": {"type": "string", "default": ""}},
                "additionalProperties": False,
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "read_file",
            "description": "Read a UTF-8 text file from the active workspace.",
            "parameters": {
                "type": "object",
                "properties": {"path": {"type": "string"}},
                "required": ["path"],
                "additionalProperties": False,
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "write_file",
            "description": "Create or replace a UTF-8 text file in the active workspace.",
            "parameters": {
                "type": "object",
                "properties": {"path": {"type": "string"}, "content": {"type": "string"}},
                "required": ["path", "content"],
                "additionalProperties": False,
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "edit_file",
            "description": "Replace one exact, unique text fragment in a workspace file.",
            "parameters": {
                "type": "object",
                "properties": {
                    "path": {"type": "string"},
                    "old_text": {"type": "string"},
                    "new_text": {"type": "string"},
                },
                "required": ["path", "old_text", "new_text"],
                "additionalProperties": False,
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "search_memories",
            "description": "Search long-term memories available in this workspace.",
            "parameters": {
                "type": "object",
                "properties": {"query": {"type": "string"}},
                "required": ["query"],
                "additionalProperties": False,
            },
        },
    },
    {
        "type": "function",
        "function": {
            "name": "remember_fact",
            "description": "Save a durable, user-approved fact to workspace long-term memory.",
            "parameters": {
                "type": "object",
                "properties": {
                    "content": {"type": "string"},
                    "scope": {"type": "string", "enum": ["session", "workspace"], "default": "session"},
                },
                "required": ["content"],
                "additionalProperties": False,
            },
        },
    },
]

APPROVAL_REQUIRED = {"write_file", "edit_file", "remember_fact"}


def tool_definitions_with_skills(skills: list[SkillDefinition] | None = None) -> list[dict[str, Any]]:
    defs = list(TOOL_DEFINITIONS)
    if skills:
        for skill in skills:
            tool_def = skill.to_tool_definition()
            if tool_def is not None:
                defs.append(tool_def)
    return defs


def approval_required_names(skills: list[SkillDefinition] | None = None) -> set[str]:
    names = set(APPROVAL_REQUIRED)
    if skills:
        for skill in skills:
            if skill.requires_approval and skill.parameters_schema:
                names.add(skill.tool_name)
    return names


async def web_search(query: str) -> str:
    from app.settings import settings

    if settings.tavily_api_key:
        async with httpx.AsyncClient(timeout=15) as client:
            response = await client.post(
                "https://api.tavily.com/search",
                json={
                    "api_key": settings.tavily_api_key,
                    "query": query,
                    "topic": "general",
                    "max_results": 6,
                    "include_answer": False,
                },
            )
            response.raise_for_status()
            return json.dumps(response.json().get("results", []), ensure_ascii=False)
    from ddgs import DDGS

    results = await asyncio.to_thread(lambda: list(DDGS().text(query, max_results=6)))
    return json.dumps(results, ensure_ascii=False)


async def invoke_tool(
    name: str,
    arguments: dict[str, Any],
    *,
    workspace_id: str,
    tenant_id: str,
    session_id: str,
    db,
    memory: MemoryService | None = None,
    skills: list[SkillDefinition] | None = None,
) -> str:
    mem = memory or memory_service
    if name == "web_search":
        return await web_search(arguments["query"])
    if name == "list_files":
        return json.dumps(list_files(workspace_id, arguments.get("path", ""), tenant_id), ensure_ascii=False)
    if name == "read_file":
        return read_file(workspace_id, arguments["path"], tenant_id=tenant_id)
    if name == "write_file":
        return write_file(workspace_id, arguments["path"], arguments["content"], tenant_id)
    if name == "edit_file":
        return edit_file(workspace_id, arguments["path"], arguments["old_text"], arguments["new_text"], tenant_id)
    if name == "search_memories":
        return json.dumps(
            await mem.search(
                db,
                tenant_id=tenant_id,
                workspace_id=workspace_id,
                session_id=session_id,
                query=arguments["query"],
            ),
            ensure_ascii=False,
        )
    if name == "remember_fact":
        item = await mem.save(
            db,
            tenant_id=tenant_id,
            workspace_id=workspace_id,
            session_id=session_id,
            content=arguments["content"],
            scope=arguments.get("scope", "session"),
        )
        return json.dumps({"memory_id": item, "saved": True})

    if skills:
        for skill in skills:
            if skill.tool_name == name:
                return SkillRegistry.execute_skill(skill, arguments)

    raise ValueError(f"Tool not registered: {name}")
