import math
import uuid
from collections.abc import AsyncIterator
from datetime import UTC, datetime, timedelta

import httpx
import pytest
from sqlalchemy import insert, null, select, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine
from sqlalchemy.pool import NullPool

from app.config import Settings, get_settings
from app.db import get_db
from app.main import app
from app.models import Mood
from app.services.embeddings import EMBEDDING_DIM, FakeEmbeddingProvider, TaskType, get_embedding_provider


def _valid_mood_payload(**overrides: object) -> dict[str, object]:
    payload: dict[str, object] = {
        "title": "Sunset Reading",
        "transcript": "warm cozy sunset reading",
        "scene_description": "Soft amber and coral tones for evening reading.",
        "palette_hex": ["#ff8c42", "#FFB563", "#3D2B56"],
        "assignments": [
            {"area": "Left", "hex": "#ff8c42", "palette_index": 0, "brightness": 75},
            {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 85},
            {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 55},
        ],
    }
    payload.update(overrides)
    return payload


class CountingFakeEmbedder(FakeEmbeddingProvider):
    """Fake embedder that tracks calls to prove idempotent duplicates skip embedding."""

    def __init__(self) -> None:
        super().__init__()
        self.call_count = 0

    async def embed(self, text: str, *, task_type: TaskType) -> list[float]:
        self.call_count += 1
        return await super().embed(text, task_type=task_type)


@pytest.fixture
async def test_session_maker() -> AsyncIterator[async_sessionmaker[AsyncSession]]:
    settings = get_settings()
    engine = create_async_engine(settings.test_database_url, poolclass=NullPool)
    session_maker = async_sessionmaker(bind=engine, class_=AsyncSession, expire_on_commit=False)

    async with engine.begin() as conn:
        await conn.execute(text("TRUNCATE TABLE moods"))

    yield session_maker

    async with engine.begin() as conn:
        await conn.execute(text("TRUNCATE TABLE moods"))
    await engine.dispose()


@pytest.fixture
def spy_embedder() -> CountingFakeEmbedder:
    return CountingFakeEmbedder()


@pytest.fixture
async def client(
    test_session_maker: async_sessionmaker[AsyncSession],
    spy_embedder: CountingFakeEmbedder,
) -> AsyncIterator[httpx.AsyncClient]:
    async def override_get_db() -> AsyncIterator[AsyncSession]:
        async with test_session_maker() as session:
            yield session

    def override_get_settings() -> Settings:
        return Settings(
            database_url=get_settings().test_database_url,
            test_database_url=get_settings().test_database_url,
            api_key=None,
        )

    app.dependency_overrides[get_db] = override_get_db
    app.dependency_overrides[get_embedding_provider] = lambda: spy_embedder
    app.dependency_overrides[get_settings] = override_get_settings

    try:
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app),
            base_url="http://testserver",
        ) as async_client:
            yield async_client
    finally:
        app.dependency_overrides.clear()


async def test_health_ok(client: httpx.AsyncClient) -> None:
    response = await client.get("/api/v1/health")
    assert response.status_code == 200
    assert response.json() == {"status": "ok", "db": "ok", "pgvector": "ok"}


async def test_health_returns_503_when_db_unavailable(client: httpx.AsyncClient) -> None:
    class BrokenSession:
        async def execute(self, *_args: object, **_kwargs: object) -> object:
            raise OperationalError("SELECT 1", {}, Exception("connection refused"))

    async def broken_db() -> AsyncIterator[BrokenSession]:
        yield BrokenSession()

    app.dependency_overrides[get_db] = broken_db
    response = await client.get("/api/v1/health")
    assert response.status_code == 503
    body = response.json()
    assert body["code"] == "DB_UNAVAILABLE"
    assert body["status"] == "error"
    assert body["db"] == "error"


async def test_post_mood_idempotent_create_and_duplicate_no_reembed(
    client: httpx.AsyncClient,
    test_session_maker: async_sessionmaker[AsyncSession],
    spy_embedder: CountingFakeEmbedder,
) -> None:
    client_id = str(uuid.uuid4())
    payload = _valid_mood_payload(id=client_id)

    first = await client.post("/api/v1/moods", json=payload)
    assert first.status_code == 201
    first_body = first.json()
    assert first_body["id"] == client_id
    assert first_body["use_count"] == 1
    assert first_body["last_used_at"] is not None
    assert first_body["palette_hex"] == ["#FF8C42", "#FFB563", "#3D2B56"]
    assert first_body["assignments"][0]["palette_index"] == 0
    assert first_body["assignments"][0]["hex"] == "#FF8C42"
    assert first_body["assignments"][0]["area"] == "Left"
    assert first_body["assignments"][0]["brightness"] == 75
    assert "embedding" not in first_body
    assert spy_embedder.call_count == 1

    # Duplicate POST with the same client UUID returns 200 and skips embedding computation.
    second = await client.post("/api/v1/moods", json=payload)
    assert second.status_code == 200
    second_body = second.json()
    assert second_body["id"] == client_id
    assert second_body["use_count"] == 1
    assert "embedding" not in second_body
    assert spy_embedder.call_count == 1

    # Verify only 1 row is stored and its persisted vector is 768-d L2-normalized.
    async with test_session_maker() as session:
        rows = (await session.scalars(select(Mood))).all()
        assert len(rows) == 1
        vec = list(rows[0].embedding)
        assert len(vec) == EMBEDDING_DIM
        norm = math.sqrt(sum(float(x) * float(x) for x in vec))
        assert abs(norm - 1.0) < 1e-5


@pytest.mark.parametrize(
    "bad_overrides",
    [
        {"palette_hex": ["#FF8C42", "not-a-hex", "#3D2B56"]},
        {"palette_hex": ["#FF8C42", "#12345", "#3D2B56"]},
        {"palette_hex": ["#FF8C42", "#FFB563"]},  # fewer than 3
        {"palette_hex": ["#111111", "#222222", "#333333", "#444444", "#555555", "#666666", "#777777"]},
        {
            "assignments": [
                {"area": "Left", "hex": "#FF8C42", "palette_index": 3, "brightness": 75}
            ]
        },  # palette_index out of range for 3-stop palette
        {
            "assignments": [
                {"area": "Left", "hex": "#FF8C42", "palette_index": -1, "brightness": 75}
            ]
        },
        {
            "assignments": [
                {"area": "Left", "hex": "BADHEX", "palette_index": 0, "brightness": 75}
            ]
        },
        {
            "assignments": [
                {"area": "LEFT", "hex": "#FF8C42", "palette_index": 0, "brightness": 75}
            ]
        },  # wrong area casing
        {
            "assignments": [
                {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 0}
            ]
        },  # brightness below 1
        {
            "assignments": [
                {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 101}
            ]
        },  # brightness above 100
        {
            "assignments": [
                {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 0.75}
            ]
        },  # 0..1 float instead of 1..100 int
        {"assignments": []},
        {"title": "   "},
        {"title": "x" * 121},
        {"transcript": ""},
        {"scene_description": "   "},
    ],
)
async def test_post_mood_validation_errors_return_422(
    client: httpx.AsyncClient,
    bad_overrides: dict[str, object],
) -> None:
    response = await client.post("/api/v1/moods", json=_valid_mood_payload(**bad_overrides))
    assert response.status_code == 422


async def test_get_moods_ordering_limit_and_omits_embedding(
    client: httpx.AsyncClient,
    test_session_maker: async_sessionmaker[AsyncSession],
    spy_embedder: CountingFakeEmbedder,
) -> None:
    base_time = datetime(2026, 12, 9, 12, 0, tzinfo=UTC)
    vec = await spy_embedder.embed("seed", task_type="RETRIEVAL_DOCUMENT")

    rows = [
        {
            "id": uuid.uuid4(),
            "title": "Null Older",
            "transcript": "null older",
            "scene_description": "desc",
            "palette_hex": ["#111111", "#222222", "#333333"],
            "assignments": [{"area": "Left", "hex": "#111111", "palette_index": 0, "brightness": 50}],
            "embedding": vec,
            "embedding_model": spy_embedder.model_name,
            "use_count": 0,
            "created_at": base_time - timedelta(hours=4),
            "last_used_at": null(),
        },
        {
            "id": uuid.uuid4(),
            "title": "Null Newer",
            "transcript": "null newer",
            "scene_description": "desc",
            "palette_hex": ["#111111", "#222222", "#333333"],
            "assignments": [{"area": "Left", "hex": "#111111", "palette_index": 0, "brightness": 50}],
            "embedding": vec,
            "embedding_model": spy_embedder.model_name,
            "use_count": 0,
            "created_at": base_time - timedelta(hours=1),
            "last_used_at": null(),
        },
        {
            "id": uuid.uuid4(),
            "title": "Used Older",
            "transcript": "used older",
            "scene_description": "desc",
            "palette_hex": ["#111111", "#222222", "#333333"],
            "assignments": [{"area": "Left", "hex": "#111111", "palette_index": 0, "brightness": 50}],
            "embedding": vec,
            "embedding_model": spy_embedder.model_name,
            "use_count": 2,
            "created_at": base_time - timedelta(hours=3),
            "last_used_at": base_time - timedelta(minutes=30),
        },
        {
            "id": uuid.uuid4(),
            "title": "Used Newer",
            "transcript": "used newer",
            "scene_description": "desc",
            "palette_hex": ["#111111", "#222222", "#333333"],
            "assignments": [{"area": "Left", "hex": "#111111", "palette_index": 0, "brightness": 50}],
            "embedding": vec,
            "embedding_model": spy_embedder.model_name,
            "use_count": 3,
            "created_at": base_time - timedelta(hours=5),
            "last_used_at": base_time,
        },
    ]
    async with test_session_maker() as session:
        await session.execute(insert(Mood).values(rows))
        await session.commit()

    full_resp = await client.get("/api/v1/moods")
    assert full_resp.status_code == 200
    items = full_resp.json()["items"]
    assert [item["title"] for item in items] == [
        "Used Newer",
        "Used Older",
        "Null Newer",
        "Null Older",
    ]
    assert items[2]["last_used_at"] is None
    assert items[3]["last_used_at"] is None
    assert all("embedding" not in item for item in items)

    limited_resp = await client.get("/api/v1/moods?limit=2")
    assert limited_resp.status_code == 200
    assert [item["title"] for item in limited_resp.json()["items"]] == [
        "Used Newer",
        "Used Older",
    ]

    invalid_limit = await client.get("/api/v1/moods?limit=201")
    assert invalid_limit.status_code == 422


async def test_use_and_delete_lifecycle(client: httpx.AsyncClient) -> None:
    create_resp = await client.post("/api/v1/moods", json=_valid_mood_payload())
    assert create_resp.status_code == 201
    created = create_resp.json()
    mood_id = created["id"]
    assert created["use_count"] == 1

    use_resp = await client.post(f"/api/v1/moods/{mood_id}/use")
    assert use_resp.status_code == 200
    used = use_resp.json()
    assert used["use_count"] == 2
    assert "embedding" not in used
    assert datetime.fromisoformat(used["last_used_at"]) >= datetime.fromisoformat(
        created["last_used_at"]
    )

    delete_resp = await client.delete(f"/api/v1/moods/{mood_id}")
    assert delete_resp.status_code == 204
    assert delete_resp.content == b""

    use_after_delete = await client.post(f"/api/v1/moods/{mood_id}/use")
    assert use_after_delete.status_code == 404

    delete_again = await client.delete(f"/api/v1/moods/{mood_id}")
    assert delete_again.status_code == 404

    list_resp = await client.get("/api/v1/moods")
    assert list_resp.status_code == 200
    assert list_resp.json() == {"items": []}


async def test_optional_api_key_enforced_only_when_set(client: httpx.AsyncClient) -> None:
    app.dependency_overrides[get_settings] = lambda: Settings(
        database_url=get_settings().test_database_url,
        test_database_url=get_settings().test_database_url,
        api_key="lan-secret-123",
    )

    health_resp = await client.get("/api/v1/health")
    assert health_resp.status_code == 200

    missing_key = await client.get("/api/v1/moods")
    assert missing_key.status_code == 401

    wrong_key = await client.get("/api/v1/moods", headers={"X-API-Key": "wrong"})
    assert wrong_key.status_code == 401

    valid_key = await client.get("/api/v1/moods", headers={"X-API-Key": "lan-secret-123"})
    assert valid_key.status_code == 200
