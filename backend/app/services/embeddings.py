import asyncio
import hashlib
import math
import struct
import weakref
from collections.abc import Sequence
from typing import Any, Literal, Protocol, runtime_checkable

import httpx
from fastapi import Depends
from google import genai
from google.genai import errors as genai_errors
from google.genai import types as genai_types

from app.config import Settings, get_settings

EMBEDDING_DIM = 768
DEFAULT_GEMINI_EMBEDDING_MODEL = "gemini-embedding-001"
DEFAULT_EMBEDDING_TIMEOUT_SECONDS = 10.0
TaskType = Literal["RETRIEVAL_DOCUMENT", "RETRIEVAL_QUERY"]


class EmbeddingUnavailableError(RuntimeError):
    """Raised when an embedding provider cannot produce a vector."""


def format_document_text(title: str, transcript: str, scene_description: str) -> str:
    """Format mood fields for RETRIEVAL_DOCUMENT embedding per Phase 2 spec."""
    return f"{title}. {transcript}. {scene_description}"


def l2_normalize(vector: Sequence[float]) -> list[float]:
    """Return an L2-normalized copy of a 768-d embedding vector."""
    if len(vector) != EMBEDDING_DIM:
        raise ValueError(f"Expected {EMBEDDING_DIM}-d vector, got {len(vector)}")
    floats = [float(x) for x in vector]
    if not all(math.isfinite(x) for x in floats):
        raise ValueError("Cannot L2-normalize a non-finite vector")
    norm = math.sqrt(sum(x * x for x in floats))
    if norm <= 0.0 or not math.isfinite(norm):
        raise ValueError("Cannot L2-normalize a zero or non-finite vector")
    return [x / norm for x in floats]


@runtime_checkable
class EmbeddingProvider(Protocol):
    """Protocol for 768-d L2-normalized text embedding providers."""

    model_name: str

    async def embed(self, text: str, *, task_type: TaskType) -> list[float]:
        """Compute an L2-normalized 768-d embedding for the given text and task type."""
        ...


class FakeEmbeddingProvider:
    """Deterministic offline 768-d L2-normalized embedder for Milestone 2A and tests."""

    def __init__(self, model_name: str = "fake-embedding-001") -> None:
        self.model_name = model_name

    async def embed(self, text: str, *, task_type: TaskType) -> list[float]:
        raw: list[float] = []
        counter = 0
        seed_input = f"{task_type}:{text}".encode("utf-8")
        while len(raw) < EMBEDDING_DIM:
            digest = hashlib.sha256(seed_input + counter.to_bytes(4, "big")).digest()
            # Unpack 8 signed 32-bit ints per 32-byte SHA-256 digest and scale to [-1.0, 1.0].
            for value in struct.unpack(">8i", digest):
                raw.append(value / 2147483648.0)
                if len(raw) == EMBEDDING_DIM:
                    break
            counter += 1
        return l2_normalize(raw)


class GeminiEmbeddingProvider:
    """Live Google GenAI embedding provider producing 768-d L2-normalized vectors."""

    def __init__(
        self,
        api_key: str | None = None,
        *,
        model_name: str = DEFAULT_GEMINI_EMBEDDING_MODEL,
        output_dimensionality: int = EMBEDDING_DIM,
        timeout_seconds: float = DEFAULT_EMBEDDING_TIMEOUT_SECONDS,
        client: Any | None = None,
    ) -> None:
        if output_dimensionality != EMBEDDING_DIM:
            raise ValueError(
                f"output_dimensionality must be {EMBEDDING_DIM}, got {output_dimensionality}"
            )
        if timeout_seconds <= 0.0:
            raise ValueError("timeout_seconds must be positive")
        self.api_key = (api_key or "").strip()
        self.model_name = model_name
        self.output_dimensionality = output_dimensionality
        self.timeout_seconds = timeout_seconds
        self._injected_client = client
        # Key async SDK clients by event loop so multiple pytest loops never reuse a closed transport.
        self._clients_by_loop: weakref.WeakKeyDictionary[asyncio.AbstractEventLoop, Any] = (
            weakref.WeakKeyDictionary()
        )

    def _get_client(self) -> Any:
        if self._injected_client is not None:
            return self._injected_client
        if not self.api_key:
            raise EmbeddingUnavailableError("GEMINI_API_KEY is not configured")

        loop = asyncio.get_running_loop()
        client = self._clients_by_loop.get(loop)
        if client is None:
            timeout_ms = max(1, int(round(self.timeout_seconds * 1000)))
            client = genai.Client(
                api_key=self.api_key,
                http_options=genai_types.HttpOptions(timeout=timeout_ms),
            )
            self._clients_by_loop[loop] = client
        return client

    async def embed(self, text: str, *, task_type: TaskType) -> list[float]:
        if not text or not text.strip():
            raise ValueError("Text to embed must not be empty")

        client = self._get_client()
        config = genai_types.EmbedContentConfig(
            task_type=task_type,
            output_dimensionality=self.output_dimensionality,
        )

        try:
            response = await asyncio.wait_for(
                client.aio.models.embed_content(
                    model=self.model_name,
                    contents=text,
                    config=config,
                ),
                timeout=self.timeout_seconds,
            )
        except (TimeoutError, asyncio.TimeoutError, httpx.TimeoutException) as exc:
            raise EmbeddingUnavailableError("Gemini embedding request timed out") from exc
        except genai_errors.APIError as exc:
            status_code = getattr(exc, "code", None)
            suffix = f" (status {status_code})" if status_code is not None else ""
            raise EmbeddingUnavailableError(f"Gemini embedding API error{suffix}") from exc
        except (httpx.HTTPError, OSError, ConnectionError) as exc:
            raise EmbeddingUnavailableError(
                f"Gemini embedding network error: {exc.__class__.__name__}"
            ) from exc
        except EmbeddingUnavailableError:
            raise
        except Exception as exc:
            raise EmbeddingUnavailableError(
                f"Gemini embedding failed: {exc.__class__.__name__}"
            ) from exc

        embeddings = getattr(response, "embeddings", None)
        if not embeddings:
            raise EmbeddingUnavailableError("Gemini embedding response contained no embeddings")
        raw_values = getattr(embeddings[0], "values", None)
        if raw_values is None:
            raise EmbeddingUnavailableError("Gemini embedding response missing vector values")
        try:
            return l2_normalize(raw_values)
        except (TypeError, ValueError) as exc:
            raise EmbeddingUnavailableError(f"Invalid Gemini embedding vector: {exc}") from exc

    async def aclose(self) -> None:
        """Close SDK HTTP clients owned by this provider."""
        if self._injected_client is not None:
            return
        for client in list(self._clients_by_loop.values()):
            try:
                await client.aio.aclose()
            except Exception:
                pass
            try:
                client.close()
            except Exception:
                pass
        self._clients_by_loop.clear()


_provider_cache: dict[tuple[str, str, float], GeminiEmbeddingProvider] = {}


def get_embedding_provider(
    app_settings: Settings = Depends(get_settings),
) -> EmbeddingProvider:
    """FastAPI dependency returning the active GeminiEmbeddingProvider."""
    api_key = app_settings.gemini_api_key.strip()
    key = (api_key, DEFAULT_GEMINI_EMBEDDING_MODEL, DEFAULT_EMBEDDING_TIMEOUT_SECONDS)
    provider = _provider_cache.get(key)
    if provider is None:
        provider = GeminiEmbeddingProvider(
            api_key=api_key,
            model_name=DEFAULT_GEMINI_EMBEDDING_MODEL,
            timeout_seconds=DEFAULT_EMBEDDING_TIMEOUT_SECONDS,
        )
        _provider_cache[key] = provider
    return provider


async def close_embedding_providers() -> None:
    """Close and clear all cached GeminiEmbeddingProvider instances."""
    for provider in list(_provider_cache.values()):
        await provider.aclose()
    _provider_cache.clear()
