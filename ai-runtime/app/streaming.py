from __future__ import annotations

import asyncio
import json
from collections import defaultdict, deque
from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from typing import Any

from app.cache import SessionCache, session_cache


TERMINAL_EVENTS = {"done", "error", "approval_required"}


@dataclass
class StreamFrame:
    event: str
    data: dict[str, Any]
    seq: int = 0


def format_sse(event: str, data: dict[str, Any]) -> str:
    payload = json.dumps(data, ensure_ascii=False)
    return f"event: {event}\ndata: {payload}\n\n"


class RunEventBus:
    """
    In-process async Pub/Sub event bus for SSE streaming with per-run ring-buffer replay
    and optional Redis Pub/Sub bridge for horizontal scaling.
    """

    def __init__(self, cache: SessionCache | None = None, history_limit: int = 512) -> None:
        self._cache = cache or session_cache
        self._history_limit = history_limit
        self._subscribers: dict[str, set[asyncio.Queue[StreamFrame | None]]] = defaultdict(set)
        self._history: dict[str, deque[StreamFrame]] = defaultdict(lambda: deque(maxlen=self._history_limit))
        self._seq: dict[str, int] = defaultdict(int)
        self._terminal: dict[str, StreamFrame] = {}

    async def publish(self, run_id: str, event: str, data: dict[str, Any]) -> StreamFrame:
        self._seq[run_id] += 1
        frame = StreamFrame(event=event, data=data, seq=self._seq[run_id])
        self._history[run_id].append(frame)
        if event in TERMINAL_EVENTS:
            self._terminal[run_id] = frame
        elif event == "step" and data.get("resumed"):
            # Clear prior approval_required terminal marker when a run resumes after HITL approval
            self._terminal.pop(run_id, None)

        for queue in list(self._subscribers.get(run_id, ())):
            try:
                queue.put_nowait(frame)
            except asyncio.QueueFull:
                pass

        await self._cache.publish_run_event(run_id, event, data)
        return frame

    def reset_terminal(self, run_id: str) -> None:
        self._terminal.pop(run_id, None)

    def clear_run(self, run_id: str) -> None:
        self._history.pop(run_id, None)
        self._terminal.pop(run_id, None)
        self._seq.pop(run_id, None)
        self._subscribers.pop(run_id, None)

    async def subscribe(
        self,
        run_id: str,
        *,
        replay_history: bool = True,
        heartbeat_seconds: float = 15.0,
    ) -> AsyncIterator[StreamFrame | None]:
        queue: asyncio.Queue[StreamFrame | None] = asyncio.Queue(maxsize=1024)
        self._subscribers[run_id].add(queue)
        last_sent_seq = 0
        try:
            if replay_history:
                for frame in list(self._history.get(run_id, ())):
                    last_sent_seq = max(last_sent_seq, frame.seq)
                    yield frame
                    if frame.event in TERMINAL_EVENTS and self._terminal.get(run_id) == frame:
                        return

            if run_id in self._terminal and self._terminal[run_id].seq <= last_sent_seq:
                return

            while True:
                try:
                    frame = await asyncio.wait_for(queue.get(), timeout=heartbeat_seconds)
                except asyncio.TimeoutError:
                    yield None  # Caller may send an SSE heartbeat comment
                    continue
                if frame is None:
                    break
                if frame.seq <= last_sent_seq:
                    continue
                last_sent_seq = frame.seq
                yield frame
                if frame.event in TERMINAL_EVENTS:
                    break
        finally:
            self._subscribers[run_id].discard(queue)
            if not self._subscribers[run_id]:
                self._subscribers.pop(run_id, None)


run_event_bus = RunEventBus()
