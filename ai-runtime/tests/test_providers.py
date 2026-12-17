from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest

from app import providers
from app.settings import settings


class RateLimitError(Exception):
    def __init__(self, message: str = "Too many requests", status_code: int = 429):
        super().__init__(message)
        self.status_code = status_code


class BadRequestError(Exception):
    def __init__(self, message: str = "Invalid payload", status_code: int = 400):
        super().__init__(message)
        self.status_code = status_code


async def _fake_stream_chunks(chunks):
    for chunk in chunks:
        await asyncio.sleep(0.002)
        yield chunk


@pytest.mark.asyncio
async def test_exponential_backoff_retries_succeed_on_third_retry(monkeypatch):
    attempts = 0
    retry_records = []

    async def fake_completion_once(**kwargs):
        nonlocal attempts
        attempts += 1
        if attempts <= 3:
            raise RateLimitError(f"429 transient attempt {attempts}")
        return SimpleNamespace(
            id="req-ok",
            choices=[SimpleNamespace(message={"role": "assistant", "content": "Recovered!"})],
            usage={"prompt_tokens": 120, "completion_tokens": 30},
        )

    monkeypatch.setattr(providers, "_completion_once", fake_completion_once)

    async def on_retry(attempt_num, err, p, m):
        retry_records.append((attempt_num, p, m, type(err).__name__))

    result = await providers.stream_completion_with_fallback(
        provider="openai",
        model="gpt-4.1-mini",
        messages=[{"role": "user", "content": "hi"}],
        fallback_candidates=[("openai", "gpt-4.1-mini")],
        max_retries=3,
        retry_delay_seconds=0.001,
        on_retry=on_retry,
    )

    assert attempts == 4
    assert len(retry_records) == 3
    assert [r[0] for r in retry_records] == [1, 2, 3]
    assert result.content == "Recovered!"
    assert result.served_provider == "openai"
    assert result.fallback_used is False


@pytest.mark.asyncio
async def test_non_retryable_400_does_not_retry_same_provider(monkeypatch):
    attempts = 0

    async def fake_completion_once(**kwargs):
        nonlocal attempts
        attempts += 1
        raise BadRequestError("malformed prompt", status_code=400)

    monkeypatch.setattr(providers, "_completion_once", fake_completion_once)

    with pytest.raises(BadRequestError):
        await providers.stream_completion_with_fallback(
            provider="openai",
            model="gpt-4.1-mini",
            messages=[{"role": "user", "content": "bad"}],
            fallback_candidates=[("openai", "gpt-4.1-mini")],
            max_retries=3,
            retry_delay_seconds=0.001,
        )

    assert attempts == 1


@pytest.mark.asyncio
async def test_automatic_fallback_degradation_after_primary_exhausts_retries(monkeypatch):
    calls: list[tuple[str, str]] = []
    fallbacks: list[tuple[str, str, str, str]] = []

    async def fake_completion_once(**kwargs):
        pair = (kwargs["provider"], kwargs["model"])
        calls.append(pair)
        if kwargs["provider"] == "openai":
            raise RateLimitError("OpenAI outage", status_code=503)
        return SimpleNamespace(
            id="req-deepseek-1",
            choices=[SimpleNamespace(message={"role": "assistant", "content": "Served by DeepSeek"})],
            usage={"prompt_tokens": 200, "completion_tokens": 50},
        )

    monkeypatch.setattr(providers, "_completion_once", fake_completion_once)

    async def on_fallback(fp, fm, tp, tm, reason):
        fallbacks.append((fp, fm, tp, tm))

    result = await providers.stream_completion_with_fallback(
        provider="openai",
        model="gpt-4.1-mini",
        messages=[{"role": "user", "content": "hello"}],
        fallback_candidates=[("openai", "gpt-4.1-mini"), ("deepseek", "deepseek-chat")],
        max_retries=3,
        retry_delay_seconds=0.001,
        on_fallback=on_fallback,
    )

    # 1 initial + 3 retries on openai, then 1 succeeding call on deepseek
    assert calls.count(("openai", "gpt-4.1-mini")) == 4
    assert calls.count(("deepseek", "deepseek-chat")) == 1
    assert fallbacks == [("openai", "gpt-4.1-mini", "deepseek", "deepseek-chat")]
    assert result.fallback_used is True
    assert result.requested_provider == "openai"
    assert result.served_provider == "deepseek"
    assert result.served_model == "deepseek-chat"
    assert result.content == "Served by DeepSeek"
    assert result.usage_precise is True


@pytest.mark.asyncio
async def test_streaming_completion_yields_deltas_and_computes_ttft_and_tool_calls(monkeypatch):
    chunks = [
        {"id": "stream-1", "choices": [{"delta": {"content": "Hello "}}]},
        {"id": "stream-1", "choices": [{"delta": {"content": "Enterprise!"}}]},
        {
            "id": "stream-1",
            "choices": [
                {
                    "delta": {
                        "tool_calls": [
                            {"index": 0, "id": "call_1", "function": {"name": "read_file", "arguments": '{"path":'}}
                        ]
                    }
                }
            ],
        },
        {
            "id": "stream-1",
            "choices": [
                {
                    "delta": {
                        "tool_calls": [
                            {"index": 0, "function": {"arguments": '"README.md"}'}}
                        ]
                    }
                }
            ],
        },
        {"id": "stream-1", "choices": [], "usage": {"prompt_tokens": 310, "completion_tokens": 45}},
    ]

    async def fake_completion_once(**kwargs):
        assert kwargs.get("stream") is True
        return _fake_stream_chunks(chunks)

    monkeypatch.setattr(providers, "_completion_once", fake_completion_once)

    deltas: list[tuple[str, int | None]] = []

    async def on_delta(text, ttft):
        deltas.append((text, ttft))

    result = await providers.stream_completion_with_fallback(
        provider="openai",
        model="gpt-4.1-mini",
        messages=[{"role": "user", "content": "read readme"}],
        fallback_candidates=[("openai", "gpt-4.1-mini")],
        stream=True,
        on_delta=on_delta,
    )

    assert [d[0] for d in deltas] == ["Hello ", "Enterprise!"]
    assert result.content == "Hello Enterprise!"
    assert result.ttft_ms is not None and result.ttft_ms >= 1
    assert result.input_tokens == 310
    assert result.output_tokens == 45
    assert result.usage_precise is True
    assert len(result.tool_calls) == 1
    assert result.tool_calls[0]["function"]["name"] == "read_file"
    assert result.tool_calls[0]["function"]["arguments"] == '{"path":"README.md"}'


def test_parse_and_resolve_fallback_chains(monkeypatch):
    monkeypatch.setattr(
        settings,
        "model_fallback_chains",
        "openai:deepseek/deepseek-chat,qwen/qwen-plus;openai/gpt-4.1:anthropic/claude-sonnet-4-5",
    )
    monkeypatch.setattr(settings, "deepseek_api_key", "sk-ds")
    monkeypatch.setattr(settings, "dashscope_api_key", "sk-qw")
    monkeypatch.setattr(settings, "anthropic_api_key", None)
    monkeypatch.setattr(settings, "google_api_key", None)
    monkeypatch.setattr(settings, "groq_api_key", None)
    monkeypatch.setattr(settings, "self_hosted_base_url", None)

    candidates = providers.resolve_fallback_candidates("openai", "gpt-4.1")
    assert candidates[0] == ("openai", "gpt-4.1")
    assert ("anthropic", "claude-sonnet-4-5") in candidates
    assert ("deepseek", "deepseek-chat") in candidates
    assert ("qwen", "qwen-plus") in candidates
