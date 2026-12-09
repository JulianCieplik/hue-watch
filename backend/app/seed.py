import argparse
import asyncio
import csv
import json
import uuid
from dataclasses import dataclass
from pathlib import Path

from sqlalchemy import null, select
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app.config import BACKEND_DIR, settings
from app.db import create_engine_for_url
from app.models import Mood
from app.schemas import MoodCreate
from app.services.embeddings import (
    EmbeddingProvider,
    GeminiEmbeddingProvider,
    format_document_text,
)

DEFAULT_SEED_CSV_PATH = BACKEND_DIR / "data" / "seed_moods.csv"
SEED_UUID_NAMESPACE = uuid.uuid5(uuid.NAMESPACE_DNS, "vectorglow.local.seed")


@dataclass(frozen=True, slots=True)
class SeedEntry:
    """Validated seed mood row parsed from seed_moods.csv."""

    slug: str
    mood: MoodCreate


@dataclass(frozen=True, slots=True)
class SeedResult:
    """Summary of an idempotent seed_moods execution."""

    total: int
    inserted: int
    skipped: int


def mood_id_for_slug(slug: str) -> uuid.UUID:
    """Compute a deterministic UUIDv5 for a seed mood slug."""
    cleaned = slug.strip()
    if not cleaned:
        raise ValueError("Seed mood slug must not be empty")
    return uuid.uuid5(SEED_UUID_NAMESPACE, cleaned)


def load_seed_moods(csv_path: Path = DEFAULT_SEED_CSV_PATH) -> list[SeedEntry]:
    """Load and validate seed moods from CSV against the locked MoodCreate schema."""
    entries: list[SeedEntry] = []
    seen_slugs: set[str] = set()

    with csv_path.open("r", encoding="utf-8", newline="") as handle:
        reader = csv.DictReader(handle)
        required_cols = {
            "slug",
            "title",
            "transcript",
            "scene_description",
            "palette_hex",
            "assignments",
        }
        if reader.fieldnames is None or not required_cols.issubset(set(reader.fieldnames)):
            missing = sorted(required_cols - set(reader.fieldnames or []))
            raise ValueError(f"Seed CSV missing required columns: {missing}")

        for line_num, row in enumerate(reader, start=2):
            slug = (row["slug"] or "").strip()
            if not slug:
                raise ValueError(f"Empty slug at CSV line {line_num}")
            if slug in seen_slugs:
                raise ValueError(f"Duplicate seed slug '{slug}' at CSV line {line_num}")
            seen_slugs.add(slug)

            palette_hex = json.loads(row["palette_hex"])
            assignments = json.loads(row["assignments"])
            mood = MoodCreate(
                id=mood_id_for_slug(slug),
                title=row["title"],
                transcript=row["transcript"],
                scene_description=row["scene_description"],
                palette_hex=palette_hex,
                assignments=assignments,
            )
            entries.append(SeedEntry(slug=slug, mood=mood))

    return entries


async def seed_moods(
    session: AsyncSession,
    embedder: EmbeddingProvider,
    *,
    csv_path: Path = DEFAULT_SEED_CSV_PATH,
) -> SeedResult:
    """Insert seed moods idempotently with use_count=0 and last_used_at=NULL."""
    entries = load_seed_moods(csv_path)
    if not entries:
        return SeedResult(total=0, inserted=0, skipped=0)

    all_ids = [entry.mood.id for entry in entries if entry.mood.id is not None]
    existing_ids = set(
        (await session.scalars(select(Mood.id).where(Mood.id.in_(all_ids)))).all()
    )
    pending = [entry for entry in entries if entry.mood.id not in existing_ids]

    if not pending:
        return SeedResult(total=len(entries), inserted=0, skipped=len(entries))

    rows_to_insert: list[dict[str, object]] = []
    for entry in pending:
        mood = entry.mood
        doc_text = format_document_text(
            mood.title,
            mood.transcript,
            mood.scene_description,
        )
        vector = await embedder.embed(doc_text, task_type="RETRIEVAL_DOCUMENT")
        rows_to_insert.append(
            {
                "id": mood.id,
                "title": mood.title,
                "transcript": mood.transcript,
                "scene_description": mood.scene_description,
                "palette_hex": mood.palette_hex,
                "assignments": [assignment.model_dump() for assignment in mood.assignments],
                "embedding": vector,
                "embedding_model": embedder.model_name,
                "use_count": 0,
                "last_used_at": null(),
            }
        )

    stmt = (
        pg_insert(Mood)
        .values(rows_to_insert)
        .on_conflict_do_nothing(index_elements=[Mood.id])
        .returning(Mood.id)
    )
    inserted_ids = (await session.execute(stmt)).scalars().all()
    await session.commit()

    inserted_count = len(inserted_ids)
    return SeedResult(
        total=len(entries),
        inserted=inserted_count,
        skipped=len(entries) - inserted_count,
    )


async def run_seed(*, csv_path: Path = DEFAULT_SEED_CSV_PATH, database_url: str | None = None) -> SeedResult:
    """CLI runner that seeds Postgres using GeminiEmbeddingProvider."""
    target_db_url = database_url or settings.database_url
    engine = create_engine_for_url(target_db_url)
    session_maker = async_sessionmaker(bind=engine, class_=AsyncSession, expire_on_commit=False)
    embedder = GeminiEmbeddingProvider(api_key=settings.gemini_api_key)

    try:
        async with session_maker() as session:
            return await seed_moods(session, embedder, csv_path=csv_path)
    finally:
        await embedder.aclose()
        await engine.dispose()


def main() -> None:
    parser = argparse.ArgumentParser(description="Idempotently seed VectorGlow moods into Postgres.")
    parser.add_argument(
        "--csv",
        type=Path,
        default=DEFAULT_SEED_CSV_PATH,
        help="Path to seed_moods.csv (default: backend/data/seed_moods.csv)",
    )
    parser.add_argument(
        "--database-url",
        type=str,
        default=None,
        help="Optional override for DATABASE_URL",
    )
    args = parser.parse_args()
    result = asyncio.run(run_seed(csv_path=args.csv, database_url=args.database_url))
    print(
        f"Seeded {result.inserted} moods "
        f"({result.skipped} skipped, {result.total} total in {args.csv.name})."
    )


if __name__ == "__main__":
    main()
