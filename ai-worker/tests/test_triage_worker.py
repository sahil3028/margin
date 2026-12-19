from __future__ import annotations

from contextlib import asynccontextmanager
from typing import Any
from uuid import uuid4

import pytest
from app.config import Settings
from app.rag.retriever import RetrievedChunk
from app.triage import (
    PermanentTriageError,
    ReviewOutput,
    TriageJob,
    TriageWorker,
)
from pydantic import SecretStr


class FakeCursor:
    def __init__(self, *, membership_role: str | None = None) -> None:
        self.membership_role = membership_role
        self.executed: list[tuple[str, tuple[Any, ...] | None]] = []

    async def __aenter__(self) -> FakeCursor:
        return self

    async def __aexit__(self, *args: object) -> None:
        return None

    async def execute(self, query: str, params: tuple[Any, ...] | None = None) -> None:
        self.executed.append((query, params))

    async def fetchone(self) -> dict[str, str] | None:
        if any("SELECT role FROM repo_memberships" in query for query, _ in self.executed):
            return {"role": self.membership_role} if self.membership_role else None
        return None

    async def fetchall(self) -> list[dict[str, Any]]:
        return []


class FakeConnection:
    def __init__(self, cursor: FakeCursor) -> None:
        self._cursor = cursor

    def cursor(self) -> FakeCursor:
        return self._cursor

    @asynccontextmanager
    async def transaction(self):
        yield


class FakePool:
    def __init__(self, cursor: FakeCursor) -> None:
        self.connection_value = FakeConnection(cursor)

    @asynccontextmanager
    async def connection(self):
        yield self.connection_value


def _worker(cursor: FakeCursor) -> TriageWorker:
    settings = Settings(
        _env_file=None,
        margin_app_password=SecretStr("app"),
        s3_access_key="access",
        s3_secret_key=SecretStr("secret"),
        ai_internal_secret=SecretStr("internal"),
        mock_llm=True,
    )
    return TriageWorker(
        settings=settings,
        pool=FakePool(cursor),  # type: ignore[arg-type]
        redis=None,  # type: ignore[arg-type]
        retriever=None,  # type: ignore[arg-type]
        llm=None,  # type: ignore[arg-type]
    )


def _chunk(content: str, visibility: str = "SOLUTION") -> RetrievedChunk:
    return RetrievedChunk(
        id=uuid4(),
        document_id=uuid4(),
        repo_id=uuid4(),
        visibility=visibility,
        content=content,
        page_number=2,
        token_count=40,
        source_filename="reference.pdf",
        score=0.03,
    )


def test_mock_triage_marks_missing_submission_concepts_wrong() -> None:
    result = TriageWorker.evaluate_mock(
        task_prompt="Explain how photosynthesis converts sunlight into chemical energy.",
        rubric="Cite chlorophyll, carbon dioxide, and glucose production.",
        messages=[{"body": "I am not sure what this question is asking."}],
        chunks=[_chunk("Chlorophyll captures sunlight and supports glucose production from carbon dioxide.")],
    )

    assert result.verdict == "WRONG"
    assert len(result.short_note.split(".")) >= 2
    assert "chlorophyll" in result.short_note.lower() or "carbon" in result.short_note.lower()


def test_mock_triage_marks_source_aligned_submission_correct() -> None:
    result = TriageWorker.evaluate_mock(
        task_prompt="Explain how photosynthesis converts sunlight into chemical energy.",
        rubric="Cite chlorophyll, carbon dioxide, and glucose production.",
        messages=[{
            "body": (
                "Chlorophyll absorbs sunlight. The plant uses carbon dioxide and water to produce "
                "glucose, storing chemical energy while releasing oxygen."
            )
        }],
        chunks=[_chunk("Chlorophyll captures sunlight and supports glucose production from carbon dioxide.")],
    )

    assert result.verdict == "CORRECT"
    assert "reference" in result.short_note


@pytest.mark.asyncio
async def test_triage_phase_one_rejects_submitter_requested_by_under_rls() -> None:
    cursor = FakeCursor(membership_role="SUBMITTER")
    worker = _worker(cursor)
    job = TriageJob(repoId=uuid4(), threadId=uuid4(), requestedBy=uuid4())

    with pytest.raises(PermanentTriageError, match="not a repository reviewer"):
        await worker._phase_one_context(job)

    sql = "\n".join(query for query, _ in cursor.executed)
    assert "set_config('app.current_user_id'" in sql
    assert "UPDATE thread_ai_reviews" not in sql


class WriteCursor(FakeCursor):
    async def execute(self, query: str, params: tuple[Any, ...] | None = None) -> None:
        self.executed.append((query, params))


@pytest.mark.asyncio
@pytest.mark.parametrize("verdict", ["CORRECT", "WRONG"])
async def test_phase_three_persists_ready_verdict_note_and_sources(verdict: str) -> None:
    cursor = WriteCursor()
    worker = _worker(cursor)
    job = TriageJob(repoId=uuid4(), threadId=uuid4(), requestedBy=uuid4())
    message_id = uuid4()
    result = ReviewOutput(verdict=verdict, shortNote="Two sentence review note.")
    sources = [{"filename": "reference.pdf", "pageNumber": 2, "visibility": "SOLUTION"}]

    await worker._phase_three_ready(job, message_id, result, sources)

    update_query, params = cursor.executed[-1]
    assert "status = 'READY'" in update_query
    assert params is not None
    assert params[0] == verdict
    assert params[1] == "Two sentence review note."
    assert '"visibility":"SOLUTION"' in str(params[2])
    assert params[3] == str(message_id)
