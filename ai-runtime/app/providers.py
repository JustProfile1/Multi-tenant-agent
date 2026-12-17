from __future__ import annotations

import asyncio
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from typing import Any

from app.settings import settings


KEY_FIELDS = {
    "openai": "openai_api_key",
    "anthropic": "anthropic_api_key",
    "google": "google_api_key",
    "deepseek": "deepseek_api_key",
    "qwen": "dashscope_api_key",
    "groq": "groq_api_key",
    "self_hosted": "self_hosted_api_key",
}
PREFIXES = {"google": "gemini", "qwen": "dashscope", "self_hosted": "openai"}


@dataclass
class CompletionResult:
    content: str
    tool_calls: list[dict[str, Any]] = field(default_factory=list)
    input_tokens: int = 0
    output_tokens: int = 0
    usage_precise: bool = False
    request_id: str | None = None
    served_provider: str = ""
    served_model: str = ""
    requested_provider: str = ""
    requested_model: str = ""
    fallback_used: bool = False
    fallback_events: list[dict[str, Any]] = field(default_factory=list)
    ttft_ms: int | None = None


def _csv(value: str) -> list[str]:
    return [item.strip() for item in value.split(",") if item.strip()]


def model_catalog() -> dict[str, dict[str, Any]]:
    catalog: dict[str, dict[str, Any]] = {}
    for provider in _csv(settings.model_providers):
        normalized = provider.lower().replace("-", "_")
        models = _csv(getattr(settings, f"{normalized}_models", ""))
        if not models:
            continue
        catalog[provider] = {
            "label": getattr(settings, f"{normalized}_label", provider),
            "models": models,
            "default_model": models[0],
        }
    return catalog


def is_provider_configured(provider: str) -> bool:
    key, base_url = provider_credentials(provider)
    if provider == "self_hosted":
        return bool(base_url)
    return bool(key)


def model_id(provider: str, model: str) -> str:
    catalog = model_catalog()
    if provider not in catalog:
        raise ValueError(f"Unsupported or disabled model provider: {provider}")
    model = model.strip()
    if model not in catalog[provider]["models"]:
        raise ValueError(f"Model is not enabled for {provider}: {model}")
    return f"{PREFIXES.get(provider, provider)}/{model}"


def provider_credentials(provider: str) -> tuple[str | None, str | None]:
    key_field = KEY_FIELDS.get(provider)
    key = getattr(settings, key_field) if key_field else None
    base_field = {
        "openai": "openai_base_url",
        "deepseek": "deepseek_base_url",
        "qwen": "dashscope_base_url",
        "self_hosted": "self_hosted_base_url",
    }.get(provider)
    base_url = getattr(settings, base_field) if base_field else None
    return key, base_url


def parse_fallback_chains(raw: str | None = None) -> dict[str, list[tuple[str, str]]]:
    """
    Parse MODEL_FALLBACK_CHAINS config:
      "openai:deepseek/deepseek-chat,qwen/qwen-plus;openai/gpt-4.1:anthropic/claude-sonnet-4-5"
    """
    source = settings.model_fallback_chains if raw is None else raw
    chains: dict[str, list[tuple[str, str]]] = {}
    if not source:
        return chains
    for rule in source.split(";"):
        rule = rule.strip()
        if not rule or ":" not in rule:
            continue
        key, targets_raw = rule.split(":", 1)
        key = key.strip()
        targets: list[tuple[str, str]] = []
        for target in targets_raw.split(","):
            target = target.strip()
            if "/" in target:
                p, m = target.split("/", 1)
                p, m = p.strip(), m.strip()
                if p and m:
                    targets.append((p, m))
        if key and targets:
            chains[key] = targets
    return chains


def resolve_fallback_candidates(
    provider: str,
    model: str,
    *,
    explicit_chains: dict[str, list[tuple[str, str]]] | None = None,
    only_configured_defaults: bool = True,
) -> list[tuple[str, str]]:
    """
    Returns an ordered list starting with the requested (provider, model) followed by
    explicit fallback targets (if configured) and smart default provider fallbacks.
    """
    candidates: list[tuple[str, str]] = [(provider, model)]
    seen: set[tuple[str, str]] = {(provider, model)}
    catalog = model_catalog()

    chains = explicit_chains if explicit_chains is not None else parse_fallback_chains()
    for lookup_key in (f"{provider}/{model}", provider):
        for cand_p, cand_m in chains.get(lookup_key, []):
            if (cand_p, cand_m) not in seen and cand_p in catalog and cand_m in catalog[cand_p]["models"]:
                seen.add((cand_p, cand_m))
                candidates.append((cand_p, cand_m))

    for fallback_provider in _csv(settings.default_fallback_order):
        if fallback_provider == provider or fallback_provider not in catalog:
            continue
        if only_configured_defaults and not is_provider_configured(fallback_provider):
            continue
        default_model = catalog[fallback_provider]["default_model"]
        if (fallback_provider, default_model) not in seen:
            seen.add((fallback_provider, default_model))
            candidates.append((fallback_provider, default_model))

    return candidates


def retryable_completion_error(error: Exception) -> bool:
    """Retry transient provider/network failures, but fail fast on invalid requests or credentials."""
    current: BaseException | None = error
    visited: set[int] = set()
    while current is not None and id(current) not in visited:
        visited.add(id(current))
        for attribute in ("status_code", "status"):
            status = getattr(current, attribute, None)
            try:
                status = int(status)
            except (TypeError, ValueError):
                continue
            if status in {408, 425, 429} or status >= 500:
                return True
            if status >= 400:
                return False
        name = type(current).__name__.lower()
        if any(
            marker in name
            for marker in (
                "timeout",
                "connection",
                "ratelimit",
                "serviceunavailable",
                "internalserver",
                "apiconnection",
                "badgateway",
                "temporar",
            )
        ):
            return True
        current = current.__cause__ or current.__context__
    return False


async def _completion_once(
    *,
    provider: str,
    model: str,
    messages: list[dict[str, Any]],
    tools: list[dict[str, Any]] | None = None,
    reasoning: str = "medium",
    max_tokens: int = 4096,
    stream: bool = False,
) -> Any:
    from litellm import acompletion

    catalog = model_catalog()
    if provider not in catalog:
        raise ValueError(f"Unsupported or disabled model provider: {provider}")
    key, base_url = provider_credentials(provider)
    if provider == "self_hosted":
        if not base_url:
            raise RuntimeError("Self-hosted model URL is not configured; set SELF_HOSTED_BASE_URL in .env")
        key = key or "local-no-auth"
    elif not key:
        raise RuntimeError(f"No API key is configured for {catalog[provider]['label']}; set it in .env")

    kwargs: dict[str, Any] = {
        "model": model_id(provider, model),
        "messages": messages,
        "api_key": key,
        "max_tokens": max_tokens,
        "drop_params": True,
        "stream": stream,
    }
    if stream:
        kwargs["stream_options"] = {"include_usage": True}
    if base_url:
        kwargs["api_base"] = base_url
    if tools:
        kwargs.update(tools=tools, tool_choice="auto", parallel_tool_calls=False)
    if provider == "openai" and reasoning in {"low", "medium", "high"}:
        kwargs["reasoning_effort"] = reasoning
    return await acompletion(**kwargs)


def _extract_usage_from_obj(obj: Any) -> tuple[int | None, int | None, str | None]:
    usage = getattr(obj, "usage", None)
    if usage is None and isinstance(obj, dict):
        usage = obj.get("usage")
    req_id = getattr(obj, "id", None)
    if req_id is None and isinstance(obj, dict):
        req_id = obj.get("id")
    if usage is None:
        return None, None, str(req_id) if req_id else None

    def _int_field(name: str) -> int | None:
        raw = usage.get(name) if isinstance(usage, dict) else getattr(usage, name, None)
        try:
            return max(0, int(raw)) if raw is not None else None
        except (TypeError, ValueError):
            return None

    return _int_field("prompt_tokens"), _int_field("completion_tokens"), str(req_id) if req_id else None


def _normalize_content(raw_content: Any) -> str:
    if raw_content is None:
        return ""
    if isinstance(raw_content, list):
        return "\n".join(part.get("text", "") for part in raw_content if isinstance(part, dict))
    return str(raw_content)


async def _consume_response(
    response: Any,
    *,
    started_at: float,
    on_delta: Callable[[str, int | None], Awaitable[None]] | None = None,
) -> CompletionResult:
    """Handles both LiteLLM async streaming iterators and standard non-streaming completion responses."""
    # Check if response is an async iterable (streaming response)
    if hasattr(response, "__aiter__"):
        content_parts: list[str] = []
        tool_call_accum: dict[int, dict[str, Any]] = {}
        prompt_tokens: int | None = None
        completion_tokens: int | None = None
        request_id: str | None = None
        ttft_ms: int | None = None

        async for chunk in response:
            p_tok, c_tok, req = _extract_usage_from_obj(chunk)
            if req and not request_id:
                request_id = req
            if p_tok is not None:
                prompt_tokens = p_tok
            if c_tok is not None:
                completion_tokens = c_tok

            choices = getattr(chunk, "choices", None)
            if choices is None and isinstance(chunk, dict):
                choices = chunk.get("choices")
            if not choices:
                continue
            first = choices[0]
            delta = getattr(first, "delta", None)
            if delta is None and isinstance(first, dict):
                delta = first.get("delta")
            if delta is None:
                continue

            delta_content = delta.get("content") if isinstance(delta, dict) else getattr(delta, "content", None)
            if delta_content:
                text = _normalize_content(delta_content)
                if text:
                    if ttft_ms is None:
                        ttft_ms = max(1, int((time.perf_counter() - started_at) * 1000))
                    content_parts.append(text)
                    if on_delta is not None:
                        await on_delta(text, ttft_ms)

            delta_tools = delta.get("tool_calls") if isinstance(delta, dict) else getattr(delta, "tool_calls", None)
            if delta_tools:
                if ttft_ms is None:
                    ttft_ms = max(1, int((time.perf_counter() - started_at) * 1000))
                for tc in delta_tools:
                    idx = tc.get("index", 0) if isinstance(tc, dict) else getattr(tc, "index", 0)
                    tc_id = tc.get("id") if isinstance(tc, dict) else getattr(tc, "id", None)
                    fn = tc.get("function") if isinstance(tc, dict) else getattr(tc, "function", None)
                    fn_name = (fn.get("name") if isinstance(fn, dict) else getattr(fn, "name", None)) if fn else None
                    fn_args = (fn.get("arguments") if isinstance(fn, dict) else getattr(fn, "arguments", None)) if fn else None

                    entry = tool_call_accum.setdefault(
                        int(idx or 0),
                        {"id": "", "type": "function", "function": {"name": "", "arguments": ""}},
                    )
                    if tc_id:
                        entry["id"] = tc_id
                    if fn_name:
                        entry["function"]["name"] += fn_name
                    if fn_args:
                        entry["function"]["arguments"] += fn_args

        ordered_tools = [tool_call_accum[k] for k in sorted(tool_call_accum.keys())]
        precise = prompt_tokens is not None and completion_tokens is not None
        return CompletionResult(
            content="".join(content_parts),
            tool_calls=ordered_tools,
            input_tokens=prompt_tokens or 0,
            output_tokens=completion_tokens or 0,
            usage_precise=precise,
            request_id=request_id,
            ttft_ms=ttft_ms,
        )

    # Non-streaming completion object
    ttft_ms = max(1, int((time.perf_counter() - started_at) * 1000))
    p_tok, c_tok, request_id = _extract_usage_from_obj(response)
    choices = getattr(response, "choices", None) or (response.get("choices") if isinstance(response, dict) else [])
    raw = choices[0].message if hasattr(choices[0], "message") else choices[0]["message"]
    msg = raw.model_dump(exclude_none=True) if hasattr(raw, "model_dump") else dict(raw)
    content = _normalize_content(msg.get("content"))
    if content and on_delta is not None:
        await on_delta(content, ttft_ms)
    calls = msg.get("tool_calls") or []
    precise = p_tok is not None and c_tok is not None
    return CompletionResult(
        content=content,
        tool_calls=calls,
        input_tokens=p_tok or 0,
        output_tokens=c_tok or 0,
        usage_precise=precise,
        request_id=request_id,
        ttft_ms=ttft_ms,
    )


async def completion_with_retries(
    *,
    on_retry: Callable[[int, Exception], Awaitable[None]] | None = None,
    max_retries: int = 3,
    retry_delay_seconds: float = 0.5,
    **kwargs: Any,
) -> Any:
    """Call a single provider once, then retry transient failures up to max_retries with exponential backoff."""
    for attempt in range(max_retries + 1):
        try:
            return await _completion_once(**kwargs)
        except Exception as error:
            if attempt >= max_retries or not retryable_completion_error(error):
                raise
            if on_retry is not None:
                await on_retry(attempt + 1, error)
            delay = min(retry_delay_seconds * (2 ** attempt), 4.0)
            if delay > 0:
                await asyncio.sleep(delay)
    raise RuntimeError("Provider retry loop exited unexpectedly")


async def stream_completion_with_fallback(
    *,
    provider: str,
    model: str,
    messages: list[dict[str, Any]],
    tools: list[dict[str, Any]] | None = None,
    reasoning: str = "medium",
    max_tokens: int = 4096,
    stream: bool = True,
    max_retries: int | None = None,
    retry_delay_seconds: float | None = None,
    fallback_candidates: list[tuple[str, str]] | None = None,
    on_retry: Callable[[int, Exception, str, str], Awaitable[None]] | None = None,
    on_fallback: Callable[[str, str, str, str, str], Awaitable[None]] | None = None,
    on_delta: Callable[[str, int | None], Awaitable[None]] | None = None,
) -> CompletionResult:
    """
    Executes multi-model routing with:
      1) Exponential backoff retries (default max 3) on transient errors per candidate model.
      2) Automatic fallback degradation across backup providers/models when primary exhausts retries.
      3) Streaming token delivery + accurate TTFT (ms) measurement.
    """
    retries = settings.max_provider_retries if max_retries is None else max_retries
    base_delay = settings.retry_base_delay_seconds if retry_delay_seconds is None else retry_delay_seconds
    candidates = fallback_candidates or resolve_fallback_candidates(provider, model)
    fallback_events: list[dict[str, Any]] = []
    last_error: Exception | None = None

    for idx, (cand_provider, cand_model) in enumerate(candidates):
        if idx > 0 and last_error is not None:
            prev_provider, prev_model = candidates[idx - 1]
            reason = f"{type(last_error).__name__}: {last_error}"
            event = {
                "from_provider": prev_provider,
                "from_model": prev_model,
                "to_provider": cand_provider,
                "to_model": cand_model,
                "reason": reason[:300],
            }
            fallback_events.append(event)
            if on_fallback is not None:
                await on_fallback(prev_provider, prev_model, cand_provider, cand_model, reason)

        for attempt in range(retries + 1):
            started_at = time.perf_counter()
            try:
                raw_response = await _completion_once(
                    provider=cand_provider,
                    model=cand_model,
                    messages=messages,
                    tools=tools,
                    reasoning=reasoning,
                    max_tokens=max_tokens,
                    stream=stream,
                )
                result = await _consume_response(raw_response, started_at=started_at, on_delta=on_delta)
                result.requested_provider = provider
                result.requested_model = model
                result.served_provider = cand_provider
                result.served_model = cand_model
                result.fallback_used = idx > 0
                result.fallback_events = fallback_events
                return result
            except Exception as error:
                last_error = error
                is_retryable = retryable_completion_error(error)
                if attempt < retries and is_retryable:
                    if on_retry is not None:
                        await on_retry(attempt + 1, error, cand_provider, cand_model)
                    delay = min(base_delay * (2 ** attempt), 4.0)
                    if delay > 0:
                        await asyncio.sleep(delay)
                    continue
                # Exhausted retries or non-retryable provider outage; degrade to next candidate if available
                break

    if last_error is not None:
        raise last_error
    raise RuntimeError("No candidate models available for completion")


async def embed(text: str) -> list[float]:
    from litellm import aembedding

    model = settings.embedding_model
    provider = model.split("/", 1)[0] if "/" in model else "openai"
    provider_alias = {"gemini": "google", "google_genai": "google", "dashscope": "qwen"}.get(provider, provider)
    key, base_url = provider_credentials(provider_alias)
    if provider_alias == "self_hosted":
        if not base_url:
            raise RuntimeError("Self-hosted embedding URL is not configured; set SELF_HOSTED_BASE_URL in .env")
        key = key or "local-no-auth"
    elif not key:
        key_name = {
            "openai": "OPENAI_API_KEY",
            "google": "GOOGLE_API_KEY",
            "gemini": "GOOGLE_API_KEY",
            "dashscope": "DASHSCOPE_API_KEY",
            "qwen": "DASHSCOPE_API_KEY",
        }.get(provider, "the provider API key")
        raise RuntimeError(f"Long-term memory embeddings need {key_name}; configure EMBEDDING_MODEL and its key in .env")
    if provider_alias == "self_hosted":
        model_name = model.split("/", 1)[-1]
        litellm_model = f"openai/{model_name}"
    else:
        litellm_model = model if "/" in model else f"openai/{model}"
    kwargs: dict[str, Any] = {"model": litellm_model, "input": [text], "api_key": key}
    if base_url:
        kwargs["api_base"] = base_url
    if provider == "openai":
        kwargs["dimensions"] = settings.embedding_dimension
    result = await aembedding(**kwargs)
    return result.data[0]["embedding"]


async def summarize(text: str, provider: str, model: str) -> str:
    result = await stream_completion_with_fallback(
        provider=provider,
        model=model,
        messages=[
            {
                "role": "system",
                "content": (
                    "Compress the conversation into a durable working summary. Preserve user goals, explicit "
                    "constraints, decisions, facts with provenance, unresolved questions, and active work. "
                    "Remove repetition and transient wording. Never invent details. Use concise bullet points."
                ),
            },
            {"role": "user", "content": text},
        ],
        max_tokens=1200,
        stream=False,
    )
    return result.content
