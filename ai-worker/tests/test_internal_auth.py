from __future__ import annotations

from types import SimpleNamespace

from app.api import create_app
from app.config import Settings
from fastapi.testclient import TestClient
from pydantic import SecretStr


def test_internal_routes_reject_missing_and_incorrect_secret() -> None:
    settings = Settings(
        _env_file=None,
        margin_app_password=SecretStr("test-app-password"),
        s3_access_key="test-access-key",
        s3_secret_key=SecretStr("test-s3-secret"),
        ai_internal_secret=SecretStr("expected-internal-secret"),
    )
    application = create_app(settings)
    application.state.runtime = SimpleNamespace(settings=settings)
    client = TestClient(application)
    payload = {
        "repoId": "00000000-0000-0000-0000-000000000001",
        "actorUserId": "00000000-0000-0000-0000-000000000002",
        "mode": "MENTOR",
        "query": "calculus",
    }

    assert client.post("/internal/v1/rag/search", json=payload).status_code == 401
    assert (
        client.post(
            "/internal/v1/rag/search",
            json=payload,
            headers={"X-Internal-Secret": "wrong-secret"},
        ).status_code
        == 401
    )

