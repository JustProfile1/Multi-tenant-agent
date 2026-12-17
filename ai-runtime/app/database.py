from collections.abc import AsyncIterator
from pathlib import Path

from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine

from app.models import Base
from app.settings import ROOT, settings


database_url = settings.database_url
if database_url.startswith("sqlite"):
    settings.root_path.parent.mkdir(parents=True, exist_ok=True)
    prefix = "sqlite+aiosqlite:///"
    if database_url.startswith(prefix) and not database_url[len(prefix):].startswith(("/", ":")):
        relative_path = Path(database_url[len(prefix):])
        absolute_path = relative_path if relative_path.is_absolute() else ROOT / relative_path
        absolute_path.parent.mkdir(parents=True, exist_ok=True)
        database_url = prefix + absolute_path.as_posix()
    engine = create_async_engine(database_url, connect_args={"check_same_thread": False})
else:
    engine = create_async_engine(database_url, pool_pre_ping=True, pool_recycle=1800)

SessionFactory = async_sessionmaker(engine, expire_on_commit=False)


async def init_database() -> None:
    async with engine.begin() as connection:
        await connection.run_sync(Base.metadata.create_all)
        # SQLite create_all does not evolve an existing local database.
        if connection.dialect.name == "sqlite":
            await _ensure_sqlite_columns(connection, "agent_runs", (
                ("input_tokens", "INTEGER NOT NULL DEFAULT 0"),
                ("output_tokens", "INTEGER NOT NULL DEFAULT 0"),
                ("usage_precise", "BOOLEAN NOT NULL DEFAULT 1"),
                ("provider_request_ids_json", "TEXT NOT NULL DEFAULT '[]'"),
                ("served_provider", "VARCHAR(80)"),
                ("served_model", "VARCHAR(200)"),
                ("fallback_count", "INTEGER NOT NULL DEFAULT 0"),
                ("ttft_ms", "INTEGER"),
                ("context_stats_json", "TEXT"),
            ))
            await _ensure_sqlite_columns(connection, "session_contexts", (
                ("raw_tokens", "INTEGER NOT NULL DEFAULT 0"),
                ("compressed_tokens", "INTEGER NOT NULL DEFAULT 0"),
                ("saved_ratio", "REAL NOT NULL DEFAULT 0.0"),
            ))


async def _ensure_sqlite_columns(connection, table: str, definitions: tuple[tuple[str, str], ...]) -> None:
    result = await connection.exec_driver_sql(f"PRAGMA table_info({table})")
    columns = {row[1] for row in result.fetchall()}
    for name, definition in definitions:
        if name not in columns:
            await connection.exec_driver_sql(f"ALTER TABLE {table} ADD COLUMN {name} {definition}")


async def get_db() -> AsyncIterator[AsyncSession]:
    async with SessionFactory() as session:
        yield session
