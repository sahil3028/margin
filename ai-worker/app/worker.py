"""Async Redis ingestion consumer with retry/DLQ handling and three DB phases."""

from __future__ import annotations

import asyncio
import json
import logging
import math
import random
from datetime import UTC, datetime, timedelta
from typing import Any, Literal, cast
from uuid import UUID

from botocore.exceptions import (
    BotoCoreError,
    ClientError,
    ConnectTimeoutError,
    EndpointConnectionError,
    ReadTimeoutError,
)
from prometheus_client import Counter
from psycopg import OperationalError
from psycopg_pool import AsyncConnectionPool, PoolTimeout
from pydantic import BaseModel, ConfigDict, Field, ValidationError
from redis.asyncio import Redis

from app.config import Settings
from app.db import set_rls_context
from app.embeddings import EmbeddingProvider
from app.ingestion.chunker import chunk_pages
from app.ingestion.parsers import ParsedDocument, PermanentIngestionError, parse_document
from app.llm import LlmClient
from app.telemetry import get_tracer

LOGGER = logging.getLogger(__name__)
RETRYABLE_S3_CODES = {
    "RequestTimeout",
    "SlowDown",
    "Throttling",
    "InternalError",
    "ServiceUnavailable",
}
TRACER = get_tracer()


def _to_camel(value: str) -> str:
    head, *tail = value.split("_")
    return head + "".join(part.capitalize() for part in tail)


class IngestionJob(BaseModel):
    model_config = ConfigDict(alias_generator=_to_camel, populate_by_name=True, extra="forbid")

    job_id: UUID
    document_id: UUID
    repo_id: UUID
    owner_id: UUID
    object_key: str = Field(min_length=1, max_length=1024)
    original_filename: str = Field(min_length=1, max_length=255)
    content_type: str = Field(min_length=1, max_length=128)
    visibility: Literal["STUDENT_SAFE", "RUBRIC", "SOLUTION"]
    sha256_hex: str = Field(pattern=r"^[a-f0-9]{64}$")
    attempt: int = Field(ge=0)
    enqueued_at: datetime


class TransientIngestionError(RuntimeError):
    """An external dependency may succeed on retry."""


class AlreadyClaimedError(RuntimeError):
    """Another worker currently owns the document lease."""


class IngestionWorker:
    def __init__(
        self,
        *,
        settings: Settings,
        pool: AsyncConnectionPool[Any],
        redis: Redis,
        s3_client: Any,
        embeddings: EmbeddingProvider,
        llm: LlmClient,
    ) -> None:
        self._settings = settings
        self._pool = pool
        self._redis = redis
        self._s3 = s3_client
        self._embeddings = embeddings
        self._llm = llm
        self._stopping = asyncio.Event()

    async def run(self) -> None:
        self._stopping.clear()
        while not self._stopping.is_set():
            try:
                item = await self._redis.blpop(self._settings.redis_ingestion_queue, timeout=2)
                if item is None:
                    continue
                _, raw = item
                await self.process_raw(raw)
            except asyncio.CancelledError:
                raise
            except Exception:
                LOGGER.exception("Redis ingestion consumer encountered an unexpected error")
                await asyncio.sleep(1)

    async def stop(self) -> None:
        self._stopping.set()

    async def process_raw(self, raw: str | bytes) -> None:
        raw_text = raw.decode("utf-8", errors="replace") if isinstance(raw, bytes) else raw
        try:
            job = IngestionJob.model_validate_json(raw_text)
        except ValidationError:
            await self._send_invalid_job_to_dlq(raw_text)
            return
        try:
            await self.process_job(job)
            INGESTION_JOBS.labels(outcome="ready").inc()
        except asyncio.CancelledError:
            try:
                await self._mark_status(
                    job,
                    "QUEUED",
                    "Worker shutdown interrupted ingestion; the job was returned to the queue.",
                )
            except Exception:
                LOGGER.exception(
                    "Unable to restore document status for interrupted job %s", job.job_id
                )
            try:
                await self._redis.rpush(
                    self._settings.redis_ingestion_queue,
                    job.model_dump_json(by_alias=True),
                )
            except Exception:
                LOGGER.exception("Unable to requeue interrupted ingestion job %s", job.job_id)
            raise
        except AlreadyClaimedError:
            LOGGER.info("Skipping duplicate active ingestion job %s", job.job_id)
            INGESTION_JOBS.labels(outcome="duplicate").inc()
        except Exception as exc:
            await self._handle_failure(job, exc)

    async def process_job(self, job: IngestionJob) -> None:
        # Phase 1: establish the OWNER RLS context, claim the document, then release the DB pool slot.
        with TRACER.start_as_current_span("ingestion.phase1_mark_indexing") as span:
            span.set_attribute("margin.ingestion.document_id", str(job.document_id))
            span.set_attribute("margin.ingestion.repo_id", str(job.repo_id))
            document = await self._phase_one_claim(job)
        if document is None:
            return

        # Phase 2: no PostgreSQL connection is held during S3, parsing, or embedding work.
        with TRACER.start_as_current_span("ingestion.phase2_parse_and_embed") as span:
            span.set_attribute("margin.ingestion.document_id", str(job.document_id))
            object_bytes = await self._download_object(job.object_key)
            if len(object_bytes) != document["byte_size"]:
                raise PermanentIngestionError(
                    "The stored document size did not match its verified metadata."
                )
            parsed = await parse_document(
                object_bytes,
                job.content_type,
                job.original_filename,
                mock_llm=self._settings.mock_llm,
                captioner=self._llm,
            )
            chunks = await asyncio.to_thread(chunk_pages, parsed.pages)
            if not chunks:
                raise PermanentIngestionError("The document did not contain extractable text.")
            vectors = await self._embed_in_batches([chunk.content for chunk in chunks])
            if len(vectors) != len(chunks):
                raise TransientIngestionError(
                    "The embedding provider returned an incomplete batch."
                )

        # Phase 3: replace chunks idempotently and mark READY in one short RLS transaction.
        with TRACER.start_as_current_span("ingestion.phase3_store_chunks") as span:
            span.set_attribute("margin.ingestion.document_id", str(job.document_id))
            span.set_attribute("margin.ingestion.chunk_count", len(chunks))
            await self._phase_three_store(job, parsed, chunks, vectors)

    async def _phase_one_claim(self, job: IngestionJob) -> dict[str, Any] | None:
        async with self._pool.connection() as conn:
            async with conn.transaction():
                await set_rls_context(conn, str(job.owner_id))
                async with conn.cursor() as cursor:
                    await cursor.execute(
                        "SELECT owner_id FROM repositories WHERE id = %s", (str(job.repo_id),)
                    )
                    repository = await cursor.fetchone()
                    if repository is None or repository["owner_id"] != job.owner_id:
                        raise PermanentIngestionError(
                            "The ingestion job repository owner is invalid."
                        )
                    await cursor.execute(
                        "SELECT role FROM repo_memberships WHERE repo_id = %s AND user_id = %s",
                        (str(job.repo_id), str(job.owner_id)),
                    )
                    owner_membership = await cursor.fetchone()
                    if owner_membership is None or owner_membership["role"] != "OWNER":
                        raise PermanentIngestionError(
                            "The ingestion job owner membership is invalid."
                        )
                    await cursor.execute(
                        """
                        SELECT id, repo_id, object_key, original_filename, content_type, byte_size,
                               sha256_hex, visibility, ingestion_status, updated_at
                        FROM repo_documents WHERE id = %s AND repo_id = %s FOR UPDATE
                        """,
                        (str(job.document_id), str(job.repo_id)),
                    )
                    document = await cursor.fetchone()
                    if document is None:
                        raise PermanentIngestionError("The repository document no longer exists.")
                    if (
                        document["object_key"] != job.object_key
                        or document["original_filename"] != job.original_filename
                        or document["content_type"] != job.content_type
                        or document["visibility"] != job.visibility
                        or document["sha256_hex"].strip() != job.sha256_hex
                    ):
                        raise PermanentIngestionError(
                            "The ingestion job metadata did not match the document row."
                        )
                    if document["ingestion_status"] == "READY":
                        return None
                    if document["ingestion_status"] not in {"QUEUED", "INDEXING"}:
                        raise PermanentIngestionError("The document is not queued for indexing.")
                    if document["ingestion_status"] == "INDEXING":
                        updated_at = document["updated_at"]
                        if updated_at.tzinfo is None:
                            updated_at = updated_at.replace(tzinfo=UTC)
                        if datetime.now(UTC) - updated_at < timedelta(minutes=10):
                            raise AlreadyClaimedError("The document is already being indexed.")
                    await cursor.execute(
                        """
                        UPDATE repo_documents
                        SET ingestion_status = 'INDEXING', error_message = NULL, updated_at = now()
                        WHERE id = %s AND repo_id = %s
                        """,
                        (str(job.document_id), str(job.repo_id)),
                    )
                    return cast(dict[str, Any], document)

    async def _download_object(self, object_key: str) -> bytes:
        try:
            return await asyncio.to_thread(
                self._download_object_sync, object_key, self._settings.s3_max_document_bytes
            )
        except PermanentIngestionError:
            raise
        except (ConnectTimeoutError, EndpointConnectionError, ReadTimeoutError) as exc:
            raise TransientIngestionError("RustFS timed out while reading the document.") from exc
        except ClientError as exc:
            code = str(exc.response.get("Error", {}).get("Code", ""))
            status = int(exc.response.get("ResponseMetadata", {}).get("HTTPStatusCode", 0))
            if status == 429 or status >= 500 or code in RETRYABLE_S3_CODES:
                raise TransientIngestionError(
                    "RustFS temporarily failed to read the document."
                ) from exc
            raise PermanentIngestionError("RustFS rejected the document object request.") from exc
        except BotoCoreError as exc:
            raise TransientIngestionError(
                "RustFS temporarily failed to read the document."
            ) from exc

    def _download_object_sync(self, object_key: str, max_bytes: int) -> bytes:
        response = self._s3.get_object(Bucket=self._settings.s3_bucket, Key=object_key)
        body = response["Body"]
        try:
            content_length = response.get("ContentLength")
            if content_length is not None and content_length > max_bytes:
                raise PermanentIngestionError("The document exceeds the configured size limit.")
            data = body.read(max_bytes + 1)
        finally:
            body.close()
        if len(data) > max_bytes:
            raise PermanentIngestionError("The document exceeds the configured size limit.")
        return cast(bytes, data)

    async def _embed_in_batches(self, texts: list[str]) -> list[list[float]]:
        output: list[list[float]] = []
        for start in range(0, len(texts), self._settings.ingestion_batch_size):
            batch = texts[start : start + self._settings.ingestion_batch_size]
            try:
                output.extend(await self._embeddings.embed_documents(batch))
            except (TimeoutError, ConnectionError) as exc:
                raise TransientIngestionError(
                    "The embedding provider is temporarily unavailable."
                ) from exc
        return output

    async def _phase_three_store(
        self,
        job: IngestionJob,
        parsed: ParsedDocument,
        chunks: list[Any],
        vectors: list[list[float]],
    ) -> None:
        async with self._pool.connection() as conn, conn.transaction():
            await set_rls_context(conn, str(job.owner_id))
            async with conn.cursor() as cursor:
                await cursor.execute(
                    "DELETE FROM document_chunks WHERE document_id = %s AND repo_id = %s",
                    (str(job.document_id), str(job.repo_id)),
                )
                await cursor.executemany(
                    """
                        INSERT INTO document_chunks
                            (document_id, repo_id, visibility, chunk_index, page_number,
                             content, token_count, embedding)
                        VALUES (%s, %s, %s, %s, %s, %s, %s, %s::halfvec(384))
                        """,
                    [
                        (
                            str(job.document_id),
                            str(job.repo_id),
                            job.visibility,
                            chunk.chunk_index,
                            chunk.page_number,
                            chunk.content,
                            chunk.token_count,
                            _halfvec_literal(vector),
                        )
                        for chunk, vector in zip(chunks, vectors, strict=True)
                    ],
                )
                await cursor.execute(
                    """
                        UPDATE repo_documents
                        SET ingestion_status = 'READY', page_count = %s, error_message = NULL,
                            updated_at = now()
                        WHERE id = %s AND repo_id = %s
                        """,
                    (parsed.page_count, str(job.document_id), str(job.repo_id)),
                )

    async def _handle_failure(self, job: IngestionJob, error: Exception) -> None:
        transient = _is_transient_dependency_failure(error)
        INGESTION_JOBS.labels(outcome="failed").inc()
        safe_error = _safe_error(error, transient=transient)
        if transient and job.attempt < self._settings.ingestion_max_retries:
            await self._mark_status(job, "QUEUED", safe_error)
            retry_job = job.model_copy(update={"attempt": job.attempt + 1})
            delay = min(0.25 * (2**job.attempt) + random.uniform(0.0, 0.25), 4.0)
            await asyncio.sleep(delay)
            await self._redis.rpush(
                self._settings.redis_ingestion_queue,
                retry_job.model_dump_json(by_alias=True),
            )
            INGESTION_JOBS.labels(outcome="retry").inc()
            LOGGER.warning(
                "Re-enqueued ingestion job %s at attempt %d", job.job_id, retry_job.attempt
            )
            return

        if transient:
            safe_error = "Ingestion retries were exhausted after transient dependency failures."
        await self._mark_status(job, "FAILED", safe_error)
        dead_letter = {
            "originalJob": job.model_dump(mode="json", by_alias=True),
            "error": safe_error[:1000],
            "failedAt": datetime.now(UTC).isoformat(),
        }
        await self._redis.rpush(
            self._settings.redis_ingestion_dlq,
            json.dumps(dead_letter, separators=(",", ":")),
        )
        INGESTION_JOBS.labels(outcome="dlq").inc()
        LOGGER.error("Sent ingestion job %s to the DLQ: %s", job.job_id, safe_error)

    async def _mark_status(self, job: IngestionJob, status: str, error: str) -> None:
        async with self._pool.connection() as conn, conn.transaction():
            await set_rls_context(conn, str(job.owner_id))
            async with conn.cursor() as cursor:
                await cursor.execute(
                    """
                        UPDATE repo_documents
                        SET ingestion_status = %s, error_message = %s, updated_at = now()
                        WHERE id = %s AND repo_id = %s
                        """,
                    (status, error[:1000], str(job.document_id), str(job.repo_id)),
                )

    async def _send_invalid_job_to_dlq(self, raw: str) -> None:
        try:
            original_job: object = json.loads(raw)
        except json.JSONDecodeError:
            original_job = raw[:2000]
        dead_letter = {
            "originalJob": original_job,
            "error": "The ingestion job payload is invalid.",
            "failedAt": datetime.now(UTC).isoformat(),
        }
        await self._redis.rpush(
            self._settings.redis_ingestion_dlq,
            json.dumps(dead_letter, separators=(",", ":")),
        )
        INGESTION_JOBS.labels(outcome="failed").inc()
        INGESTION_JOBS.labels(outcome="dlq").inc()


def _halfvec_literal(vector: list[float]) -> str:
    if len(vector) != 384 or any(not math.isfinite(value) for value in vector):
        raise ValueError("Embeddings must contain 384 finite values")
    return "[" + ",".join(format(value, ".8g") for value in vector) + "]"


def _safe_error(error: Exception, *, transient: bool) -> str:
    if isinstance(error, PermanentIngestionError):
        safe = str(error)
    elif transient:
        safe = "A transient database, RustFS, or embedding dependency failure occurred."
    else:
        safe = f"Ingestion failed with {type(error).__name__}."
    return " ".join(safe.split())[:1000]


def _is_transient_dependency_failure(error: BaseException) -> bool:
    if isinstance(
        error,
        (
            TransientIngestionError,
            OperationalError,
            PoolTimeout,
            TimeoutError,
            ConnectionError,
            BotoCoreError,
        ),
    ):
        return True
    current: BaseException | None = error
    visited: set[int] = set()
    while current is not None and id(current) not in visited:
        visited.add(id(current))
        status = getattr(current, "status_code", None) or getattr(current, "code", None)
        if status is None:
            response = getattr(current, "response", None)
            status = getattr(response, "status_code", None)
        try:
            status_code = int(str(status))
        except (TypeError, ValueError):
            status_code = 0
        if status_code == 429 or status_code in {500, 502, 503, 504}:
            return True
        current = current.__cause__ or current.__context__
    return False


INGESTION_JOBS = Counter(
    "margin_ingestion_jobs_total", "Ingestion jobs completed or deferred", ["outcome"]
)
