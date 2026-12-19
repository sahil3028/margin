from __future__ import annotations

import pytest
from app.config import Settings
from pydantic import ValidationError


def test_embedding_dim_environment_value_is_coerced_and_validated(
    monkeypatch: pytest.MonkeyPatch, tmp_path
) -> None:
    monkeypatch.chdir(tmp_path)
    monkeypatch.setenv("MARGIN_APP_PASSWORD", "test-app-password")
    monkeypatch.setenv("S3_ACCESS_KEY", "test-access-key")
    monkeypatch.setenv("S3_SECRET_KEY", "test-s3-secret")
    monkeypatch.setenv("AI_INTERNAL_SECRET", "test-internal-secret")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "mock")
    monkeypatch.setenv("MOCK_LLM", "true")
    monkeypatch.setenv("EMBEDDING_DIM", "384")

    assert Settings().embedding_dim == 384

    monkeypatch.setenv("EMBEDDING_DIM", "768")
    with pytest.raises(ValidationError, match="EMBEDDING_DIM must be 384"):
        Settings()
