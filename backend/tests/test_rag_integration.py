import math
from collections.abc import AsyncIterator

import httpx
import pytest
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine
from sqlalchemy.pool import NullPool

from app.config import Settings, get_settings
from app.db import get_db
from app.main import app
from app.models import Mood
from app.seed import load_seed_moods, seed_moods
from app.services.embeddings import (
    DEFAULT_GEMINI_EMBEDDING_MODEL,
    EMBEDDING_DIM,
    GeminiEmbeddingProvider,
    get_embedding_provider,
)

pytestmark = pytest.mark.integration

PARAPHRASED_HIT_CASES: list[tuple[str, str]] = [
    ("I want to read a book with warm evening light", "Sunset Reading"),
    ("watching the soccer game Ireland against Poland", "Poland vs. Ireland Match"),
    ("bright white desk light for working in the morning", "Morning Daylight Focus"),
    ("chill lo-fi beats while it rains outside", "Rainy Evening Chill"),
    ("neon rave lights in a futuristic cyber city", "Cyberpunk Neon"),
    ("wood burning hearth in a mountain chalet", "Cabin Fireplace"),
    ("Swedish midsummer wildflowers and golden sky", "Midsummer in Sweden"),
    ("cheering for Brazil in the world cup match", "Brazil Football Night"),
    ("relaxing turquoise spa evening meditation", "Ocean Spa Unwind"),
]

UNRELATED_MISS_QUERIES: list[str] = [
    "quarterly tax audit spreadsheet formulas",
    "dentist root canal appointment reminder",
    "boiling spaghetti in salted water",
    "car engine oil filter replacement",
]

NOVEL_LIGHTING_QUERIES: list[str] = [
    "spooky halloween haunted house lights",
    "christmas tree holiday warm red and green",
    "cherry blossom spring morning in Kyoto",
    "deep red darkroom photography light",
]


@pytest.fixture
async def live_test_session_maker() -> AsyncIterator[async_sessionmaker[AsyncSession]]:
    settings = get_settings()
    if not settings.gemini_api_key.strip():
        pytest.skip("GEMINI_API_KEY is not configured in backend/.env")

    engine = create_async_engine(settings.test_database_url, poolclass=NullPool)
    session_maker = async_sessionmaker(bind=engine, class_=AsyncSession, expire_on_commit=False)

    async with engine.begin() as conn:
        await conn.execute(text("TRUNCATE TABLE moods"))

    yield session_maker

    async with engine.begin() as conn:
        await conn.execute(text("TRUNCATE TABLE moods"))
    await engine.dispose()


async def test_live_gemini_rag_recall_and_threshold_calibration(
    live_test_session_maker: async_sessionmaker[AsyncSession],
) -> None:
    app_settings = get_settings()
    embedder = GeminiEmbeddingProvider(api_key=app_settings.gemini_api_key)
    entries = load_seed_moods()

    async def override_get_db() -> AsyncIterator[AsyncSession]:
        async with live_test_session_maker() as session:
            yield session

    def override_get_settings() -> Settings:
        return Settings(
            database_url=app_settings.test_database_url,
            test_database_url=app_settings.test_database_url,
            gemini_api_key=app_settings.gemini_api_key,
            embedding_threshold=app_settings.embedding_threshold,
            api_key=None,
        )

    app.dependency_overrides[get_db] = override_get_db
    app.dependency_overrides[get_embedding_provider] = lambda: embedder
    app.dependency_overrides[get_settings] = override_get_settings

    try:
        async with live_test_session_maker() as session:
            first_seed = await seed_moods(session, embedder)
            assert first_seed.inserted == len(entries)
            second_seed = await seed_moods(session, embedder)
            assert second_seed.inserted == 0
            assert second_seed.skipped == len(entries)

            rows = (await session.scalars(select(Mood))).all()
            assert len(rows) == len(entries)
            for row in rows:
                assert row.embedding_model == DEFAULT_GEMINI_EMBEDDING_MODEL
                assert row.use_count == 0
                assert row.last_used_at is None
                vec = list(row.embedding)
                assert len(vec) == EMBEDDING_DIM
                norm = math.sqrt(sum(float(x) * float(x) for x in vec))
                assert abs(norm - 1.0) < 1e-5

        hit_scores: list[float] = []
        miss_scores: list[float] = []
        novel_scores: list[float] = []

        print("\n=== Gemini Embedding Calibration (gemini-embedding-001, 768-d L2-normalized) ===")
        print(f"{'KIND':<6} | {'TOP1':<7} | {'TOP2':<7} | {'GAP':<7} | {'TOP1 TITLE':<25} | QUERY")
        print("-" * 108)

        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app),
            base_url="http://testserver",
        ) as client:
            for query, expected_title in PARAPHRASED_HIT_CASES:
                resp = await client.post(
                    "/api/v1/moods/search",
                    json={"transcript": query, "top_k": 3},
                )
                assert resp.status_code == 200
                matches = resp.json()["matches"]
                assert len(matches) == 3
                top1 = matches[0]
                top2 = matches[1]
                gap = top1["similarity"] - top2["similarity"]
                hit_scores.append(top1["similarity"])
                print(
                    f"{'HIT':<6} | {top1['similarity']:.4f}  | {top2['similarity']:.4f}  | "
                    f"{gap:+.4f} | {top1['title']:<25} | {query}"
                )
                assert top1["title"] == expected_title, (
                    f"Expected top-1 '{expected_title}' for '{query}', "
                    f"got '{top1['title']}' ({top1['similarity']:.4f})"
                )

            for query in NOVEL_LIGHTING_QUERIES:
                resp = await client.post(
                    "/api/v1/moods/search",
                    json={"transcript": query, "top_k": 3},
                )
                assert resp.status_code == 200
                matches = resp.json()["matches"]
                assert len(matches) == 3
                top1 = matches[0]
                top2 = matches[1]
                gap = top1["similarity"] - top2["similarity"]
                novel_scores.append(top1["similarity"])
                print(
                    f"{'NOVEL':<6} | {top1['similarity']:.4f}  | {top2['similarity']:.4f}  | "
                    f"{gap:+.4f} | {top1['title']:<25} | {query}"
                )

            for query in UNRELATED_MISS_QUERIES:
                resp = await client.post(
                    "/api/v1/moods/search",
                    json={"transcript": query, "top_k": 3},
                )
                assert resp.status_code == 200
                matches = resp.json()["matches"]
                assert len(matches) == 3
                top1 = matches[0]
                top2 = matches[1]
                gap = top1["similarity"] - top2["similarity"]
                miss_scores.append(top1["similarity"])
                print(
                    f"{'MISS':<6} | {top1['similarity']:.4f}  | {top2['similarity']:.4f}  | "
                    f"{gap:+.4f} | {top1['title']:<25} | {query}"
                )

        min_hit = min(hit_scores)
        max_novel = max(novel_scores)
        max_miss = max(miss_scores)
        midpoint_vs_unrelated = (min_hit + max_miss) / 2.0
        midpoint_vs_novel = (min_hit + max_novel) / 2.0
        print("-" * 108)
        print(
            f"Summary: min(hit)={min_hit:.4f}, max(novel_lighting)={max_novel:.4f}, "
            f"max(unrelated)={max_miss:.4f} | "
            f"midpoint(hit/unrelated)={midpoint_vs_unrelated:.4f}, "
            f"midpoint(hit/novel)={midpoint_vs_novel:.4f}"
        )
        assert min_hit > max_miss, (
            f"Paraphrased hits ({min_hit:.4f}) did not cleanly separate from "
            f"unrelated misses ({max_miss:.4f})"
        )
    finally:
        app.dependency_overrides.clear()
        await embedder.aclose()
