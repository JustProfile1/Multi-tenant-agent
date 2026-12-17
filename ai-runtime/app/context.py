from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.cache import SessionCache, session_cache
from app.models import ChatMessage, SessionContext, utcnow
from app.providers import summarize
from app.settings import settings

try:
    import tiktoken

    _ENCODING = tiktoken.get_encoding("cl100k_base")
except Exception:
    _ENCODING = None


@dataclass
class ContextBuildResult:
    messages: list[dict[str, Any]]
    raw_tokens: int
    compressed_tokens: int
    saved_ratio: float
    compressed: bool
    cache_hit: bool = False

    def stats_dict(self) -> dict[str, Any]:
        return {
            "raw_tokens": self.raw_tokens,
            "compressed_tokens": self.compressed_tokens,
            "saved_ratio": round(self.saved_ratio, 4),
            "compressed": self.compressed,
            "cache_hit": self.cache_hit,
        }


def estimate_tokens(messages: list[dict[str, Any]]) -> int:
    """Accurate token estimator using tiktoken cl100k_base with fast fallback."""
    if not messages:
        return 0
    if _ENCODING is not None:
        total = 0
        for msg in messages:
            total += 4  # message framing overhead
            content = msg.get("content") or ""
            if isinstance(content, str):
                total += len(_ENCODING.encode(content))
            else:
                total += len(_ENCODING.encode(json.dumps(content, ensure_ascii=False)))
            if msg.get("tool_calls"):
                total += len(_ENCODING.encode(json.dumps(msg["tool_calls"], ensure_ascii=False)))
        return max(1, total)
    return max(1, sum(len(json.dumps(message, ensure_ascii=False)) for message in messages) // 3)


def _local_compress(summary: str, rows: list[ChatMessage], limit: int = 2400) -> str:
    """Deterministic bullet-point compression fallback when LLM summarizer is unavailable."""
    bullets: list[str] = []
    if summary:
        for line in summary.splitlines():
            clean = line.strip()
            if clean and not clean.startswith("[Earlier context"):
                bullets.append(clean)
    for row in rows:
        text = " ".join((row.content or "").split())
        if text:
            bullets.append(f"- {row.role}: {text[:160]}")
    result = "\n".join(bullets)
    if len(result) <= limit:
        return result
    return "[Earlier context compressed; key facts retained]\n" + result[-(limit - 50):]


def _serialize_row(row: ChatMessage) -> dict[str, Any]:
    item: dict[str, Any] = {"role": row.role, "content": row.content or ""}
    if row.tool_calls_json:
        item["tool_calls"] = json.loads(row.tool_calls_json)
    if row.tool_call_id:
        item["tool_call_id"] = row.tool_call_id
    return item


class ContextManager:
    """
    L1 (Redis/Memory short-term cache) + L2 (Sliding-window summary compression).
    Measures tokens strictly on (existing_summary + unsummarized_active_messages),
    avoiding the over-triggering bug of measuring all historical database rows.
    """

    def __init__(self, cache: SessionCache | None = None) -> None:
        self.cache = cache or session_cache

    async def invalidate(self, *, tenant_id: str, workspace_id: str, session_id: str) -> None:
        await self.cache.invalidate_session(tenant_id, session_id, workspace_id=workspace_id)

    async def build_with_stats(
        self,
        db: AsyncSession,
        *,
        tenant_id: str,
        workspace_id: str,
        session_id: str,
        provider: str,
        model: str,
    ) -> ContextBuildResult:
        cached = await self.cache.get_session_context(tenant_id, session_id, workspace_id=workspace_id)
        if cached is not None and isinstance(cached.get("messages"), list):
            return ContextBuildResult(
                messages=list(cached["messages"]),
                raw_tokens=int(cached.get("raw_tokens", 0)),
                compressed_tokens=int(cached.get("compressed_tokens", 0)),
                saved_ratio=float(cached.get("saved_ratio", 0.0)),
                compressed=bool(cached.get("compressed", False)),
                cache_hit=True,
            )

        rows = list(
            (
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
        )

        all_serialized = [_serialize_row(row) for row in rows]
        raw_tokens = estimate_tokens(all_serialized)

        context = await db.get(SessionContext, session_id)
        summary = context.summary if context else ""
        summarized_through_id = context.summarized_through_id if context else 0
        recent_count = max(2, settings.context_recent_messages)

        # Active (not-yet-summarized) window only — prevents re-triggering on already compressed history!
        active_rows = [row for row in rows if row.id > summarized_through_id]
        active_window_messages: list[dict[str, Any]] = []
        if summary:
            active_window_messages.append(
                {"role": "system", "content": f"Conversation summary (compressed older turns):\n{summary}"}
            )
        active_window_messages.extend(_serialize_row(row) for row in active_rows)

        compressed = False
        if len(active_rows) > recent_count and estimate_tokens(active_window_messages) > settings.context_max_tokens:
            pending_rows = active_rows[:-recent_count]
            prior = [f"Current summary:\n{summary}"] if summary else []
            prior.extend(f"{row.role}: {row.content}" for row in pending_rows if (row.content or "").strip())
            material = "\n".join(prior)
            try:
                new_summary = await summarize(material, provider, model)
                if not new_summary.strip():
                    new_summary = _local_compress(summary, pending_rows)
            except Exception:
                new_summary = _local_compress(summary, pending_rows)

            if context is None:
                context = SessionContext(
                    session_id=session_id,
                    tenant_id=tenant_id,
                    workspace_id=workspace_id,
                )
                db.add(context)
            context.summary = new_summary
            context.summarized_through_id = pending_rows[-1].id
            context.updated_at = utcnow()
            summary = new_summary
            summarized_through_id = pending_rows[-1].id
            compressed = True

        visible_rows = [row for row in rows if row.id > summarized_through_id]
        final_messages: list[dict[str, Any]] = []
        if summary:
            final_messages.append(
                {"role": "system", "content": f"Conversation summary (compressed older turns):\n{summary}"}
            )
        final_messages.extend(_serialize_row(row) for row in visible_rows)

        compressed_tokens = estimate_tokens(final_messages)
        saved_ratio = max(0.0, 1.0 - (compressed_tokens / raw_tokens)) if raw_tokens > 0 else 0.0

        if context is not None and (compressed or context.raw_tokens != raw_tokens):
            context.raw_tokens = raw_tokens
            context.compressed_tokens = compressed_tokens
            context.saved_ratio = saved_ratio
            await db.flush()

        result = ContextBuildResult(
            messages=final_messages,
            raw_tokens=raw_tokens,
            compressed_tokens=compressed_tokens,
            saved_ratio=saved_ratio,
            compressed=compressed or bool(summary),
            cache_hit=False,
        )
        await self.cache.set_session_context(
            tenant_id,
            session_id,
            {
                "messages": final_messages,
                "raw_tokens": raw_tokens,
                "compressed_tokens": compressed_tokens,
                "saved_ratio": saved_ratio,
                "compressed": result.compressed,
            },
            workspace_id=workspace_id,
        )
        return result

    async def build(
        self,
        db: AsyncSession,
        *,
        tenant_id: str,
        workspace_id: str,
        session_id: str,
        provider: str,
        model: str,
    ) -> list[dict[str, Any]]:
        res = await self.build_with_stats(
            db,
            tenant_id=tenant_id,
            workspace_id=workspace_id,
            session_id=session_id,
            provider=provider,
            model=model,
        )
        return res.messages
