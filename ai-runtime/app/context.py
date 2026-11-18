import json

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.models import ChatMessage, SessionContext, utcnow
from app.providers import summarize
from app.settings import settings


def estimate_tokens(messages: list[dict]) -> int:
    # A deliberately conservative rough estimate; provider tokenizers vary.
    return max(1, sum(len(json.dumps(message, ensure_ascii=False)) for message in messages) // 3)


def _local_compress(summary: str, rows: list[ChatMessage], limit: int = 5000) -> str:
    """Deterministic fallback that preserves message attribution when no summarizer is configured."""
    chunks = [f"Existing summary:\n{summary}"] if summary else []
    for row in rows:
        text = row.content.strip()
        if text:
            chunks.append(f"{row.role}: {text[:900]}")
    result = "\n".join(chunks)
    if len(result) <= limit:
        return result
    return "[Earlier context compressed; newest details retained]\n" + result[-(limit - 52):]


class ContextManager:
    async def build(self, db: AsyncSession, *, tenant_id: str, workspace_id: str,
                    session_id: str, provider: str, model: str) -> list[dict]:
        rows = list((await db.scalars(
            select(ChatMessage)
            .where(ChatMessage.tenant_id == tenant_id,
                   ChatMessage.workspace_id == workspace_id,
                   ChatMessage.session_id == session_id)
            .order_by(ChatMessage.id.asc())
        )).all())
        context = await db.get(SessionContext, session_id)
        summary = context.summary if context else ""
        recent_count = max(2, settings.context_recent_messages)
        cutoff = max(0, len(rows) - recent_count)
        if cutoff:
            old_rows = rows[:cutoff]
            pending_rows = [row for row in old_rows if row.id > (context.summarized_through_id if context else 0)]
            candidate = [{"role": row.role, "content": row.content} for row in rows]
            if pending_rows and estimate_tokens(candidate) > settings.context_max_tokens:
                prior = [f"Current summary:\n{summary}"] if summary else []
                prior.extend(f"{row.role}: {row.content}" for row in pending_rows)
                material = "\n".join(prior)
                try:
                    new_summary = await summarize(material, provider, model)
                except Exception:
                    new_summary = _local_compress(summary, pending_rows)
                if context is None:
                    context = SessionContext(
                        session_id=session_id, tenant_id=tenant_id, workspace_id=workspace_id,
                    )
                    db.add(context)
                context.summary = new_summary
                context.summarized_through_id = old_rows[-1].id
                context.updated_at = utcnow()
                await db.flush()
                summary = new_summary

        visible_rows = rows
        if context and context.summarized_through_id:
            visible_rows = [row for row in rows if row.id > context.summarized_through_id]
        messages: list[dict] = []
        if summary:
            messages.append({"role": "system", "content": f"Conversation summary (compressed older turns):\n{summary}"})
        for row in visible_rows:
            item: dict = {"role": row.role, "content": row.content or ""}
            if row.tool_calls_json:
                item["tool_calls"] = json.loads(row.tool_calls_json)
            if row.tool_call_id:
                item["tool_call_id"] = row.tool_call_id
            messages.append(item)
        return messages
