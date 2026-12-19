"""Internal AI/RAG API with stateless auth and database-free SSE generation phases."""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
import os
import time
from collections.abc import AsyncIterator, Sequence
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass
from typing import Annotated, Any, Literal, cast
from uuid import UUID

import boto3
from botocore.config import Config as BotoConfig
from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import Response, StreamingResponse
from prometheus_client import CONTENT_TYPE_LATEST, Gauge, Histogram, generate_latest
from psycopg_pool import AsyncConnectionPool
from pydantic import BaseModel, ConfigDict, Field
from redis.asyncio import Redis

from app.config import Settings, get_settings
from app.db import create_pool, set_rls_context
from app.embeddings import EmbeddingProvider, create_embedding_provider
from app.guardrails import (
    MENTOR_SYSTEM_INSTRUCTION,
    STUDENT_SYSTEM_INSTRUCTION,
    is_prompt_injection,
    record_injection_attempt,
    student_injection_refusal,
    student_safe_sources,
    untrusted_xml,
)
from app.llm import LlmClient, create_llm_client
from app.rag.retriever import (
    HybridRetriever,
    RAGAccessError,
    RetrievedChunk,
    SearchStrategy,
)
from app.telemetry import configure_telemetry, get_tracer
from app.triage import TriageWorker
from app.worker import IngestionWorker

LOGGER = logging.getLogger(__name__)
ACTIVE_SSE = Gauge("margin_ai_active_sse_streams", "Active Margin SSE response streams")
RETRIEVAL_SECONDS = Histogram("margin_rag_retrieval_seconds", "RAG embedding plus retrieval time")
LLM_SECONDS = Histogram("margin_llm_stream_seconds", "LLM streaming duration")
TRACER = get_tracer()


def _to_camel(value: str) -> str:
    head, *tail = value.split("_")
    return head + "".join(part.capitalize() for part in tail)


async def require_internal_secret(
    request: Request,
    provided: Annotated[str | None, Header(alias="X-Internal-Secret")] = None,
) -> None:
    runtime: Runtime = request.app.state.runtime
    expected = runtime.settings.ai_internal_secret.get_secret_value()
    if not hmac.compare_digest(expected, provided or ""):
        raise HTTPException(status_code=401, detail="Invalid internal service credential")


class ApiModel(BaseModel):
    model_config = ConfigDict(alias_generator=_to_camel, populate_by_name=True, extra="forbid")


class SearchRequest(ApiModel):
    repo_id: UUID
    actor_user_id: UUID
    mode: Literal["MENTOR", "STUDENT"]
    student_ai_mode: Literal["OFF", "CONCEPTS_ONLY", "SOCRATIC_HINTS", "FULL_REVIEW"] | None = None
    query: str = Field(min_length=1, max_length=20_000)
    search_strategy: SearchStrategy = "hybrid"
    top_k: int = Field(default=6, ge=1, le=20)


class MentorReviewRequest(ApiModel):
    repo_id: UUID
    thread_id: UUID
    actor_user_id: UUID
    prompt: str = Field(min_length=1, max_length=20_000)
    include_images: bool = True
    save_draft: bool = False


class StudentHelperRequest(ApiModel):
    repo_id: UUID
    thread_id: UUID
    actor_user_id: UUID
    question: str = Field(min_length=1, max_length=20_000)
    persist_reply: bool = False


class ChunkResponse(ApiModel):
    id: UUID
    document_id: UUID
    visibility: str
    content: str
    page_number: int | None
    token_count: int | None
    source_filename: str
    score: float


@dataclass(slots=True)
class Runtime:
    settings: Settings
    pool: AsyncConnectionPool[Any]
    redis: Redis
    s3: Any
    embeddings: EmbeddingProvider
    llm: LlmClient
    retriever: HybridRetriever
    worker: IngestionWorker
    triage_worker: TriageWorker


@dataclass(frozen=True, slots=True)
class PreparedStream:
    actor_user_id: UUID
    repo_id: UUID
    thread_id: UUID
    system_instruction: str
    prompt: str
    sources: list[RetrievedChunk]
    history: list[dict[str, Any]]
    image_objects: list[tuple[str, str]]
    persist_kind: Literal["AI_MENTOR_DRAFT", "AI_STUDENT_HELPER"] | None


def create_app(settings: Settings | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(application: FastAPI) -> AsyncIterator[None]:
        runtime_settings = settings or get_settings()
        pool = create_pool(runtime_settings)
        redis_client: Redis | None = None
        s3_client: Any | None = None
        llm: LlmClient | None = None
        worker_task: asyncio.Task[None] | None = None
        triage_task: asyncio.Task[None] | None = None
        try:
            await pool.open(wait=True)
            redis_client = Redis.from_url(runtime_settings.redis_url, decode_responses=True)
            await redis_client.ping()
            s3_client = boto3.client(
                "s3",
                endpoint_url=runtime_settings.s3_endpoint,
                region_name=runtime_settings.s3_region,
                aws_access_key_id=runtime_settings.s3_access_key,
                aws_secret_access_key=runtime_settings.s3_secret_key.get_secret_value(),
                config=BotoConfig(s3={"addressing_style": "path"}, signature_version="s3v4"),
            )
            embeddings = create_embedding_provider(runtime_settings)
            llm = create_llm_client(runtime_settings)
            retriever = HybridRetriever(pool, embeddings)
            worker = IngestionWorker(
                settings=runtime_settings,
                pool=pool,
                redis=redis_client,
                s3_client=s3_client,
                embeddings=embeddings,
                llm=llm,
            )
            triage_worker = TriageWorker(
                settings=runtime_settings,
                pool=pool,
                redis=redis_client,
                retriever=retriever,
                llm=llm,
            )
            runtime = Runtime(
                runtime_settings,
                pool,
                redis_client,
                s3_client,
                embeddings,
                llm,
                retriever,
                worker,
                triage_worker,
            )
            application.state.runtime = runtime
            if runtime_settings.enable_ingestion_worker:
                worker_task = asyncio.create_task(worker.run(), name="margin-ingestion-worker")
                triage_task = asyncio.create_task(
                    triage_worker.run(), name="margin-thread-ai-triage-worker"
                )
            yield
        finally:
            for task in (worker_task, triage_task):
                if task is not None:
                    task.cancel()
                    with suppress(asyncio.CancelledError):
                        await task
            if redis_client is not None:
                await redis_client.aclose()
            if s3_client is not None:
                s3_client.close()
            await pool.close()
            if llm is not None:
                await llm.aclose()

    application = FastAPI(title="Margin AI Worker", version="0.1.0", lifespan=lifespan)
    application.add_middleware(
        CORSMiddleware,
        allow_origins=[],
        allow_credentials=False,
        allow_methods=["GET", "POST"],
        allow_headers=["Content-Type", "X-Internal-Secret", "traceparent"],
    )
    telemetry_enabled = (
        settings.otel_enabled
        if settings is not None
        else os.getenv("OTEL_ENABLED", "false").strip().lower() in {"1", "true", "yes", "on"}
    )
    telemetry_endpoint = (
        settings.otel_exporter_otlp_endpoint
        if settings is not None
        else os.getenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:4318")
    )
    configure_telemetry(
        application,
        enabled=telemetry_enabled,
        endpoint=telemetry_endpoint,
    )

    @application.get("/health")
    async def health() -> dict[str, object]:
        configured = settings
        if configured is None:
            configured = get_settings()
        return {
            "status": "ok",
            "service": "ai-worker",
            "mockLlm": configured.mock_llm,
            "embeddingProvider": configured.embedding_provider,
        }

    @application.get("/metrics")
    async def metrics() -> Response:
        return Response(generate_latest(), media_type=CONTENT_TYPE_LATEST)

    @application.post("/internal/v1/rag/search")
    async def rag_search(
        payload: SearchRequest,
        request: Request,
        _: Annotated[None, Depends(require_internal_secret)],
    ) -> dict[str, object]:
        runtime: Runtime = request.app.state.runtime
        started = time.perf_counter()
        try:
            chunks = await runtime.retriever.retrieve(
                repo_id=payload.repo_id,
                actor_user_id=payload.actor_user_id,
                query=payload.query,
                mode=payload.mode,
                student_ai_mode=payload.student_ai_mode,
                search_strategy=payload.search_strategy,
                top_k=payload.top_k,
            )
        except RAGAccessError as exc:
            raise HTTPException(status_code=exc.status_code, detail=exc.detail) from exc
        duration = time.perf_counter() - started
        RETRIEVAL_SECONDS.observe(duration)
        return {
            "chunks": [
                ChunkResponse(
                    id=chunk.id,
                    document_id=chunk.document_id,
                    visibility=chunk.visibility,
                    content=chunk.content,
                    page_number=chunk.page_number,
                    token_count=chunk.token_count,
                    source_filename=chunk.source_filename,
                    score=chunk.score,
                ).model_dump(by_alias=True)
                for chunk in chunks
            ],
            "strategy": payload.search_strategy,
            "latencyMs": round(duration * 1000, 2),
        }

    @application.post("/internal/v1/ai/mentor-review/stream")
    async def mentor_review(
        payload: MentorReviewRequest,
        request: Request,
        _: Annotated[None, Depends(require_internal_secret)],
    ) -> StreamingResponse:
        runtime: Runtime = request.app.state.runtime
        prepared = await _prepare_mentor_stream(runtime, payload)
        return _stream_response(runtime, prepared)

    @application.post("/internal/v1/ai/student-helper/stream")
    async def student_helper(
        payload: StudentHelperRequest,
        request: Request,
        _: Annotated[None, Depends(require_internal_secret)],
    ) -> StreamingResponse:
        runtime: Runtime = request.app.state.runtime
        prepared = await _prepare_student_stream(runtime, payload)
        if is_prompt_injection(payload.question):
            record_injection_attempt(str(payload.actor_user_id), str(payload.repo_id))
            safe_sources = student_safe_sources(
                [chunk.source_event() for chunk in prepared.sources]
            )
            return StreamingResponse(
                _refusal_stream(safe_sources),
                media_type="text/event-stream",
                headers=_sse_headers(),
            )
        return _stream_response(runtime, prepared)

    return application


async def _prepare_mentor_stream(runtime: Runtime, payload: MentorReviewRequest) -> PreparedStream:
    with TRACER.start_as_current_span("rag.embed_query"):
        query_vector = await runtime.embeddings.embed_query(payload.prompt)
    with TRACER.start_as_current_span("rag.phase1_rls_hybrid_search") as span:
        span.set_attribute("margin.rag.mode", "MENTOR")
        span.set_attribute("margin.rag.repo_id", str(payload.repo_id))
        async with runtime.pool.connection() as conn:
            async with conn.transaction():
                await set_rls_context(conn, str(payload.actor_user_id))
                async with conn.cursor() as cursor:
                    await cursor.execute(
                        """
                        SELECT repository.title, repository.task_prompt, repository.constraints_markdown,
                               repository.student_ai_mode, membership.role
                        FROM repositories AS repository
                        JOIN repo_memberships AS membership
                          ON membership.repo_id = repository.id AND membership.user_id = %s
                        WHERE repository.id = %s
                        """,
                        (str(payload.actor_user_id), str(payload.repo_id)),
                    )
                    repo = await cursor.fetchone()
                    if repo is None:
                        raise HTTPException(status_code=404, detail="Repository not found.")
                    if repo["role"] not in {"OWNER", "REVIEWER"}:
                        raise HTTPException(
                            status_code=403,
                            detail="OWNER or REVIEWER membership is required.",
                        )

                    await cursor.execute(
                        """
                        SELECT id, repo_id, student_id, status
                        FROM threads WHERE id = %s AND repo_id = %s
                        """,
                        (str(payload.thread_id), str(payload.repo_id)),
                    )
                    thread = await cursor.fetchone()
                    if thread is None:
                        raise HTTPException(status_code=404, detail="Thread not found.")

                    history = await _load_history(cursor, payload.thread_id, 15)
                    images = await _load_image_object_keys(cursor, payload.thread_id, 4)
                    sources = await runtime.retriever.retrieve_in_transaction(
                        conn,
                        repo_id=payload.repo_id,
                        actor_user_id=payload.actor_user_id,
                        query=payload.prompt,
                        query_vector=query_vector,
                        mode="MENTOR",
                        student_ai_mode=repo["student_ai_mode"],
                    )
                    prompt = _build_mentor_prompt(repo, history, sources, payload.prompt)
                    return PreparedStream(
                        payload.actor_user_id,
                        payload.repo_id,
                        payload.thread_id,
                        MENTOR_SYSTEM_INSTRUCTION,
                        prompt,
                        sources,
                        history,
                        images if payload.include_images else [],
                        "AI_MENTOR_DRAFT" if payload.save_draft else None,
                    )


async def _prepare_student_stream(
    runtime: Runtime, payload: StudentHelperRequest
) -> PreparedStream:
    with TRACER.start_as_current_span("rag.embed_query"):
        query_vector = await runtime.embeddings.embed_query(payload.question)
    with TRACER.start_as_current_span("rag.phase1_rls_hybrid_search") as span:
        span.set_attribute("margin.rag.mode", "STUDENT")
        span.set_attribute("margin.rag.repo_id", str(payload.repo_id))
        async with runtime.pool.connection() as conn:
            async with conn.transaction():
                await set_rls_context(conn, str(payload.actor_user_id))
                async with conn.cursor() as cursor:
                    await cursor.execute(
                        """
                        SELECT thread.id, thread.repo_id, thread.student_id, repository.student_ai_mode
                        FROM threads AS thread
                        JOIN repositories AS repository ON repository.id = thread.repo_id
                        WHERE thread.id = %s AND thread.repo_id = %s
                        """,
                        (str(payload.thread_id), str(payload.repo_id)),
                    )
                    thread = await cursor.fetchone()
                    if thread is None or thread["student_id"] != payload.actor_user_id:
                        raise HTTPException(status_code=404, detail="Thread not found.")
                    student_ai_mode = thread["student_ai_mode"]
                    if student_ai_mode == "OFF":
                        raise HTTPException(
                            status_code=403,
                            detail="Student AI help is disabled for this repository.",
                        )
                    history = await _load_history(cursor, payload.thread_id, 15)
                    sources = await runtime.retriever.retrieve_in_transaction(
                        conn,
                        repo_id=payload.repo_id,
                        actor_user_id=payload.actor_user_id,
                        query=payload.question,
                        query_vector=query_vector,
                        mode="STUDENT",
                        student_ai_mode=student_ai_mode,
                    )
                    prompt = _build_student_prompt(
                        history, sources, payload.question, student_ai_mode
                    )
                    return PreparedStream(
                        payload.actor_user_id,
                        payload.repo_id,
                        payload.thread_id,
                        STUDENT_SYSTEM_INSTRUCTION,
                        prompt,
                        sources,
                        history,
                        [],
                        "AI_STUDENT_HELPER" if payload.persist_reply else None,
                    )


async def _load_history(cursor: Any, thread_id: UUID, limit: int) -> list[dict[str, Any]]:
    await cursor.execute(
        """
        SELECT message.sender_type, message.body, account.display_name, message.created_at
        FROM messages AS message
        LEFT JOIN users AS account ON account.id = message.sender_id
        WHERE message.thread_id = %s
        ORDER BY message.created_at DESC, message.id DESC
        LIMIT %s
        """,
        (str(thread_id), limit),
    )
    rows = await cursor.fetchall()
    return list(reversed(rows))


async def _load_image_object_keys(
    cursor: Any, thread_id: UUID, limit: int
) -> list[tuple[str, str]]:
    await cursor.execute(
        """
        SELECT attachment.object_key, attachment.content_type
        FROM attachments AS attachment
        WHERE attachment.thread_id = %s
          AND attachment.status = 'READY'
          AND attachment.content_type IN ('image/jpeg', 'image/png')
        ORDER BY attachment.created_at DESC, attachment.id DESC
        LIMIT %s
        """,
        (str(thread_id), limit),
    )
    return [(row["object_key"], row["content_type"]) for row in await cursor.fetchall()]


def _build_mentor_prompt(
    repo: dict[str, Any],
    history: list[dict[str, Any]],
    chunks: Sequence[RetrievedChunk],
    prompt: str,
) -> str:
    context = [
        f"Repository: {untrusted_xml('filename', str(repo['title']))}",
        f"Task prompt: {untrusted_xml('source_excerpt', str(repo['task_prompt']))}",
    ]
    if repo["constraints_markdown"]:
        context.append(
            "Private rubric (for mentor review only): "
            + untrusted_xml("source_excerpt", str(repo["constraints_markdown"]))
        )
    context.extend(_history_prompt(history, student_submission=True))
    context.extend(_source_prompt(chunks, include_rubric=True))
    context.append("Mentor request: " + untrusted_xml("student_question", prompt))
    context.append("Provide evidence-based feedback and a tentative criterion verdict.")
    return "\n\n".join(context)


def _build_student_prompt(
    history: list[dict[str, Any]],
    chunks: Sequence[RetrievedChunk],
    question: str,
    student_ai_mode: str,
) -> str:
    mode_guidance = {
        "CONCEPTS_ONLY": (
            "Explain general concepts using student-safe references. Do not assess or solve the specific "
            "submission; finish with a short understanding check."
        ),
        "SOCRATIC_HINTS": (
            "Offer one question-led hint at a time. Do not provide a final answer or complete solution. "
            "Use rubric guidance only to shape a hint, never quote it."
        ),
        "FULL_REVIEW": (
            "Give direct, evidence-based feedback on the student's work using only the visible submission "
            "and retrieved context. Never provide or infer a hidden worked solution."
        ),
    }
    context = [f"Student AI mode: {student_ai_mode}", mode_guidance[student_ai_mode]]
    context.extend(_history_prompt(history, student_submission=True))
    context.extend(_source_prompt(chunks, include_rubric=True))
    context.append("Student question: " + untrusted_xml("student_question", question))
    return "\n\n".join(context)


def _history_prompt(history: list[dict[str, Any]], *, student_submission: bool) -> list[str]:
    tag = "student_submission" if student_submission else "student_question"
    return [
        f"Conversation message ({item['sender_type']}): " + untrusted_xml(tag, str(item["body"]))
        for item in history
    ]


def _source_prompt(chunks: Sequence[RetrievedChunk], *, include_rubric: bool) -> list[str]:
    source_blocks: list[str] = []
    for chunk in chunks:
        if chunk.visibility == "RUBRIC" and not include_rubric:
            continue
        label = "Rubric Guidance" if chunk.visibility == "RUBRIC" else chunk.source_filename
        metadata = (
            f"[SOURCE visibility={chunk.visibility} chunk={chunk.id} page={chunk.page_number}]\n"
        )
        metadata += "Filename: " + untrusted_xml("filename", label)
        source_blocks.append(metadata + "\n" + untrusted_xml("source_excerpt", chunk.content))
    return source_blocks


def _stream_response(runtime: Runtime, prepared: PreparedStream) -> StreamingResponse:
    sources = [chunk.source_event() for chunk in prepared.sources]
    if prepared.system_instruction == STUDENT_SYSTEM_INSTRUCTION:
        sources = student_safe_sources(sources)
    return StreamingResponse(
        _stream_events(runtime, prepared, sources),
        media_type="text/event-stream",
        headers=_sse_headers(),
    )


async def _stream_events(
    runtime: Runtime, prepared: PreparedStream, sources: list[dict[str, object]]
) -> AsyncIterator[str]:
    ACTIVE_SSE.inc()
    generated: list[str] = []
    try:
        yield _sse("sources", {"sources": sources})
        images = await _download_images(runtime, prepared.image_objects)
        started = time.perf_counter()
        try:
            async for token in runtime.llm.stream_text(
                system_instruction=prepared.system_instruction,
                prompt=prepared.prompt,
                images=images,
            ):
                generated.append(token)
                yield _sse("token", {"text": token})
            LLM_SECONDS.observe(time.perf_counter() - started)
        except Exception:
            LOGGER.exception("AI generation failed after request context was released")
            yield _sse("error", {"message": "The AI response could not be completed."})
            yield _sse("done", {"ok": False})
            return

        if prepared.system_instruction == MENTOR_SYSTEM_INSTRUCTION:
            yield _sse("verdict", {"verdict": _mentor_verdict(prepared.sources)})
        if prepared.persist_kind and generated:
            try:
                await _persist_ai_message(
                    runtime,
                    prepared.actor_user_id,
                    prepared.thread_id,
                    prepared.persist_kind,
                    "".join(generated),
                )
            except Exception:
                LOGGER.exception("Unable to persist generated AI message after stream completion")
                yield _sse("error", {"message": "The response streamed but could not be saved."})
                yield _sse("done", {"ok": False})
                return
        yield _sse("done", {"ok": True})
    finally:
        ACTIVE_SSE.dec()


async def _refusal_stream(sources: list[dict[str, object]]) -> AsyncIterator[str]:
    yield _sse("sources", {"sources": sources})
    refusal = student_injection_refusal()
    words = refusal.split(" ")
    size = max(1, len(words) // 5)
    for offset in range(0, len(words), size):
        yield _sse("token", {"text": " ".join(words[offset : offset + size]) + " "})
    yield _sse("done", {"ok": True, "refused": True})


async def _download_images(
    runtime: Runtime, objects: list[tuple[str, str]]
) -> list[tuple[bytes, str]]:
    result: list[tuple[bytes, str]] = []
    for key, mime_type in objects[:4]:
        try:
            data = await asyncio.to_thread(
                _download_image_sync,
                runtime.s3,
                runtime.settings.s3_bucket,
                key,
                runtime.settings.s3_max_stream_image_bytes,
            )
        except Exception:
            LOGGER.warning("Skipping an unavailable image attachment for AI context", exc_info=True)
            continue
        result.append((data, mime_type))
    return result


def _download_image_sync(s3: Any, bucket: str, key: str, max_bytes: int) -> bytes:
    response = s3.get_object(Bucket=bucket, Key=key)
    body = response["Body"]
    try:
        size = response.get("ContentLength")
        if size is not None and size > max_bytes:
            raise ValueError("Attachment exceeds multimodal context limit")
        data = body.read(max_bytes + 1)
    finally:
        body.close()
    if len(data) > max_bytes:
        raise ValueError("Attachment exceeds multimodal context limit")
    return cast(bytes, data)


async def _persist_ai_message(
    runtime: Runtime, actor_user_id: UUID, thread_id: UUID, sender_type: str, body: str
) -> None:
    async with runtime.pool.connection() as conn, conn.transaction():
        await set_rls_context(conn, str(actor_user_id))
        async with conn.cursor() as cursor:
            await cursor.execute(
                """
                    INSERT INTO messages (thread_id, sender_id, sender_type, body)
                    VALUES (%s, %s, %s, %s)
                    """,
                (str(thread_id), str(actor_user_id), sender_type, body[:20_000]),
            )
            await cursor.execute(
                "UPDATE threads SET last_message_at = now(), updated_at = now() WHERE id = %s",
                (str(thread_id),),
            )


def _mentor_verdict(chunks: Sequence[RetrievedChunk]) -> dict[str, object]:
    evidence = [
        {"chunkId": str(chunk.id), "visibility": chunk.visibility, "excerpt": chunk.content[:240]}
        for chunk in chunks[:3]
        if chunk.visibility in {"STUDENT_SAFE", "RUBRIC", "SOLUTION"}
    ]
    return {
        "overallStatus": "NEEDS_REVIEW",
        "criteria": [
            {
                "criterion": "Evidence against the task and rubric",
                "verdict": "Needs mentor confirmation",
                "evidence": evidence,
                "suggestion": "Compare the submitted work with each explicit requirement before deciding.",
            }
        ],
    }


def _sse(event: str, payload: dict[str, object]) -> str:
    data = json.dumps(payload, separators=(",", ":"), ensure_ascii=False)
    return f"event: {event}\ndata: {data}\n\n"


def _sse_headers() -> dict[str, str]:
    return {"Cache-Control": "no-cache", "X-Accel-Buffering": "no"}


app = create_app()
