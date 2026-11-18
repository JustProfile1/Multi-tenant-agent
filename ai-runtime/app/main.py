import json
from contextlib import asynccontextmanager
from typing import Literal

from fastapi import BackgroundTasks, Depends, FastAPI, Header, HTTPException, Query
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.agent import AgentService, _catalog
from app.database import SessionFactory, engine, get_db, init_database
from app.file_tools import list_files, read_file
from app.models import AgentRun, ChatMessage
from app.settings import settings


@asynccontextmanager
async def lifespan(_: FastAPI):
    settings.root_path.mkdir(parents=True, exist_ok=True)
    await init_database()
    yield
    await engine.dispose()


app = FastAPI(title="Agent Workbench Runtime", version="0.1.0", lifespan=lifespan)
agent = AgentService()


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
    skill_instructions: list[dict[str, str]] = Field(default_factory=list)


class ApprovalDecision(BaseModel):
    tenant_id: str
    approved: bool


def internal_auth(x_internal_api_key: str | None = Header(default=None)) -> None:
    if not x_internal_api_key or x_internal_api_key != settings.internal_api_key:
        raise HTTPException(status_code=401, detail="Invalid internal API key")


@app.get("/health")
async def health():
    return {"status": "ok", "service": "ai-runtime"}


@app.get("/internal/models", dependencies=[Depends(internal_auth)])
async def models():
    return {"providers": _catalog()}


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


@app.post("/internal/runs/{run_id}/approvals/{approval_id}", dependencies=[Depends(internal_auth)])
async def decide_approval(run_id: str, approval_id: str, payload: ApprovalDecision,
                          db: AsyncSession = Depends(get_db)):
    try:
        return await agent.approve(db, run_id=run_id, approval_id=approval_id,
            tenant_id=payload.tenant_id, approved=payload.approved)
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


@app.get("/internal/sessions/{session_id}/messages", dependencies=[Depends(internal_auth)])
async def messages(session_id: str, tenant_id: str, workspace_id: str, db: AsyncSession = Depends(get_db)):
    rows = (await db.scalars(select(ChatMessage).where(
        ChatMessage.tenant_id == tenant_id, ChatMessage.workspace_id == workspace_id,
        ChatMessage.session_id == session_id,
    ).order_by(ChatMessage.id.asc()))).all()
    return [{"id": row.id, "role": row.role, "content": row.content,
             "created_at": row.created_at.isoformat(), "tool_call_id": row.tool_call_id}
            for row in rows if row.role in {"user", "tool"} or (row.role == "assistant" and row.content.strip())]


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
