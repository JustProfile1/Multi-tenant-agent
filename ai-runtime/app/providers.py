import asyncio
from collections.abc import Awaitable, Callable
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


async def _completion_once(
    *,
    provider: str,
    model: str,
    messages: list[dict[str, Any]],
    tools: list[dict[str, Any]] | None = None,
    reasoning: str = "medium",
    max_tokens: int = 4096,
) -> Any:
    from litellm import acompletion

    catalog = model_catalog()
    if provider not in catalog:
        raise ValueError(f"Unsupported or disabled model provider: {provider}")
    key, base_url = provider_credentials(provider)
    if provider == "self_hosted":
        if not base_url:
            raise RuntimeError("Self-hosted model URL is not configured; set SELF_HOSTED_BASE_URL in .env")
        # llama.cpp server supports the OpenAI API and commonly runs without key auth.
        key = key or "local-no-auth"
    elif not key:
        raise RuntimeError(f"No API key is configured for {catalog[provider]['label']}; set it in .env")

    kwargs: dict[str, Any] = {
        "model": model_id(provider, model), "messages": messages,
        "api_key": key, "max_tokens": max_tokens, "drop_params": True,
    }
    if base_url:
        kwargs["api_base"] = base_url
    if tools:
        kwargs.update(tools=tools, tool_choice="auto", parallel_tool_calls=False)
    if provider == "openai" and reasoning in {"low", "medium", "high"}:
        kwargs["reasoning_effort"] = reasoning
    return await acompletion(**kwargs)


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
            if status == 408 or status == 425 or status == 429 or status >= 500:
                return True
            if status >= 400:
                return False
        name = type(current).__name__.lower()
        if any(marker in name for marker in (
            "timeout", "connection", "ratelimit", "serviceunavailable", "internalserver", "temporar",
        )):
            return True
        current = current.__cause__ or current.__context__
    return False


async def completion_with_retries(
    *,
    on_retry: Callable[[int, Exception], Awaitable[None]] | None = None,
    max_retries: int = 3,
    retry_delay_seconds: float = 0.5,
    **kwargs: Any,
) -> Any:
    """Call a provider once, then retry transient failures up to three times by default."""
    for attempt in range(max_retries + 1):
        try:
            return await _completion_once(**kwargs)
        except Exception as error:
            if attempt >= max_retries or not retryable_completion_error(error):
                raise
            if on_retry is not None:
                await on_retry(attempt + 1, error)
            delay = min(retry_delay_seconds * (2 ** attempt), 2.0)
            if delay > 0:
                await asyncio.sleep(delay)
    raise RuntimeError("Provider retry loop exited unexpectedly")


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
            "openai": "OPENAI_API_KEY", "google": "GOOGLE_API_KEY", "gemini": "GOOGLE_API_KEY",
            "dashscope": "DASHSCOPE_API_KEY", "qwen": "DASHSCOPE_API_KEY",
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
    response = await completion_with_retries(
        provider=provider, model=model,
        messages=[
            {"role": "system", "content": (
                "Compress the conversation into a durable working summary. Preserve user goals, explicit "
                "constraints, decisions, facts with provenance, unresolved questions, and active work. "
                "Remove repetition and transient wording. Never invent details. Use concise bullet points."
            )},
            {"role": "user", "content": text},
        ],
        max_tokens=1200,
    )
    return response.choices[0].message.content or ""
