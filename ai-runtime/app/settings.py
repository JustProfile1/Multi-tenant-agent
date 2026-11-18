from pathlib import Path

from pydantic_settings import BaseSettings, SettingsConfigDict


ROOT = Path(__file__).resolve().parents[2]


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=ROOT / ".env", env_file_encoding="utf-8", extra="ignore")

    internal_api_key: str = "dev-only-change-me"
    database_url: str = "sqlite+aiosqlite:///./.data/ai-runtime.db"
    qdrant_url: str | None = None
    qdrant_path: str = "./.data/qdrant"
    embedding_model: str = "openai/text-embedding-3-small"
    embedding_dimension: int = 1536
    context_max_tokens: int = 24_000
    context_recent_messages: int = 8
    agent_max_steps: int = 12
    workspaces_root: str = "./.data/workspaces"

    # Model picker catalog is driven from .env, not compiled into the UI.
    model_providers: str = "openai,anthropic,google,deepseek,qwen,groq,self_hosted"
    openai_models: str = "gpt-4.1-mini,gpt-4.1,o4-mini"
    anthropic_models: str = "claude-sonnet-4-5,claude-3-7-sonnet-20250219"
    google_models: str = "gemini-2.5-flash,gemini-2.5-pro"
    deepseek_models: str = "deepseek-chat,deepseek-reasoner"
    qwen_models: str = "qwen-plus,qwen-max"
    groq_models: str = "llama-3.3-70b-versatile"
    self_hosted_models: str = "qwen2.5-7b-instruct-q4_k_m"
    openai_label: str = "OpenAI"
    anthropic_label: str = "Anthropic"
    google_label: str = "Google Gemini"
    deepseek_label: str = "DeepSeek"
    qwen_label: str = "通义千问"
    groq_label: str = "Groq"
    self_hosted_label: str = "自部署 Llama"

    openai_api_key: str | None = None
    anthropic_api_key: str | None = None
    google_api_key: str | None = None
    deepseek_api_key: str | None = None
    dashscope_api_key: str | None = None
    groq_api_key: str | None = None
    tavily_api_key: str | None = None
    openai_base_url: str | None = None
    deepseek_base_url: str | None = "https://api.deepseek.com"
    dashscope_base_url: str | None = "https://dashscope.aliyuncs.com/compatible-mode/v1"
    self_hosted_api_key: str | None = None
    self_hosted_base_url: str | None = None

    @property
    def root_path(self) -> Path:
        path = Path(self.workspaces_root)
        return path if path.is_absolute() else ROOT / path

    @property
    def qdrant_storage_path(self) -> Path:
        path = Path(self.qdrant_path)
        return path if path.is_absolute() else ROOT / path


settings = Settings()
