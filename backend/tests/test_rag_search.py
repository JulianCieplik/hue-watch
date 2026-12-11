import math
import uuid
from collections.abc import AsyncIterator
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from google.genai import errors as genai_errors
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine
from sqlalchemy.pool import NullPool

from app.config import Settings, get_settings
from app.db import get_db
from app.main import app
from app.models import Mood
from app.seed import load_seed_moods, mood_id_for_slug, seed_moods
from app.services.embeddings import (
    DEFAULT_GEMINI_EMBEDDING_MODEL,
    EMBEDDING_DIM,
    EmbeddingUnavailableError,
    FakeEmbeddingProvider,
    GeminiEmbeddingProvider,
    TaskType,
    get_embedding_provider,
    l2_normalize,
)


def _basis_vec(weights: dict[int, float]) -> list[float]:
    vec = [0.0] * EMBEDDING_DIM
    for idx, val in weights.items():
        vec[idx] = val
    return l2_normalize(vec)


class ScriptedEmbeddingProvider:
    """Controllable offline embedder for deterministic cosine distance and boundary tests."""

    def __init__(self, vectors_by_call: dict[tuple[TaskType, str], list[float]]) -> None:
        self.model_name = "scripted-fake-001"
        self._vectors = vectors_by_call
        self.calls: list[tuple[TaskType, str]] = []

    async def embed(self, text: str, *, task_type: TaskType) -> list[float]:
        self.calls.append((task_type, text))
        vec = self._vectors.get((task_type, text))
        if vec is None:
            return await FakeEmbeddingProvider(self.model_name).embed(text, task_type=task_type)
        return l2_normalize(vec)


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
async def make_client(test_session_maker: async_sessionmaker[AsyncSession]):
    async def _create(
        embedder: object,
        *,
        embedding_threshold: float = 0.68,
        api_key: str | None = None,
    ) -> httpx.AsyncClient:
        async def override_get_db() -> AsyncIterator[AsyncSession]:
            async with test_session_maker() as session:
                yield session

        def override_get_settings() -> Settings:
            return Settings(
                database_url=get_settings().test_database_url,
                test_database_url=get_settings().test_database_url,
                gemini_api_key="test-key",
                embedding_threshold=embedding_threshold,
                api_key=api_key,
            )

        app.dependency_overrides[get_db] = override_get_db
        app.dependency_overrides[get_embedding_provider] = lambda: embedder
        app.dependency_overrides[get_settings] = override_get_settings

        return httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app),
            base_url="http://testserver",
        )

    yield _create
    app.dependency_overrides.clear()


def _mood_payload(title: str, transcript: str, scene_description: str) -> dict[str, object]:
    return {
        "title": title,
        "transcript": transcript,
        "scene_description": scene_description,
        "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
        "assignments": [
            {"area": "Left", "hex": "#FF8C42", "palette_index": 0, "brightness": 75},
            {"area": "Center", "hex": "#FFB563", "palette_index": 1, "brightness": 85},
            {"area": "Right", "hex": "#3D2B56", "palette_index": 2, "brightness": 55},
        ],
    }


def test_l2_normalize_unit_norm_and_guards() -> None:
    raw = [3.0, 4.0] + [0.0] * (EMBEDDING_DIM - 2)
    normalized = l2_normalize(raw)
    norm = math.sqrt(sum(x * x for x in normalized))
    assert abs(norm - 1.0) < 1e-5
    assert abs(normalized[0] - 0.6) < 1e-6
    assert abs(normalized[1] - 0.8) < 1e-6

    with pytest.raises(ValueError, match="zero"):
        l2_normalize([0.0] * EMBEDDING_DIM)

    with pytest.raises(ValueError, match="Expected 768-d"):
        l2_normalize([1.0, 2.0])

    with pytest.raises(ValueError, match="non-finite"):
        l2_normalize([float("nan")] + [0.0] * (EMBEDDING_DIM - 1))


async def test_fake_and_gemini_providers_l2_normalize_and_task_types() -> None:
    fake = FakeEmbeddingProvider()
    doc_vec = await fake.embed("Sunset. warm. amber glow", task_type="RETRIEVAL_DOCUMENT")
    query_vec = await fake.embed("warm", task_type="RETRIEVAL_QUERY")
    for vec in (doc_vec, query_vec):
        assert len(vec) == EMBEDDING_DIM
        norm = math.sqrt(sum(x * x for x in vec))
        assert abs(norm - 1.0) < 1e-5

    unnormalized = [2.0] * 4 + [0.0] * (EMBEDDING_DIM - 4)
    mock_embed_content = AsyncMock(
        return_value=SimpleNamespace(embeddings=[SimpleNamespace(values=unnormalized)])
    )
    mock_client = SimpleNamespace(
        aio=SimpleNamespace(models=SimpleNamespace(embed_content=mock_embed_content))
    )
    provider = GeminiEmbeddingProvider(api_key="dummy-key", client=mock_client)

    result = await provider.embed("cozy evening", task_type="RETRIEVAL_QUERY")
    assert provider.model_name == DEFAULT_GEMINI_EMBEDDING_MODEL
    assert len(result) == EMBEDDING_DIM
    assert abs(math.sqrt(sum(x * x for x in result)) - 1.0) < 1e-5
    assert abs(result[0] - 0.5) < 1e-6

    call_kwargs = mock_embed_content.await_args.kwargs
    assert call_kwargs["model"] == "gemini-embedding-001"
    assert call_kwargs["contents"] == "cozy evening"
    assert call_kwargs["config"].task_type == "RETRIEVAL_QUERY"
    assert call_kwargs["config"].output_dimensionality == 768


async def test_gemini_provider_maps_zero_norm_and_timeouts_to_unavailable() -> None:
    zero_client = SimpleNamespace(
        aio=SimpleNamespace(
            models=SimpleNamespace(
                embed_content=AsyncMock(
                    return_value=SimpleNamespace(
                        embeddings=[SimpleNamespace(values=[0.0] * EMBEDDING_DIM)]
                    )
                )
            )
        )
    )
    zero_provider = GeminiEmbeddingProvider(api_key="dummy-key", client=zero_client)
    with pytest.raises(EmbeddingUnavailableError, match="zero"):
        await zero_provider.embed("hello", task_type="RETRIEVAL_QUERY")

    timeout_client = SimpleNamespace(
        aio=SimpleNamespace(
            models=SimpleNamespace(
                embed_content=AsyncMock(side_effect=TimeoutError("timed out"))
            )
        )
    )
    timeout_provider = GeminiEmbeddingProvider(api_key="dummy-key", client=timeout_client)
    with pytest.raises(EmbeddingUnavailableError, match="timed out"):
        await timeout_provider.embed("hello", task_type="RETRIEVAL_QUERY")


async def test_search_cosine_ranking_boundary_and_threshold_fallback(make_client) -> None:
    # Use exact binary floats {0.5, -0.5} across first 4 dims so IEEE-754 float32 storage
    # in pgvector keeps cosine similarity exact at 1.0, 0.5, 0.0, and -0.5.
    query_vec = _basis_vec({0: 0.5, 1: 0.5, 2: 0.5, 3: 0.5})
    exact_vec = _basis_vec({0: 0.5, 1: 0.5, 2: 0.5, 3: 0.5})      # cos = 1.0
    boundary_vec = _basis_vec({0: 0.5, 1: 0.5, 2: 0.5, 3: -0.5})  # cos = 0.5
    orthog_vec = _basis_vec({0: 0.5, 1: 0.5, 2: -0.5, 3: -0.5})   # cos = 0.0
    opposite_vec = _basis_vec({0: 0.5, 1: -0.5, 2: -0.5, 3: -0.5})  # cos = -0.5

    vectors = {
        ("RETRIEVAL_DOCUMENT", "Exact Match. exact. desc exact"): exact_vec,
        ("RETRIEVAL_DOCUMENT", "Boundary Match. boundary. desc boundary"): boundary_vec,
        ("RETRIEVAL_DOCUMENT", "Orthogonal Match. orthog. desc orthog"): orthog_vec,
        ("RETRIEVAL_DOCUMENT", "Opposite Match. opposite. desc opposite"): opposite_vec,
        ("RETRIEVAL_QUERY", "find sunset"): query_vec,
    }
    embedder = ScriptedEmbeddingProvider(vectors)

    async with await make_client(embedder, embedding_threshold=0.5) as client:
        for title, transcript, desc in [
            ("Opposite Match", "opposite", "desc opposite"),
            ("Boundary Match", "boundary", "desc boundary"),
            ("Exact Match", "exact", "desc exact"),
            ("Orthogonal Match", "orthog", "desc orthog"),
        ]:
            resp = await client.post("/api/v1/moods", json=_mood_payload(title, transcript, desc))
            assert resp.status_code == 201

        # Omitting threshold falls back to server EMBEDDING_THRESHOLD (0.5).
        search_resp = await client.post(
            "/api/v1/moods/search",
            json={"transcript": "  find sunset  ", "top_k": 4},
        )
        assert search_resp.status_code == 200
        body = search_resp.json()
        assert body["query"] == "find sunset"
        assert body["threshold"] == 0.5
        matches = body["matches"]
        assert [m["title"] for m in matches] == [
            "Exact Match",
            "Boundary Match",
            "Orthogonal Match",
            "Opposite Match",
        ]
        assert matches[0]["similarity"] == pytest.approx(1.0, abs=1e-5)
        assert matches[0]["is_strong_match"] is True
        # Exact boundary: similarity == threshold -> is_strong_match is True.
        assert matches[1]["similarity"] == pytest.approx(0.5, abs=1e-5)
        assert matches[1]["is_strong_match"] is True
        # Weak matches remain in matches with is_strong_match=False.
        assert matches[2]["similarity"] == pytest.approx(0.0, abs=1e-5)
        assert matches[2]["is_strong_match"] is False
        assert matches[3]["similarity"] == pytest.approx(-0.5, abs=1e-5)
        assert matches[3]["is_strong_match"] is False
        assert all("embedding" not in m for m in matches)

        # Explicit null threshold also uses server default; top_k=2 limits rows.
        null_thresh_resp = await client.post(
            "/api/v1/moods/search",
            json={"transcript": "find sunset", "top_k": 2, "threshold": None},
        )
        assert null_thresh_resp.status_code == 200
        null_body = null_thresh_resp.json()
        assert null_body["threshold"] == 0.5
        assert [m["title"] for m in null_body["matches"]] == ["Exact Match", "Boundary Match"]

        # Explicit override threshold raises bar above 0.5.
        strict_resp = await client.post(
            "/api/v1/moods/search",
            json={"transcript": "find sunset", "threshold": 0.75},
        )
        assert strict_resp.status_code == 200
        strict_body = strict_resp.json()
        assert strict_body["threshold"] == 0.75
        assert [m["is_strong_match"] for m in strict_body["matches"]] == [True, False, False, False]

    assert embedder.calls[-1] == ("RETRIEVAL_QUERY", "find sunset")


@pytest.mark.parametrize(
    "bad_body",
    [
        {"transcript": "   "},
        {"transcript": ""},
        {"transcript": "x" * 1001},
        {"transcript": "valid", "top_k": 0},
        {"transcript": "valid", "top_k": 21},
        {"transcript": "valid", "top_k": True},
        {"transcript": "valid", "top_k": 2.5},
        {"transcript": "valid", "threshold": -0.01},
        {"transcript": "valid", "threshold": 1.01},
        {"transcript": "valid", "threshold": True},
    ],
)
async def test_search_validation_errors_return_422(make_client, bad_body: dict[str, object]) -> None:
    async with await make_client(FakeEmbeddingProvider()) as client:
        resp = await client.post("/api/v1/moods/search", json=bad_body)
        assert resp.status_code == 422


async def test_simulated_gemini_failure_returns_503_embedding_unavailable(make_client) -> None:
    failing_client = SimpleNamespace(
        aio=SimpleNamespace(
            models=SimpleNamespace(
                embed_content=AsyncMock(
                    side_effect=genai_errors.ServerError(
                        503, {"error": {"message": "overloaded"}}, None
                    )
                )
            )
        )
    )
    failing_provider = GeminiEmbeddingProvider(api_key="dummy-key", client=failing_client)

    async with await make_client(failing_provider) as client:
        search_resp = await client.post(
            "/api/v1/moods/search",
            json={"transcript": "warm reading glow"},
        )
        assert search_resp.status_code == 503
        assert search_resp.json()["code"] == "EMBEDDING_UNAVAILABLE"

        create_resp = await client.post(
            "/api/v1/moods",
            json=_mood_payload("Test", "warm reading", "desc"),
        )
        assert create_resp.status_code == 503
        assert create_resp.json()["code"] == "EMBEDDING_UNAVAILABLE"


async def test_missing_api_key_returns_503_embedding_unavailable(
    test_session_maker: async_sessionmaker[AsyncSession],
) -> None:
    async def override_get_db() -> AsyncIterator[AsyncSession]:
        async with test_session_maker() as session:
            yield session

    def override_get_settings() -> Settings:
        return Settings(
            database_url=get_settings().test_database_url,
            test_database_url=get_settings().test_database_url,
            gemini_api_key="",
            api_key=None,
        )

    app.dependency_overrides[get_db] = override_get_db
    app.dependency_overrides[get_settings] = override_get_settings

    try:
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app),
            base_url="http://testserver",
        ) as client:
            resp = await client.post("/api/v1/moods/search", json={"transcript": "cozy night"})
            assert resp.status_code == 503
            assert resp.json()["code"] == "EMBEDDING_UNAVAILABLE"
    finally:
        app.dependency_overrides.clear()


async def test_idempotent_seeding_and_recency_ordering(
    test_session_maker: async_sessionmaker[AsyncSession],
    make_client,
) -> None:
    entries = load_seed_moods()
    assert 12 <= len(entries) <= 15

    embedder = FakeEmbeddingProvider()
    async with test_session_maker() as session:
        first = await seed_moods(session, embedder)
        assert first.total == len(entries)
        assert first.inserted == len(entries)
        assert first.skipped == 0

        second = await seed_moods(session, embedder)
        assert second.total == len(entries)
        assert second.inserted == 0
        assert second.skipped == len(entries)

        rows = (await session.scalars(select(Mood))).all()
        assert len(rows) == len(entries)
        expected_ids = {mood_id_for_slug(entry.slug) for entry in entries}
        assert {row.id for row in rows} == expected_ids

        for row in rows:
            assert row.use_count == 0
            assert row.last_used_at is None
            vec = list(row.embedding)
            assert len(vec) == EMBEDDING_DIM
            norm = math.sqrt(sum(float(x) * float(x) for x in vec))
            assert abs(norm - 1.0) < 1e-5

    # Verify newly posted live mood (use_count=1, last_used_at != NULL) sorts ahead of seeded rows.
    async with await make_client(embedder) as client:
        live_resp = await client.post(
            "/api/v1/moods",
            json=_mood_payload("Live Watch Mood", "live test", "actively applied mood"),
        )
        assert live_resp.status_code == 201

        list_resp = await client.get("/api/v1/moods")
        assert list_resp.status_code == 200
        items = list_resp.json()["items"]
        assert len(items) == len(entries) + 1
        assert items[0]["title"] == "Live Watch Mood"
        assert items[0]["use_count"] == 1
        assert items[0]["last_used_at"] is not None
        assert all(item["use_count"] == 0 and item["last_used_at"] is None for item in items[1:])

        search_resp = await client.post(
            "/api/v1/moods/search",
            json={"transcript": "warm cozy sunset reading", "top_k": 5},
        )
        assert search_resp.status_code == 200
        assert len(search_resp.json()["matches"]) == 5
