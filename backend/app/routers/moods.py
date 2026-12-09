import hmac
from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, HTTPException, Query, Response, Security, status
from fastapi.responses import JSONResponse
from fastapi.security import APIKeyHeader
from sqlalchemy import delete, func, select, text, update
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import defer

from app.config import Settings, get_settings
from app.db import get_db
from app.models import Mood
from app.schemas import (
    HealthResponse,
    MoodCreate,
    MoodListResponse,
    MoodOut,
    SearchMatch,
    SearchRequest,
    SearchResponse,
)
from app.services.embeddings import (
    EmbeddingProvider,
    format_document_text,
    get_embedding_provider,
)

api_key_header = APIKeyHeader(name="X-API-Key", auto_error=False)

_MOOD_RETURNING_COLUMNS = (
    Mood.id,
    Mood.title,
    Mood.transcript,
    Mood.scene_description,
    Mood.palette_hex,
    Mood.assignments,
    Mood.embedding_model,
    Mood.use_count,
    Mood.created_at,
    Mood.last_used_at,
)


async def require_api_key(
    provided_key: str | None = Security(api_key_header),
    app_settings: Settings = Depends(get_settings),
) -> None:
    """Enforce static X-API-Key header only when API_KEY is configured non-empty."""
    expected = app_settings.api_key
    if not expected:
        return
    if not provided_key or not hmac.compare_digest(provided_key, expected):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or missing X-API-Key header",
        )


health_router = APIRouter(prefix="/api/v1", tags=["health"])
moods_router = APIRouter(
    prefix="/api/v1/moods",
    tags=["moods"],
    dependencies=[Depends(require_api_key)],
)


@health_router.get(
    "/health",
    response_model=HealthResponse,
    response_model_exclude_none=True,
    responses={503: {"model": HealthResponse, "description": "Database or pgvector unavailable"}},
)
async def health_check(db: AsyncSession = Depends(get_db)) -> HealthResponse | JSONResponse:
    """Verify PostgreSQL connectivity and pgvector extension availability."""
    try:
        await db.execute(text("SELECT 1"))
        has_pgvector = bool(
            await db.scalar(
                text("SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector')")
            )
        )
    except (SQLAlchemyError, ConnectionError, TimeoutError) as exc:
        payload = HealthResponse(
            status="error",
            db="error",
            pgvector="error",
            code="DB_UNAVAILABLE",
            detail=f"Database connectivity check failed: {exc.__class__.__name__}",
        )
        return JSONResponse(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            content=payload.model_dump(exclude_none=True),
        )

    if not has_pgvector:
        payload = HealthResponse(
            status="error",
            db="ok",
            pgvector="error",
            code="DB_UNAVAILABLE",
            detail="pgvector extension is not installed",
        )
        return JSONResponse(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            content=payload.model_dump(exclude_none=True),
        )

    return HealthResponse(status="ok", db="ok", pgvector="ok")


@moods_router.get("", response_model=MoodListResponse)
async def list_moods(
    limit: int = Query(default=100, ge=1, le=200),
    db: AsyncSession = Depends(get_db),
) -> MoodListResponse:
    """List persisted moods ordered by recency (last_used_at DESC NULLS LAST, created_at DESC)."""
    stmt = (
        select(Mood)
        .options(defer(Mood.embedding))
        .order_by(Mood.last_used_at.desc().nulls_last(), Mood.created_at.desc())
        .limit(limit)
    )
    rows = (await db.scalars(stmt)).all()
    return MoodListResponse(items=[MoodOut.model_validate(row) for row in rows])


@moods_router.post(
    "",
    response_model=MoodOut,
    status_code=status.HTTP_201_CREATED,
    responses={
        200: {"model": MoodOut, "description": "Existing mood returned idempotently"},
        503: {"description": "Database or embedding service unavailable"},
    },
)
async def create_mood(
    payload: MoodCreate,
    response: Response,
    db: AsyncSession = Depends(get_db),
    embedder: EmbeddingProvider = Depends(get_embedding_provider),
) -> MoodOut:
    """Persist a mood idempotently without recomputing embeddings on duplicate client id."""
    if payload.id is not None:
        existing = await db.scalar(
            select(Mood).options(defer(Mood.embedding)).where(Mood.id == payload.id)
        )
        if existing is not None:
            response.status_code = status.HTTP_200_OK
            return MoodOut.model_validate(existing)

    doc_text = format_document_text(
        payload.title,
        payload.transcript,
        payload.scene_description,
    )
    vector = await embedder.embed(doc_text, task_type="RETRIEVAL_DOCUMENT")

    values: dict[str, Any] = {
        "title": payload.title,
        "transcript": payload.transcript,
        "scene_description": payload.scene_description,
        "palette_hex": payload.palette_hex,
        "assignments": [assignment.model_dump() for assignment in payload.assignments],
        "embedding": vector,
        "embedding_model": embedder.model_name,
        "use_count": 1,
        "last_used_at": func.now(),
    }
    if payload.id is not None:
        values["id"] = payload.id

    stmt = (
        pg_insert(Mood)
        .values(**values)
        .on_conflict_do_nothing(index_elements=[Mood.id])
        .returning(*_MOOD_RETURNING_COLUMNS)
    )
    inserted = (await db.execute(stmt)).mappings().one_or_none()
    await db.commit()

    if inserted is not None:
        response.status_code = status.HTTP_201_CREATED
        return MoodOut.model_validate(dict(inserted))

    # Concurrent duplicate inserted between pre-check and INSERT ... ON CONFLICT DO NOTHING.
    existing = await db.scalar(
        select(Mood).options(defer(Mood.embedding)).where(Mood.id == payload.id)
    )
    if existing is None:
        raise HTTPException(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            detail="Failed to resolve conflicting mood record",
        )
    response.status_code = status.HTTP_200_OK
    return MoodOut.model_validate(existing)


@moods_router.post(
    "/search",
    response_model=SearchResponse,
    responses={503: {"description": "Database or embedding service unavailable"}},
)
async def search_moods(
    payload: SearchRequest,
    db: AsyncSession = Depends(get_db),
    embedder: EmbeddingProvider = Depends(get_embedding_provider),
    app_settings: Settings = Depends(get_settings),
) -> SearchResponse:
    """Search persisted moods by pgvector cosine distance on RETRIEVAL_QUERY embedding."""
    effective_threshold = (
        payload.threshold if payload.threshold is not None else app_settings.embedding_threshold
    )
    query_vector = await embedder.embed(payload.transcript, task_type="RETRIEVAL_QUERY")

    distance_expr = Mood.embedding.cosine_distance(query_vector).label("distance")
    stmt = (
        select(*_MOOD_RETURNING_COLUMNS, distance_expr)
        .order_by(
            distance_expr.asc(),
            Mood.last_used_at.desc().nulls_last(),
            Mood.created_at.desc(),
        )
        .limit(payload.top_k)
    )
    rows = (await db.execute(stmt)).mappings().all()

    matches: list[SearchMatch] = []
    for row in rows:
        row_dict = dict(row)
        distance = float(row_dict.pop("distance"))
        similarity = max(-1.0, min(1.0, 1.0 - distance))
        matches.append(
            SearchMatch.model_validate(
                {
                    **row_dict,
                    "similarity": similarity,
                    "is_strong_match": similarity >= effective_threshold,
                }
            )
        )

    return SearchResponse(
        query=payload.transcript,
        threshold=effective_threshold,
        matches=matches,
    )


@moods_router.post("/{mood_id}/use", response_model=MoodOut)
async def mark_mood_used(
    mood_id: UUID,
    db: AsyncSession = Depends(get_db),
) -> MoodOut:
    """Atomically increment use_count and update last_used_at to now()."""
    stmt = (
        update(Mood)
        .where(Mood.id == mood_id)
        .values(use_count=Mood.use_count + 1, last_used_at=func.now())
        .returning(*_MOOD_RETURNING_COLUMNS)
    )
    updated = (await db.execute(stmt)).mappings().one_or_none()
    if updated is None:
        await db.rollback()
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Mood not found")
    await db.commit()
    return MoodOut.model_validate(dict(updated))


@moods_router.delete("/{mood_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_mood(
    mood_id: UUID,
    db: AsyncSession = Depends(get_db),
) -> Response:
    """Hard-delete a mood by UUID."""
    stmt = delete(Mood).where(Mood.id == mood_id).returning(Mood.id)
    deleted_id = (await db.execute(stmt)).scalar_one_or_none()
    if deleted_id is None:
        await db.rollback()
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Mood not found")
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)
