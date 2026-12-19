"""Environment-backed application settings."""

from __future__ import annotations

from functools import lru_cache
from typing import Literal

from pydantic import AliasChoices, Field, SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=(".env", "../.env"),
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
    )

    pgbouncer_host: str = "127.0.0.1"
    pgbouncer_port: int = 6432
    postgres_db: str = "margin"
    margin_app_password: SecretStr
    ai_db_pool_min: int = 2
    ai_db_pool_max: int = 8

    redis_host: str = "127.0.0.1"
    redis_port: int = 6379
    redis_ingestion_queue: str = "margin:ingestion:queue"
    redis_ingestion_dlq: str = "margin:ingestion:dlq"
    ingestion_max_retries: int = 3
    redis_triage_queue: str = Field(
        default="margin:triage:queue",
        validation_alias=AliasChoices("MARGIN_TRIAGE_QUEUE", "REDIS_TRIAGE_QUEUE"),
    )
    redis_triage_dlq: str = Field(
        default="margin:triage:dlq",
        validation_alias=AliasChoices("MARGIN_TRIAGE_DLQ", "REDIS_TRIAGE_DLQ"),
    )
    triage_max_retries: int = 3
    triage_worker_concurrency: int = 3

    s3_endpoint: str = "http://127.0.0.1:9000"
    s3_region: str = "us-east-1"
    s3_bucket: str = "margin-uploads"
    s3_access_key: str
    s3_secret_key: SecretStr

    ai_internal_secret: SecretStr
    embedding_provider: Literal["mock", "local", "gemini"] = "mock"
    embedding_dim: int = 384
    gemini_embedding_model: str = "gemini-embedding-2"
    mock_llm: bool = True
    mock_llm_latency_ms: int = 150
    gemini_api_key: SecretStr | None = None
    gemini_chat_model: str = "gemini-3.5-flash-lite"

    ai_worker_port: int = 8001
    enable_ingestion_worker: bool = True
    ai_run_live_integration: bool = True
    otel_enabled: bool = False
    otel_exporter_otlp_endpoint: str = "http://127.0.0.1:4318"
    s3_max_document_bytes: int = 26_214_400
    s3_max_stream_image_bytes: int = 4_194_304
    ingestion_batch_size: int = 32

    @field_validator("embedding_dim")
    @classmethod
    def validate_embedding_dim(cls, value: int) -> int:
        if value != 384:
            raise ValueError("EMBEDDING_DIM must be 384")
        return value

    @model_validator(mode="after")
    def validate_runtime_settings(self) -> Settings:
        if not 1 <= self.ai_db_pool_min <= self.ai_db_pool_max:
            raise ValueError("AI_DB_POOL_MIN must be positive and no greater than AI_DB_POOL_MAX")
        if self.ingestion_max_retries < 0:
            raise ValueError("INGESTION_MAX_RETRIES cannot be negative")
        if self.triage_max_retries < 0:
            raise ValueError("TRIAGE_MAX_RETRIES cannot be negative")
        if self.triage_worker_concurrency < 1:
            raise ValueError("TRIAGE_WORKER_CONCURRENCY must be positive")
        if self.mock_llm_latency_ms < 0:
            raise ValueError("MOCK_LLM_LATENCY_MS cannot be negative")
        if not self.ai_internal_secret.get_secret_value().strip():
            raise ValueError("AI_INTERNAL_SECRET must not be empty")
        if not self.margin_app_password.get_secret_value().strip():
            raise ValueError("MARGIN_APP_PASSWORD must not be empty")
        if not self.s3_access_key.strip() or not self.s3_secret_key.get_secret_value().strip():
            raise ValueError("S3_ACCESS_KEY and S3_SECRET_KEY must not be empty")
        gemini_key_configured = (
            self.gemini_api_key is not None
            and bool(self.gemini_api_key.get_secret_value().strip())
        )
        if self.embedding_provider == "gemini" and not gemini_key_configured:
            raise ValueError("GEMINI_API_KEY is required when EMBEDDING_PROVIDER=gemini")
        if not self.mock_llm and not gemini_key_configured:
            raise ValueError("GEMINI_API_KEY is required when MOCK_LLM=false")
        return self

    @property
    def redis_url(self) -> str:
        return f"redis://{self.redis_host}:{self.redis_port}/0"


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    return Settings()

