from functools import lru_cache
from pathlib import Path

from pydantic import field_validator
from pydantic_settings import BaseSettings, PydanticBaseSettingsSource, SettingsConfigDict

BACKEND_DIR = Path(__file__).resolve().parent.parent


class Settings(BaseSettings):
    """Application settings loaded from backend/.env and environment variables."""

    model_config = SettingsConfigDict(
        env_file=BACKEND_DIR / ".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    @classmethod
    def settings_customise_sources(
        cls,
        settings_cls: type[BaseSettings],
        init_settings: PydanticBaseSettingsSource,
        env_settings: PydanticBaseSettingsSource,
        dotenv_settings: PydanticBaseSettingsSource,
        file_secret_settings: PydanticBaseSettingsSource,
    ) -> tuple[PydanticBaseSettingsSource, ...]:
        # Prefer project-local backend/.env over ambient Windows user/process variables.
        return (init_settings, dotenv_settings, env_settings, file_secret_settings)

    database_url: str = "postgresql+asyncpg://vectorglow:vectorglow@localhost:5432/vectorglow"
    test_database_url: str = (
        "postgresql+asyncpg://vectorglow:vectorglow@localhost:5432/vectorglow_test"
    )
    gemini_api_key: str = ""
    embedding_threshold: float = 0.68
    api_host: str = "0.0.0.0"
    api_port: int = 8000
    api_key: str | None = None

    @field_validator("api_key", mode="before")
    @classmethod
    def _empty_api_key_to_none(cls, value: str | None) -> str | None:
        if isinstance(value, str) and value.strip() == "":
            return None
        return value


@lru_cache
def get_settings() -> Settings:
    return Settings()


settings = get_settings()
