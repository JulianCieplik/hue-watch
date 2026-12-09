import re
from datetime import datetime
from typing import Annotated, Literal
from uuid import UUID

from pydantic import (
    AfterValidator,
    BeforeValidator,
    BaseModel,
    ConfigDict,
    Field,
    Strict,
    model_validator,
)

HEX_COLOR_RE = re.compile(r"^#[0-9A-Fa-f]{6}$")

AreaZone = Literal["Left", "Center", "Right"]


def _strip_text(value: object) -> object:
    if isinstance(value, str):
        return value.strip()
    return value


def _reject_bool(value: object) -> object:
    if isinstance(value, bool):
        raise ValueError("Boolean is not a valid threshold")
    return value


def _validate_hex_color(value: str) -> str:
    cleaned = value.strip()
    if not HEX_COLOR_RE.fullmatch(cleaned):
        raise ValueError("Color must be a 6-digit hex string matching ^#[0-9A-Fa-f]{6}$")
    return cleaned.upper()


HexColor = Annotated[str, AfterValidator(_validate_hex_color)]
TitleStr = Annotated[str, BeforeValidator(_strip_text), Field(min_length=1, max_length=120)]
DescriptionStr = Annotated[
    str, BeforeValidator(_strip_text), Field(min_length=1, max_length=1000)
]
BrightnessInt = Annotated[int, Strict(), Field(ge=1, le=100)]
PaletteIndexInt = Annotated[int, Strict(), Field(ge=0)]


class AssignmentSchema(BaseModel):
    """Per-zone bulb assignment matching MoodGeneratorRepository Stage 2 wire schema."""

    area: AreaZone
    hex: HexColor
    palette_index: PaletteIndexInt
    brightness: BrightnessInt


class MoodCreate(BaseModel):
    """Request payload for POST /api/v1/moods."""

    id: UUID | None = None
    title: TitleStr
    transcript: DescriptionStr
    scene_description: DescriptionStr
    palette_hex: Annotated[list[HexColor], Field(min_length=3, max_length=6)]
    assignments: Annotated[list[AssignmentSchema], Field(min_length=1, max_length=3)]

    @model_validator(mode="after")
    def _validate_palette_indices(self) -> "MoodCreate":
        palette_len = len(self.palette_hex)
        for idx, assignment in enumerate(self.assignments):
            if assignment.palette_index >= palette_len:
                raise ValueError(
                    f"assignments[{idx}].palette_index ({assignment.palette_index}) "
                    f"must be < len(palette_hex) ({palette_len})"
                )
        return self


class MoodOut(BaseModel):
    """Persisted mood response payload (explicitly excludes embedding vector)."""

    model_config = ConfigDict(from_attributes=True)

    id: UUID
    title: str
    transcript: str
    scene_description: str
    palette_hex: list[str]
    assignments: list[AssignmentSchema]
    embedding_model: str
    use_count: int
    created_at: datetime
    last_used_at: datetime | None


class MoodListResponse(BaseModel):
    """Response envelope for GET /api/v1/moods."""

    items: list[MoodOut]


class SearchRequest(BaseModel):
    """Request payload for POST /api/v1/moods/search."""

    transcript: DescriptionStr
    top_k: Annotated[int, Strict(), Field(ge=1, le=20)] = 5
    threshold: Annotated[float, BeforeValidator(_reject_bool), Field(ge=0.0, le=1.0)] | None = None


class SearchMatch(MoodOut):
    """Single RAG search result with cosine similarity and strong-match flag."""

    similarity: float
    is_strong_match: bool


class SearchResponse(BaseModel):
    """Response payload for POST /api/v1/moods/search."""

    query: str
    threshold: float
    matches: list[SearchMatch]


class HealthResponse(BaseModel):
    """Response payload for GET /api/v1/health."""

    status: Literal["ok", "error"]
    db: Literal["ok", "error"]
    pgvector: Literal["ok", "error"]
    code: str | None = None
    detail: str | None = None
