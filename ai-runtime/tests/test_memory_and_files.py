from __future__ import annotations

import math

import pytest
from qdrant_client import AsyncQdrantClient

from app import file_tools, memory as memory_mod
from app.memory import MemoryService


def _deterministic_embed(text: str, dim: int = 16) -> list[float]:
    vec = [0.0] * dim
    for idx, ch in enumerate(text.lower()):
        vec[idx % dim] += (ord(ch) % 31) / 31.0
    norm = math.sqrt(sum(v * v for v in vec)) or 1.0
    return [v / norm for v in vec]


@pytest.mark.asyncio
async def test_qdrant_memory_enforces_tenant_and_workspace_isolation(db_session, monkeypatch):
    async def fake_embed(text: str) -> list[float]:
        return _deterministic_embed(text, dim=16)

    monkeypatch.setattr(memory_mod, "embed", fake_embed)

    qdrant = AsyncQdrantClient(":memory:")
    service = MemoryService(client=qdrant)

    try:
        mem_id_a = await service.save(
            db_session,
            tenant_id="tenant-alpha",
            workspace_id="ws-1",
            session_id="sess-1",
            content="Alpha secret architecture uses MySQL 8.0 optimistic locking",
            scope="workspace",
        )
        await service.save(
            db_session,
            tenant_id="tenant-beta",
            workspace_id="ws-1",
            session_id="sess-1",
            content="Beta secret architecture uses PostgreSQL",
            scope="workspace",
        )
        await db_session.commit()

        # Tenant Alpha recalls ONLY Alpha's memory
        alpha_hits = await service.search(
            db_session,
            tenant_id="tenant-alpha",
            workspace_id="ws-1",
            session_id="sess-other",
            query="secret architecture locking",
            limit=5,
        )
        assert len(alpha_hits) == 1
        assert alpha_hits[0]["memory_id"] == mem_id_a
        assert "Alpha" in alpha_hits[0]["content"]

        # Different workspace under same tenant gets 0 hits
        other_ws_hits = await service.search(
            db_session,
            tenant_id="tenant-alpha",
            workspace_id="ws-2",
            session_id="sess-1",
            query="secret architecture",
            limit=5,
        )
        assert other_ws_hits == []
    finally:
        await qdrant.close()


@pytest.mark.asyncio
async def test_qdrant_session_vs_workspace_memory_scope(db_session, monkeypatch):
    async def fake_embed(text: str) -> list[float]:
        return _deterministic_embed(text, dim=16)

    monkeypatch.setattr(memory_mod, "embed", fake_embed)

    qdrant = AsyncQdrantClient(":memory:")
    service = MemoryService(client=qdrant)
    try:
        await service.save(
            db_session,
            tenant_id="tenant-scope",
            workspace_id="ws-shared",
            session_id="sess-A",
            content="Private session-only token note",
            scope="session",
        )
        await service.save(
            db_session,
            tenant_id="tenant-scope",
            workspace_id="ws-shared",
            session_id="sess-A",
            content="Shared workspace deployment convention",
            scope="workspace",
        )
        await db_session.commit()

        # Session B sees workspace memory, NOT Session A's private memory
        sess_b_hits = await service.search(
            db_session,
            tenant_id="tenant-scope",
            workspace_id="ws-shared",
            session_id="sess-B",
            query="private shared deployment token",
            limit=5,
        )
        contents = [item["content"] for item in sess_b_hits]
        assert "Shared workspace deployment convention" in contents
        assert "Private session-only token note" not in contents
    finally:
        await qdrant.close()


@pytest.mark.asyncio
async def test_singleton_memory_service_reuses_same_qdrant_client(db_session, monkeypatch):
    async def fake_embed(text: str) -> list[float]:
        return _deterministic_embed(text, dim=16)

    monkeypatch.setattr(memory_mod, "embed", fake_embed)

    qdrant = AsyncQdrantClient(":memory:")
    service = MemoryService(client=qdrant)
    try:
        client_before = service.client
        await service.save(
            db_session, tenant_id="t1", workspace_id="w1", session_id="s1", content="fact one", scope="workspace"
        )
        await service.search(
            db_session, tenant_id="t1", workspace_id="w1", session_id="s1", query="fact one"
        )
        assert service.client is client_before
    finally:
        await qdrant.close()


def test_path_jail_blocks_traversal_and_invalid_ids(isolated_workspace):
    file_tools.write_file("ws-safe", "notes/hello.txt", "line1\nline2", tenant_id="tenant-1")
    assert file_tools.read_file("ws-safe", "notes/hello.txt", tenant_id="tenant-1") == "line1\nline2"

    file_tools.edit_file("ws-safe", "notes/hello.txt", "line2", "line2-edited", tenant_id="tenant-1")
    assert "line2-edited" in file_tools.read_file("ws-safe", "notes/hello.txt", tenant_id="tenant-1")

    with pytest.raises(ValueError, match="stay inside"):
        file_tools.safe_path("ws-safe", "../../outside.txt", tenant_id="tenant-1")

    with pytest.raises(ValueError, match="Invalid tenant id"):
        file_tools.workspace_root("ws-safe", tenant_id="../evil")

    with pytest.raises(ValueError, match="1 MB write limit"):
        file_tools.write_file("ws-safe", "big.txt", "a" * 1_000_005, tenant_id="tenant-1")


def test_file_listing_isolated_across_tenants(isolated_workspace):
    file_tools.write_file("proj-1", "a.txt", "tenant A file", tenant_id="tenant-A")
    file_tools.write_file("proj-1", "b.txt", "tenant B file", tenant_id="tenant-B")

    files_a = [f["name"] for f in file_tools.list_files("proj-1", "", tenant_id="tenant-A")]
    files_b = [f["name"] for f in file_tools.list_files("proj-1", "", tenant_id="tenant-B")]
    assert files_a == ["a.txt"]
    assert files_b == ["b.txt"]
