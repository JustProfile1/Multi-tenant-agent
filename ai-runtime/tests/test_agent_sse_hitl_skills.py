from __future__ import annotations

import asyncio
import json

import httpx
import pytest
from httpx import ASGITransport
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from app import agent as agent_mod, main as main_mod
from app.agent import AgentService
from app.cache import SessionCache
from app.models import Base
from app.providers import CompletionResult
from app.settings import settings
from app.skills import SkillRegistry
from app.streaming import RunEventBus


def _parse_sse(raw_text: str) -> list[tuple[str, dict]]:
    frames: list[tuple[str, dict]] = []
    event_name = "message"
    data_lines: list[str] = []
    for line in raw_text.splitlines():
        if not line:
            if data_lines:
                frames.append((event_name, json.loads("\n".join(data_lines))))
                event_name = "message"
                data_lines = []
        elif line.startswith("event:"):
            event_name = line[6:].strip()
        elif line.startswith("data:"):
            data_lines.append(line[5:].strip())
    if data_lines:
        frames.append((event_name, json.loads("\n".join(data_lines))))
    return frames


@pytest.mark.asyncio
async def test_sse_streaming_endpoint_streams_deltas_ttft_and_done(tmp_path, monkeypatch):
    engine = create_async_engine("sqlite+aiosqlite:///:memory:", connect_args={"check_same_thread": False})
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)
    factory = async_sessionmaker(engine, expire_on_commit=False)

    monkeypatch.setattr(main_mod, "SessionFactory", factory)
    monkeypatch.setattr(settings, "workspaces_root", str(tmp_path / "ws"))

    async def override_get_db():
        async with factory() as session:
            yield session

    main_mod.app.dependency_overrides[main_mod.get_db] = override_get_db

    bus = RunEventBus(cache=SessionCache(redis_url=""))
    test_agent = AgentService(event_bus=bus, cache=SessionCache(redis_url=""), skills=SkillRegistry())
    monkeypatch.setattr(main_mod, "agent", test_agent)

    async def fake_stream_completion(**kwargs):
        on_delta = kwargs.get("on_delta")
        if on_delta:
            await on_delta("Streamed ", 15)
            await on_delta("answer!", 15)
        return CompletionResult(
            content="Streamed answer!",
            input_tokens=150,
            output_tokens=25,
            usage_precise=True,
            request_id="req-sse-1",
            served_provider="openai",
            served_model="gpt-4.1-mini",
            requested_provider="openai",
            requested_model="gpt-4.1-mini",
            ttft_ms=15,
        )

    monkeypatch.setattr(agent_mod, "stream_completion_with_fallback", fake_stream_completion)

    try:
        headers = {"X-Internal-Api-Key": settings.internal_api_key}
        async with httpx.AsyncClient(transport=ASGITransport(app=main_mod.app), base_url="http://test") as client:
            resp = await client.post(
                "/internal/runs",
                headers=headers,
                json={
                    "run_id": "run-sse-1",
                    "tenant_id": "tenant-sse",
                    "workspace_id": "ws-sse",
                    "session_id": "sess-sse",
                    "message": "Hello SSE",
                    "provider": "openai",
                    "model": "gpt-4.1-mini",
                },
            )
            assert resp.status_code == 200

            stream_resp = await client.get(
                "/internal/runs/run-sse-1/stream",
                params={"tenant_id": "tenant-sse"},
                headers=headers,
            )
            assert stream_resp.status_code == 200
            assert "text/event-stream" in stream_resp.headers["content-type"]
            frames = _parse_sse(stream_resp.text)
            event_names = [name for name, _ in frames]
            assert "done" in event_names
            done_payload = [payload for name, payload in frames if name == "done"][-1]
            assert done_payload["status"] == "completed"
            assert done_payload["message"] == "Streamed answer!"
            assert done_payload["ttft_ms"] == 15
            assert done_payload["usage"]["input_tokens"] == 150
            assert done_payload["usage"]["output_tokens"] == 25
    finally:
        main_mod.app.dependency_overrides.clear()
        await engine.dispose()


@pytest.mark.asyncio
async def test_agent_emits_fallback_event_and_persists_served_model(db_session, isolated_workspace, fresh_bus, fresh_cache, fresh_skills, monkeypatch):
    service = AgentService(event_bus=fresh_bus, cache=fresh_cache, skills=fresh_skills)

    async def fake_stream_with_fallback(**kwargs):
        on_fallback = kwargs.get("on_fallback")
        if on_fallback:
            await on_fallback("openai", "gpt-4.1-mini", "deepseek", "deepseek-chat", "503 Service Unavailable")
        return CompletionResult(
            content="Handled via DeepSeek fallback",
            input_tokens=80,
            output_tokens=20,
            usage_precise=True,
            served_provider="deepseek",
            served_model="deepseek-chat",
            requested_provider="openai",
            requested_model="gpt-4.1-mini",
            fallback_used=True,
            ttft_ms=28,
        )

    monkeypatch.setattr(agent_mod, "stream_completion_with_fallback", fake_stream_with_fallback)

    result = await service.start(
        db_session,
        {
            "run_id": "run-fb-1",
            "tenant_id": "tenant-fb",
            "workspace_id": "ws-fb",
            "session_id": "sess-fb",
            "message": "Test fallback",
            "provider": "openai",
            "model": "gpt-4.1-mini",
            "access_mode": "request_approval",
        },
    )

    assert result["status"] == "completed"
    assert result["served_provider"] == "deepseek"
    assert result["served_model"] == "deepseek-chat"
    assert result["fallback_count"] == 1
    assert any(ev["type"] == "fallback" for ev in result["events"])


@pytest.mark.asyncio
async def test_hitl_approval_pause_and_async_resume_writes_file(db_session, isolated_workspace, fresh_bus, fresh_cache, fresh_skills, monkeypatch):
    service = AgentService(event_bus=fresh_bus, cache=fresh_cache, skills=fresh_skills)
    step = {"count": 0}

    async def fake_completion(**kwargs):
        step["count"] += 1
        if step["count"] == 1:
            return CompletionResult(
                content="",
                tool_calls=[
                    {
                        "id": "call-write-1",
                        "type": "function",
                        "function": {
                            "name": "write_file",
                            "arguments": json.dumps({"path": "report.md", "content": "# Approved Report"}),
                        },
                    }
                ],
                input_tokens=100,
                output_tokens=20,
                usage_precise=True,
                served_provider="openai",
                served_model="gpt-4.1-mini",
                ttft_ms=10,
            )
        return CompletionResult(
            content="File report.md has been created.",
            input_tokens=120,
            output_tokens=15,
            usage_precise=True,
            served_provider="openai",
            served_model="gpt-4.1-mini",
            ttft_ms=12,
        )

    monkeypatch.setattr(agent_mod, "stream_completion_with_fallback", fake_completion)

    paused = await service.start(
        db_session,
        {
            "run_id": "run-hitl-1",
            "tenant_id": "tenant-hitl",
            "workspace_id": "ws-hitl",
            "session_id": "sess-hitl",
            "message": "Create report.md",
            "provider": "openai",
            "model": "gpt-4.1-mini",
            "access_mode": "request_approval",
        },
    )
    assert paused["status"] == "pending_approval"
    assert paused["approval"]["tool"] == "write_file"
    target_file = isolated_workspace / "tenant-hitl" / "ws-hitl" / "report.md"
    assert not target_file.exists()

    # Stage approval (async-friendly split)
    staged = await service.prepare_approval(
        db_session,
        run_id="run-hitl-1",
        approval_id=paused["approval"]["id"],
        tenant_id="tenant-hitl",
        approved=True,
    )
    assert staged["status"] == "running"
    assert target_file.read_text(encoding="utf-8") == "# Approved Report"

    # Resume background execution
    finished = await service.resume_prepared_approval(db_session, "run-hitl-1")
    assert finished["status"] == "completed"
    assert "report.md" in finished["message"]
    assert finished["usage"]["input_tokens"] == 220


@pytest.mark.asyncio
async def test_hitl_approval_denial_blocks_file_write(db_session, isolated_workspace, fresh_bus, fresh_cache, fresh_skills, monkeypatch):
    service = AgentService(event_bus=fresh_bus, cache=fresh_cache, skills=fresh_skills)
    step = {"count": 0}

    async def fake_completion(**kwargs):
        step["count"] += 1
        if step["count"] == 1:
            return CompletionResult(
                content="",
                tool_calls=[
                    {
                        "id": "call-deny-1",
                        "type": "function",
                        "function": {
                            "name": "write_file",
                            "arguments": json.dumps({"path": "danger.txt", "content": "nope"}),
                        },
                    }
                ],
                input_tokens=50,
                output_tokens=10,
                usage_precise=True,
                served_provider="openai",
                served_model="gpt-4.1-mini",
                ttft_ms=8,
            )
        return CompletionResult(
            content="Understood, I did not write danger.txt.",
            input_tokens=60,
            output_tokens=12,
            usage_precise=True,
            served_provider="openai",
            served_model="gpt-4.1-mini",
            ttft_ms=9,
        )

    monkeypatch.setattr(agent_mod, "stream_completion_with_fallback", fake_completion)

    paused = await service.start(
        db_session,
        {
            "run_id": "run-deny-1",
            "tenant_id": "tenant-deny",
            "workspace_id": "ws-deny",
            "session_id": "sess-deny",
            "message": "Write danger.txt",
            "provider": "openai",
            "model": "gpt-4.1-mini",
            "access_mode": "request_approval",
        },
    )
    assert paused["status"] == "pending_approval"

    resumed = await service.approve(
        db_session,
        run_id="run-deny-1",
        approval_id=paused["approval"]["id"],
        tenant_id="tenant-deny",
        approved=False,
    )
    assert resumed["status"] == "completed"
    assert not (isolated_workspace / "tenant-deny" / "ws-deny" / "danger.txt").exists()


@pytest.mark.asyncio
async def test_full_access_mode_writes_file_without_approval_pause(db_session, isolated_workspace, fresh_bus, fresh_cache, fresh_skills, monkeypatch):
    service = AgentService(event_bus=fresh_bus, cache=fresh_cache, skills=fresh_skills)
    step = {"count": 0}

    async def fake_completion(**kwargs):
        step["count"] += 1
        if step["count"] == 1:
            return CompletionResult(
                content="",
                tool_calls=[
                    {
                        "id": "call-auto-1",
                        "type": "function",
                        "function": {
                            "name": "write_file",
                            "arguments": json.dumps({"path": "auto.txt", "content": "auto written"}),
                        },
                    }
                ],
                input_tokens=50,
                output_tokens=10,
                usage_precise=True,
                served_provider="openai",
                served_model="gpt-4.1-mini",
                ttft_ms=5,
            )
        return CompletionResult(
            content="Auto file created.",
            input_tokens=60,
            output_tokens=10,
            usage_precise=True,
            served_provider="openai",
            served_model="gpt-4.1-mini",
            ttft_ms=5,
        )

    monkeypatch.setattr(agent_mod, "stream_completion_with_fallback", fake_completion)

    done = await service.start(
        db_session,
        {
            "run_id": "run-full-1",
            "tenant_id": "tenant-full",
            "workspace_id": "ws-full",
            "session_id": "sess-full",
            "message": "Write auto.txt",
            "provider": "openai",
            "model": "gpt-4.1-mini",
            "access_mode": "full_access",
        },
    )
    assert done["status"] == "completed"
    assert (isolated_workspace / "tenant-full" / "ws-full" / "auto.txt").read_text(encoding="utf-8") == "auto written"


@pytest.mark.asyncio
async def test_dynamic_skill_hot_registration_json_schema_validation_and_hitl(db_session, isolated_workspace, fresh_bus, fresh_cache, fresh_skills, monkeypatch):
    # Hot-register a custom skill with strict JSON Schema + requires_approval
    skill = fresh_skills.register(
        "tenant-sk",
        {
            "slug": "deploy-canary",
            "name": "灰度发布检查",
            "description": "校验灰度发布参数并执行发布策略",
            "instructions": "仅在目标环境为 staging 或 prod 且比例 <= 50 时允许发布",
            "parameters_schema": {
                "type": "object",
                "properties": {
                    "env": {"type": "string", "enum": ["staging", "prod"]},
                    "percent": {"type": "integer", "minimum": 1, "maximum": 50},
                },
                "required": ["env", "percent"],
                "additionalProperties": False,
            },
            "requires_approval": True,
        },
    )
    assert skill.tool_name == "skill_deploy_canary"

    # Invalid arguments must fail JSON Schema validation!
    with pytest.raises(ValueError, match="validation failed"):
        SkillRegistry.execute_skill(skill, {"env": "prod", "percent": 99})

    # Valid arguments pass JSON Schema validation
    ok_out = json.loads(SkillRegistry.execute_skill(skill, {"env": "staging", "percent": 10}))
    assert ok_out["status"] == "executed"
    assert ok_out["validated_arguments"] == {"env": "staging", "percent": 10}

    # Verify Agent pauses for HITL approval when invoking requires_approval custom skill!
    service = AgentService(event_bus=fresh_bus, cache=fresh_cache, skills=fresh_skills)
    step = {"count": 0}

    async def fake_completion(**kwargs):
        tool_names = [t["function"]["name"] for t in (kwargs.get("tools") or [])]
        assert "skill_deploy_canary" in tool_names
        step["count"] += 1
        if step["count"] == 1:
            return CompletionResult(
                content="",
                tool_calls=[
                    {
                        "id": "call-skill-1",
                        "type": "function",
                        "function": {
                            "name": "skill_deploy_canary",
                            "arguments": json.dumps({"env": "staging", "percent": 20}),
                        },
                    }
                ],
                input_tokens=100,
                output_tokens=20,
                usage_precise=True,
                served_provider="openai",
                served_model="gpt-4.1-mini",
                ttft_ms=10,
            )
        return CompletionResult(
            content="Canary deploy skill executed.",
            input_tokens=110,
            output_tokens=15,
            usage_precise=True,
            served_provider="openai",
            served_model="gpt-4.1-mini",
            ttft_ms=10,
        )

    monkeypatch.setattr(agent_mod, "stream_completion_with_fallback", fake_completion)

    paused = await service.start(
        db_session,
        {
            "run_id": "run-skill-hitl",
            "tenant_id": "tenant-sk",
            "workspace_id": "ws-sk",
            "session_id": "sess-sk",
            "message": "Deploy canary 20% to staging",
            "provider": "openai",
            "model": "gpt-4.1-mini",
            "access_mode": "request_approval",
        },
    )
    assert paused["status"] == "pending_approval"
    assert paused["approval"]["tool"] == "skill_deploy_canary"

    resumed = await service.approve(
        db_session,
        run_id="run-skill-hitl",
        approval_id=paused["approval"]["id"],
        tenant_id="tenant-sk",
        approved=True,
    )
    assert resumed["status"] == "completed"


@pytest.mark.asyncio
async def test_internal_api_auth_and_cross_tenant_run_isolation(tmp_path, monkeypatch):
    engine = create_async_engine("sqlite+aiosqlite:///:memory:", connect_args={"check_same_thread": False})
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)
    factory = async_sessionmaker(engine, expire_on_commit=False)

    monkeypatch.setattr(main_mod, "SessionFactory", factory)
    monkeypatch.setattr(settings, "workspaces_root", str(tmp_path / "ws"))

    async def override_get_db():
        async with factory() as session:
            yield session

    main_mod.app.dependency_overrides[main_mod.get_db] = override_get_db
    monkeypatch.setattr(main_mod, "agent", AgentService(event_bus=RunEventBus(cache=SessionCache(redis_url=""))))

    async def fake_completion(**kwargs):
        return CompletionResult(
            content="Secret tenant A answer",
            input_tokens=10,
            output_tokens=5,
            usage_precise=True,
            served_provider="openai",
            served_model="gpt-4.1-mini",
            ttft_ms=5,
        )

    monkeypatch.setattr(agent_mod, "stream_completion_with_fallback", fake_completion)

    try:
        async with httpx.AsyncClient(transport=ASGITransport(app=main_mod.app), base_url="http://test") as client:
            # Missing / wrong internal API key -> 401
            unauth = await client.get("/internal/models", headers={"X-Internal-Api-Key": "wrong-key"})
            assert unauth.status_code == 401

            headers = {"X-Internal-Api-Key": settings.internal_api_key}
            created = await client.post(
                "/internal/runs",
                headers=headers,
                json={
                    "run_id": "run-tenant-a-only",
                    "tenant_id": "tenant-a",
                    "workspace_id": "ws-a",
                    "session_id": "sess-a",
                    "message": "Secret",
                    "provider": "openai",
                    "model": "gpt-4.1-mini",
                },
            )
            assert created.status_code == 200

            # Tenant B cannot read or stream Tenant A's run!
            cross_get = await client.get(
                "/internal/runs/run-tenant-a-only", params={"tenant_id": "tenant-b"}, headers=headers
            )
            assert cross_get.status_code == 404

            cross_stream = await client.get(
                "/internal/runs/run-tenant-a-only/stream", params={"tenant_id": "tenant-b"}, headers=headers
            )
            assert cross_stream.status_code == 404
    finally:
        main_mod.app.dependency_overrides.clear()
        await engine.dispose()
