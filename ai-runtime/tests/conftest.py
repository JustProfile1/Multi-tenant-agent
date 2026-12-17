from __future__ import annotations

import pytest
import pytest_asyncio
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine

from app.cache import SessionCache
from app.models import Base
from app.skills import SkillRegistry
from app.streaming import RunEventBus


@pytest_asyncio.fixture
async def db_session():
    engine = create_async_engine("sqlite+aiosqlite:///:memory:", connect_args={"check_same_thread": False})
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)
    factory = async_sessionmaker(engine, expire_on_commit=False)
    async with factory() as session:
        yield session
    await engine.dispose()


@pytest.fixture
def isolated_workspace(tmp_path, monkeypatch):
    from app.settings import settings

    ws_root = tmp_path / "workspaces"
    ws_root.mkdir(parents=True, exist_ok=True)
    monkeypatch.setattr(settings, "workspaces_root", str(ws_root))
    return ws_root


@pytest.fixture
def fresh_bus():
    return RunEventBus(cache=SessionCache(redis_url=""))


@pytest.fixture
def fresh_cache():
    return SessionCache(redis_url="")


@pytest.fixture
def fresh_skills():
    return SkillRegistry()
