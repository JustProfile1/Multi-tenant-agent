from __future__ import annotations

import pytest

from app import context as context_mod
from app.cache import SessionCache
from app.context import ContextManager
from app.models import ChatMessage
from app.settings import settings


@pytest.mark.asyncio
async def test_sliding_window_compression_achieves_over_40_percent_token_savings(db_session, fresh_cache, monkeypatch):
    monkeypatch.setattr(settings, "context_max_tokens", 800)
    monkeypatch.setattr(settings, "context_recent_messages", 4)

    async def fake_summarize(material: str, provider: str, model: str) -> str:
        return "- Goal: Build multi-tenant enterprise agent platform.\n- Constraints: MySQL 8.0, Redis locks, SSE streaming."

    monkeypatch.setattr(context_mod, "summarize", fake_summarize)

    # Seed 24 detailed turns (48 messages)
    for turn in range(24):
        db_session.add(
            ChatMessage(
                tenant_id="t1",
                workspace_id="ws1",
                session_id="sess-long",
                role="user",
                content=f"Turn {turn}: Please analyze multi-tenant isolation, Redis distributed lock contention, "
                        f"MySQL optimistic locking version increments, and Qdrant vector recall filtering in detail. "
                        f"Detailed requirements block number {turn} with extra context words.",
            )
        )
        db_session.add(
            ChatMessage(
                tenant_id="t1",
                workspace_id="ws1",
                session_id="sess-long",
                role="assistant",
                content=f"Analysis for turn {turn}: We verify tenant_id from JWT claims, acquire SET NX PX lock, "
                        f"update billing_accounts with version = version + 1, and enforce Qdrant payload filters.",
            )
        )
    await db_session.commit()

    manager = ContextManager(cache=fresh_cache)
    result = await manager.build_with_stats(
        db_session,
        tenant_id="t1",
        workspace_id="ws1",
        session_id="sess-long",
        provider="openai",
        model="gpt-4.1-mini",
    )

    assert result.compressed is True
    assert result.raw_tokens > result.compressed_tokens
    assert result.saved_ratio > 0.40, f"Expected >40% token savings, got {result.saved_ratio:.2%}"
    # 1 summary system message + 4 recent messages = 5
    assert len(result.messages) == 5
    assert result.messages[0]["role"] == "system"
    assert "Conversation summary" in result.messages[0]["content"]


@pytest.mark.asyncio
async def test_compression_does_not_over_trigger_after_prior_compression(db_session, fresh_cache, monkeypatch):
    """Regression test for the over-triggering bug where historical rows caused compression on every turn."""
    monkeypatch.setattr(settings, "context_max_tokens", 500)
    monkeypatch.setattr(settings, "context_recent_messages", 4)

    summarize_calls = 0

    async def fake_summarize(material: str, provider: str, model: str) -> str:
        nonlocal summarize_calls
        summarize_calls += 1
        return "- Compact summary of earlier turns."

    monkeypatch.setattr(context_mod, "summarize", fake_summarize)

    for i in range(16):
        db_session.add(
            ChatMessage(
                tenant_id="t1",
                workspace_id="ws1",
                session_id="sess-noretrigger",
                role="user" if i % 2 == 0 else "assistant",
                content=f"Long historical turn {i}: " + ("context detail " * 25),
            )
        )
    await db_session.commit()

    manager = ContextManager(cache=fresh_cache)
    first = await manager.build_with_stats(
        db_session,
        tenant_id="t1",
        workspace_id="ws1",
        session_id="sess-noretrigger",
        provider="openai",
        model="gpt-4.1-mini",
    )
    assert summarize_calls == 1
    assert first.compressed is True

    # Append 2 short messages (so active_rows = 6 > recent_count=4, BUT total active tokens < 500!)
    db_session.add(ChatMessage(tenant_id="t1", workspace_id="ws1", session_id="sess-noretrigger", role="user", content="ok"))
    db_session.add(ChatMessage(tenant_id="t1", workspace_id="ws1", session_id="sess-noretrigger", role="assistant", content="done"))
    await db_session.commit()
    await manager.invalidate(tenant_id="t1", workspace_id="ws1", session_id="sess-noretrigger")

    second = await manager.build_with_stats(
        db_session,
        tenant_id="t1",
        workspace_id="ws1",
        session_id="sess-noretrigger",
        provider="openai",
        model="gpt-4.1-mini",
    )
    # MUST NOT re-trigger summarize because active window (summary + 6 rows) fits under 500 tokens!
    assert summarize_calls == 1
    assert len(second.messages) == 7  # 1 summary + 4 previous recent + 2 new


@pytest.mark.asyncio
async def test_l1_session_cache_hit_and_invalidation(db_session, fresh_cache):
    db_session.add(
        ChatMessage(tenant_id="t1", workspace_id="ws1", session_id="sess-cache", role="user", content="Hello cache")
    )
    await db_session.commit()

    manager = ContextManager(cache=fresh_cache)
    first = await manager.build_with_stats(
        db_session, tenant_id="t1", workspace_id="ws1", session_id="sess-cache", provider="openai", model="gpt-4.1-mini"
    )
    assert first.cache_hit is False
    assert fresh_cache.misses == 1

    second = await manager.build_with_stats(
        db_session, tenant_id="t1", workspace_id="ws1", session_id="sess-cache", provider="openai", model="gpt-4.1-mini"
    )
    assert second.cache_hit is True
    assert fresh_cache.hits == 1
    assert second.messages == first.messages

    # Append new turn + invalidate -> cache miss & sees new message
    db_session.add(
        ChatMessage(tenant_id="t1", workspace_id="ws1", session_id="sess-cache", role="assistant", content="Hi back")
    )
    await db_session.commit()
    await manager.invalidate(tenant_id="t1", workspace_id="ws1", session_id="sess-cache")

    third = await manager.build_with_stats(
        db_session, tenant_id="t1", workspace_id="ws1", session_id="sess-cache", provider="openai", model="gpt-4.1-mini"
    )
    assert third.cache_hit is False
    assert len(third.messages) == 2


@pytest.mark.asyncio
async def test_l1_session_cache_delegates_to_redis_client():
    store: dict[str, str] = {}
    published: list[tuple[str, str]] = []

    class FakeAsyncRedis:
        async def get(self, key: str):
            return store.get(key)

        async def set(self, key: str, value: str, ex: int | None = None):
            assert ex is not None and ex > 0
            store[key] = value

        async def delete(self, key: str):
            store.pop(key, None)

        async def publish(self, channel: str, message: str):
            published.append((channel, message))

        async def aclose(self):
            pass

    cache = SessionCache(redis_client=FakeAsyncRedis(), ttl_seconds=600)
    await cache.set_session_context("tenant-x", "sess-1", {"messages": [{"role": "user", "content": "hi"}]}, workspace_id="ws-1")
    assert "session:tenant-x:ws-1:sess-1" in store

    loaded = await cache.get_session_context("tenant-x", "sess-1", workspace_id="ws-1")
    assert loaded is not None and loaded["messages"][0]["content"] == "hi"

    await cache.publish_run_event("run-9", "delta", {"delta": "abc"})
    assert published and published[0][0] == "run_events:run-9"

    await cache.invalidate_session("tenant-x", "sess-1", workspace_id="ws-1")
    assert await cache.get_session_context("tenant-x", "sess-1", workspace_id="ws-1") is None
