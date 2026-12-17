from __future__ import annotations

import json
import time
from typing import Any

from app.settings import settings


class _MemoryTTLCache:
    """In-process TTL fallback cache used when Redis is not configured or unavailable."""

    def __init__(self) -> None:
        self._store: dict[str, tuple[float, str]] = {}

    def get(self, key: str) -> str | None:
        item = self._store.get(key)
        if item is None:
            return None
        expires_at, payload = item
        if time.monotonic() > expires_at:
            self._store.pop(key, None)
            return None
        return payload

    def set(self, key: str, value: str, ttl_seconds: int) -> None:
        self._store[key] = (time.monotonic() + max(1, ttl_seconds), value)

    def delete(self, key: str) -> None:
        self._store.pop(key, None)

    def clear(self) -> None:
        self._store.clear()


class SessionCache:
    """
    L1 Short-Term Session Cache backed by Redis (when REDIS_URL is configured)
    with transparent in-memory TTL fallback for zero-infra local dev & tests.
    """

    def __init__(self, redis_url: str | None = None, ttl_seconds: int | None = None, redis_client: Any = None) -> None:
        self._redis_url = redis_url if redis_url is not None else settings.redis_url
        self._ttl_seconds = ttl_seconds if ttl_seconds is not None else settings.redis_session_ttl_seconds
        self._redis: Any = redis_client
        self._fallback = _MemoryTTLCache()
        self.hits = 0
        self.misses = 0
        self.invalidations = 0

    async def _get_redis(self) -> Any:
        if self._redis is not None:
            return self._redis
        if not self._redis_url:
            return None
        try:
            import redis.asyncio as aioredis

            self._redis = aioredis.from_url(self._redis_url, encoding="utf-8", decode_responses=True)
            return self._redis
        except Exception:
            return None

    @staticmethod
    def context_key(tenant_id: str, session_id: str, workspace_id: str | None = None) -> str:
        if workspace_id:
            return f"session:{tenant_id}:{workspace_id}:{session_id}"
        return f"session:{tenant_id}:{session_id}"

    async def get_session_context(
        self, tenant_id: str, session_id: str, workspace_id: str | None = None
    ) -> dict[str, Any] | None:
        key = self.context_key(tenant_id, session_id, workspace_id)
        raw: str | None = None
        client = await self._get_redis()
        if client is not None:
            try:
                raw = await client.get(key)
            except Exception:
                raw = self._fallback.get(key)
        else:
            raw = self._fallback.get(key)

        if raw is None:
            self.misses += 1
            return None
        self.hits += 1
        try:
            return json.loads(raw)
        except json.JSONDecodeError:
            return None

    async def set_session_context(
        self,
        tenant_id: str,
        session_id: str,
        payload: dict[str, Any],
        workspace_id: str | None = None,
        ttl_seconds: int | None = None,
    ) -> None:
        key = self.context_key(tenant_id, session_id, workspace_id)
        ttl = ttl_seconds if ttl_seconds is not None else self._ttl_seconds
        encoded = json.dumps(payload, ensure_ascii=False)
        client = await self._get_redis()
        if client is not None:
            try:
                await client.set(key, encoded, ex=max(1, ttl))
                return
            except Exception:
                pass
        self._fallback.set(key, encoded, ttl)

    async def invalidate_session(
        self, tenant_id: str, session_id: str, workspace_id: str | None = None
    ) -> None:
        self.invalidations += 1
        key = self.context_key(tenant_id, session_id, workspace_id)
        self._fallback.delete(key)
        client = await self._get_redis()
        if client is not None:
            try:
                await client.delete(key)
            except Exception:
                pass

    async def publish_run_event(self, run_id: str, event_name: str, data: dict[str, Any]) -> None:
        client = await self._get_redis()
        if client is not None:
            try:
                await client.publish(
                    f"run_events:{run_id}",
                    json.dumps({"event": event_name, "data": data}, ensure_ascii=False),
                )
            except Exception:
                pass

    async def close(self) -> None:
        if self._redis is not None:
            try:
                await self._redis.aclose()
            except Exception:
                pass
            self._redis = None
        self._fallback.clear()


session_cache = SessionCache()
