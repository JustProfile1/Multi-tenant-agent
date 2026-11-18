import uuid

from qdrant_client import AsyncQdrantClient, models as qmodels
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.models import MemoryItem, MemoryVectorMap
from app.providers import embed
from app.settings import settings


COLLECTION = "agent_long_term_memory"


class MemoryService:
    def __init__(self) -> None:
        if settings.qdrant_url:
            self.client = AsyncQdrantClient(url=settings.qdrant_url)
        else:
            settings.qdrant_storage_path.mkdir(parents=True, exist_ok=True)
            self.client = AsyncQdrantClient(path=str(settings.qdrant_storage_path))

    async def _ensure_collection(self) -> None:
        if not await self.client.collection_exists(COLLECTION):
            await self.client.create_collection(
                collection_name=COLLECTION,
                vectors_config=qmodels.VectorParams(size=settings.embedding_dimension, distance=qmodels.Distance.COSINE),
            )

    async def save(self, db: AsyncSession, *, tenant_id: str, workspace_id: str,
                   session_id: str, content: str, scope: str = "session") -> str:
        text = content.strip()
        if not text or len(text) > 6000:
            raise ValueError("Memory must contain between 1 and 6000 characters")
        if scope not in {"workspace", "session"}:
            raise ValueError("Memory scope must be workspace or session")
        vector = await embed(text)
        await self._ensure_collection()
        memory_id = str(uuid.uuid4())
        point_id = str(uuid.uuid4())
        item = MemoryItem(
            id=memory_id,
            tenant_id=tenant_id,
            workspace_id=workspace_id,
            session_id=session_id if scope == "session" else None,
            scope=scope,
            content=text,
        )
        db.add(item)
        db.add(MemoryVectorMap(memory_id=memory_id, vector_point_id=point_id, collection_name=COLLECTION))
        await self.client.upsert(
            collection_name=COLLECTION,
            points=[qmodels.PointStruct(
                id=point_id,
                vector=vector,
                payload={"memory_id": memory_id, "tenant_id": tenant_id, "workspace_id": workspace_id,
                         "session_id": session_id if scope == "session" else "", "scope": scope},
            )],
        )
        await db.flush()
        return memory_id

    async def search(self, db: AsyncSession, *, tenant_id: str, workspace_id: str,
                     session_id: str, query: str, limit: int = 5) -> list[dict]:
        vector = await embed(query)
        await self._ensure_collection()
        result = await self.client.query_points(
            collection_name=COLLECTION,
            query=vector,
            query_filter=qmodels.Filter(must=[
                qmodels.FieldCondition(key="tenant_id", match=qmodels.MatchValue(value=tenant_id)),
                qmodels.FieldCondition(key="workspace_id", match=qmodels.MatchValue(value=workspace_id)),
            ], should=[
                qmodels.FieldCondition(key="scope", match=qmodels.MatchValue(value="workspace")),
                qmodels.FieldCondition(key="session_id", match=qmodels.MatchValue(value=session_id)),
            ]),
            limit=limit * 3,
            with_payload=True,
        )
        point_ids = [str(point.id) for point in result.points]
        if not point_ids:
            return []
        rows = (await db.execute(
            select(MemoryItem, MemoryVectorMap.vector_point_id)
            .join(MemoryVectorMap, MemoryVectorMap.memory_id == MemoryItem.id)
            .where(
                MemoryItem.tenant_id == tenant_id,
                MemoryItem.workspace_id == workspace_id,
                (MemoryItem.scope == "workspace") | (
                    (MemoryItem.scope == "session") & (MemoryItem.session_id == session_id)
                ),
                MemoryVectorMap.vector_point_id.in_(point_ids),
            )
        )).all()
        rank = {point_id: index for index, point_id in enumerate(point_ids)}
        rows.sort(key=lambda row: rank.get(row[1], 10**6))
        # Join IDs through the relational map. Vector payload must never choose the canonical row.
        by_point_id = {row[1]: row[0] for row in rows}
        output = []
        for point_id in point_ids:
            memory = by_point_id.get(point_id)
            if memory is not None:
                output.append({"memory_id": memory.id, "content": memory.content, "scope": memory.scope})
            if len(output) >= limit:
                break
        return output
