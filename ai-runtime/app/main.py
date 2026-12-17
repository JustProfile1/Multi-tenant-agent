from __future__ import annotations

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from typing import Any, Literal

from fastapi import BackgroundTasks, Depends, FastAPI, Header, HTTPException, Query
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.agent import AgentService, _catalog
from app.cache import session_cache
from app.database import SessionFactory, engine, get_db, init_database
from app.file_tools import list_files, read_file
from app.memory import memory_service
from app.models import AgentRun, ChatMessage
from app.settings import settings
from app.skills import skill_registry
from app.streaming import format_sse, run_event_bus


@asynccontextmanager
async def lifespan(_: FastAPI):
    settings.root_path.mkdir(parents=True, exist_ok=True)
    await init_database()
    await memory_service.startup()
    yield
    await memory_service.close()
    await session_cache.close()
    await engine.dispose()


app = FastAPI(title="Enterprise Agent Runtime", version="1.0.0", lifespan=lifespan)
agent = AgentService(
    event_bus=run_event_bus,
    cache=session_cache,
    memory=memory_service,
    skills=skill_registry,
)


class RunRequest(BaseModel):
    run_id: str
    tenant_id: str
    workspace_id: str
    session_id: str
    message: str = Field(min_length=1, max_length=30_000)
    provider: str
    model: str
    reasoning: Literal["off", "low", "medium", "high"] = "medium"
    access_mode: Literal["request_approval", "full_access"] = "request_approval"
    skill_instructions: list[dict[str, Any]] = Field(default_factory=list)


class ApprovalDecision(BaseModel):
    tenant_id: str
    approved: bool


class SkillRegisterRequest(BaseModel):
    slug: str
    name: str
    description: str = ""
    instructions: str
    parameters_schema: dict[str, Any] | None = None
    requires_approval: bool = False
    enabled: bool = True


def internal_auth(x_internal_api_key: str | None = Header(default=None)) -> None:
    if not x_internal_api_key or x_internal_api_key != settings.internal_api_key:
        raise HTTPException(status_code=401, detail="Invalid internal API key")


@app.get("/health")
async def health():
    return {"status": "ok", "service": "ai-runtime"}


@app.get("/internal/models", dependencies=[Depends(internal_auth)])
async def models():
    return {"providers": _catalog()}


@app.get("/internal/skills", dependencies=[Depends(internal_auth)])
async def list_registered_skills(tenant_id: str = Query(...)):
    items = skill_registry.list_skills(tenant_id, enabled_only=False)
    return [
        {
            "slug": s.slug,
            "name": s.name,
            "description": s.description,
            "instructions": s.instructions,
            "parameters_schema": s.parameters_schema,
            "requires_approval": s.requires_approval,
            "enabled": s.enabled,
            "tool_name": s.tool_name if s.parameters_schema else None,
        }
        for s in items
    ]


@app.post("/internal/skills", dependencies=[Depends(internal_auth)])
async def register_skill(payload: SkillRegisterRequest, tenant_id: str = Query(...)):
    try:
        skill = skill_registry.register(tenant_id, payload.model_dump())
        return {
            "slug": skill.slug,
            "name": skill.name,
            "tool_name": skill.tool_name if skill.parameters_schema else None,
            "requires_approval": skill.requires_approval,
            "enabled": skill.enabled,
        }
    except ValueError as error:
        raise HTTPException(status_code=422, detail=str(error)) from error


@app.delete("/internal/skills/{slug}", dependencies=[Depends(internal_auth)])
async def unregister_skill(slug: str, tenant_id: str = Query(...)):
    removed = skill_registry.unregister(tenant_id, slug)
    return {"slug": slug, "removed": removed}


@app.post("/internal/runs", dependencies=[Depends(internal_auth)])
async def start_run(payload: RunRequest, background_tasks: BackgroundTasks, db: AsyncSession = Depends(get_db)):
    try:
        result, created = await agent.prepare(db, payload.model_dump())
        if created:
            background_tasks.add_task(_execute_background, payload.run_id)
        return result
    except PermissionError as error:
        raise HTTPException(status_code=403, detail=str(error)) from error
    except ValueError as error:
        raise HTTPException(status_code=422, detail=str(error)) from error


async def _execute_background(run_id: str) -> None:
    async with SessionFactory() as db:
        await agent.execute_prepared(db, run_id)


async def _resume_approval_background(run_id: str) -> None:
    async with SessionFactory() as db:
        await agent.resume_prepared_approval(db, run_id)


@app.post("/internal/runs/{run_id}/approvals/{approval_id}", dependencies=[Depends(internal_auth)])
async def decide_approval(
    run_id: str,
    approval_id: str,
    payload: ApprovalDecision,
    background_tasks: BackgroundTasks,
    db: AsyncSession = Depends(get_db),
):
    """Records approval decision and resumes execution asynchronously so SSE clients stream live."""
    try:
        status = await agent.prepare_approval(
            db,
            run_id=run_id,
            approval_id=approval_id,
            tenant_id=payload.tenant_id,
            approved=payload.approved,
        )
        background_tasks.add_task(_resume_approval_background, run_id)
        return status
    except PermissionError as error:
        raise HTTPException(status_code=403, detail=str(error)) from error
    except ValueError as error:
        raise HTTPException(status_code=409, detail=str(error)) from error


@app.get("/internal/runs/{run_id}", dependencies=[Depends(internal_auth)])
async def get_run(run_id: str, tenant_id: str, db: AsyncSession = Depends(get_db)):
    run = await db.get(AgentRun, run_id)
    if not run or run.tenant_id != tenant_id:
        raise HTTPException(status_code=404, detail="Run not found")
    return await agent._run_status(db, run)


@app.get("/internal/runs/{run_id}/stream", dependencies=[Depends(internal_auth)])
async def stream_run(run_id: str, tenant_id: str, db: AsyncSession = Depends(get_db)):
    run = await db.get(AgentRun, run_id)
    if not run or run.tenant_id != tenant_id:
        raise HTTPException(status_code=404, detail="Run not found")
    snapshot = await agent._run_status(db, run)

    async def event_generator() -> AsyncIterator[str]:
        # If the run is already in a terminal or paused state, replay persisted events and terminate immediately.
        if snapshot["status"] in {"completed", "failed", "cancelled"}:
            for ev in snapshot.get("events", []):
                yield format_sse("step", {**ev, "run_id": run_id})
            terminal_name = "error" if snapshot["status"] == "failed" else "done"
            yield format_sse(terminal_name, snapshot)
            return

        if snapshot["status"] == "pending_approval":
            for ev in snapshot.get("events", []):
                yield format_sse("step", {**ev, "run_id": run_id})
            yield format_sse("approval_required", snapshot)
            return

        # Subscribe to live pub/sub frames (replaying buffered events for this run)
        async for frame in agent.event_bus.subscribe(run_id, replay_history=True, heartbeat_seconds=15.0):
            if frame is None:
                yield ": keepalive\n\n"
                continue
            yield format_sse(frame.event, frame.data)

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


@app.get("/internal/sessions/{session_id}/messages", dependencies=[Depends(internal_auth)])
async def messages(session_id: str, tenant_id: str, workspace_id: str, db: AsyncSession = Depends(get_db)):
    rows = (
        await db.scalars(
            select(ChatMessage)
            .where(
                ChatMessage.tenant_id == tenant_id,
                ChatMessage.workspace_id == workspace_id,
                ChatMessage.session_id == session_id,
            )
            .order_by(ChatMessage.id.asc())
        )
    ).all()
    return [
        {
            "id": row.id,
            "role": row.role,
            "content": row.content,
            "created_at": row.created_at.isoformat(),
            "tool_call_id": row.tool_call_id,
        }
        for row in rows
        if row.role in {"user", "tool"} or (row.role == "assistant" and row.content.strip())
    ]


@app.get("/internal/workspaces/{workspace_id}/files", dependencies=[Depends(internal_auth)])
async def workspace_files(workspace_id: str, tenant_id: str, path: str = Query(default="")):
    try:
        return list_files(workspace_id, path, tenant_id)
    except (ValueError, OSError) as error:
        raise HTTPException(status_code=400, detail=str(error)) from error


@app.get("/internal/workspaces/{workspace_id}/file", dependencies=[Depends(internal_auth)])
async def workspace_file(workspace_id: str, tenant_id: str, path: str = Query(...)):
    try:
        return {"path": path, "content": read_file(workspace_id, path, tenant_id=tenant_id)}
    except FileNotFoundError as error:
        raise HTTPException(status_code=404, detail="File not found") from error
    except (ValueError, OSError) as error:
        raise HTTPException(status_code=400, detail=str(error)) from error
