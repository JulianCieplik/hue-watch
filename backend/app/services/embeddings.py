import hashlib
import math
import struct
from collections.abc import Sequence
from typing import Literal, Protocol, runtime_checkable

EMBEDDING_DIM = 768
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
    norm = math.sqrt(sum(float(x) * float(x) for x in vector))
    if norm <= 0.0 or not math.isfinite(norm):
        raise ValueError("Cannot L2-normalize a zero or non-finite vector")
    return [float(x) / norm for x in vector]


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


_default_embedder = FakeEmbeddingProvider()


def get_embedding_provider() -> EmbeddingProvider:
    """FastAPI dependency returning the active EmbeddingProvider."""
    return _default_embedder
