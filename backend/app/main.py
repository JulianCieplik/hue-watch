from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request, status
from fastapi.responses import JSONResponse
from sqlalchemy.exc import SQLAlchemyError

from app.db import engine
from app.routers.moods import health_router, moods_router
from app.services.embeddings import EmbeddingUnavailableError, close_embedding_providers


@asynccontextmanager
async def lifespan(_: FastAPI) -> AsyncIterator[None]:
    """Dispose the async SQLAlchemy engine pool and embedding clients cleanly on shutdown."""
    yield
    await close_embedding_providers()
    await engine.dispose()


def create_app() -> FastAPI:
    """Construct and configure the VectorGlow FastAPI application."""
    application = FastAPI(
        title="VectorGlow API",
        version="0.1.0",
        description="FastAPI + pgvector backend for VectorGlow Wear OS mood persistence and RAG search.",
        lifespan=lifespan,
    )

    @application.exception_handler(SQLAlchemyError)
    @application.exception_handler(ConnectionError)
    async def _db_unavailable_handler(_: Request, exc: Exception) -> JSONResponse:
        return JSONResponse(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            content={
                "code": "DB_UNAVAILABLE",
                "detail": f"Database unavailable: {exc.__class__.__name__}",
            },
        )

    @application.exception_handler(EmbeddingUnavailableError)
    async def _embedding_unavailable_handler(
        _: Request, exc: EmbeddingUnavailableError
    ) -> JSONResponse:
        return JSONResponse(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            content={
                "code": "EMBEDDING_UNAVAILABLE",
                "detail": str(exc) or "Embedding provider unavailable",
            },
        )

    application.include_router(health_router)
    application.include_router(moods_router)
    return application


app = create_app()
