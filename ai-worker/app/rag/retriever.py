"""RLS-enforced PostgreSQL hybrid retrieval using halfvec and full-text indexes."""

from __future__ import annotations

import math
from dataclasses import dataclass
from typing import Any, Literal
from uuid import UUID

from psycopg import AsyncConnection
from psycopg_pool import AsyncConnectionPool

from app.embeddings import EmbeddingProvider
from app.telemetry import get_tracer

SearchMode = Literal["MENTOR", "STUDENT"]
SearchStrategy = Literal["hybrid", "vector_only"]
REVIEWER_ROLES = {"OWNER", "REVIEWER"}
STUDENT_AI_MODES = {"OFF", "CONCEPTS_ONLY", "SOCRATIC_HINTS", "FULL_REVIEW"}
TRACER = get_tracer()


class RAGAccessError(Exception):
    def __init__(self, status_code: int, detail: str) -> None:
        super().__init__(detail)
        self.status_code = status_code
        self.detail = detail


@dataclass(frozen=True, slots=True)
class RetrievedChunk:
    id: UUID
    document_id: UUID
    repo_id: UUID
    visibility: str
    content: str
    page_number: int | None
    token_count: int | None
    source_filename: str
    score: float

    def source_event(self) -> dict[str, object]:
        return {
            "chunkId": str(self.id),
            "documentId": str(self.document_id),
            "visibility": self.visibility,
            "filename": self.source_filename,
            "pageNumber": self.page_number,
        }


class HybridRetriever:
    def __init__(self, pool: AsyncConnectionPool[Any], embeddings: EmbeddingProvider) -> None:
        self._pool = pool
        self._embeddings = embeddings

    async def retrieve(
        self,
        *,
        repo_id: UUID,
        actor_user_id: UUID,
        query: str,
        mode: SearchMode,
        student_ai_mode: str | None = None,
        search_strategy: SearchStrategy = "hybrid",
        top_k: int = 6,
    ) -> list[RetrievedChunk]:
        if not query.strip():
            raise RAGAccessError(400, "query must not be blank")
        if search_strategy not in {"hybrid", "vector_only"}:
            raise RAGAccessError(400, "searchStrategy must be hybrid or vector_only")
        limit = max(1, min(int(top_k), 20))
        with TRACER.start_as_current_span("rag.embed_query"):
            query_vector = await self._embeddings.embed_query(query)
        vector_literal = _halfvec_literal(query_vector)
        with TRACER.start_as_current_span("rag.phase1_rls_hybrid_search") as span:
            span.set_attribute("margin.rag.mode", mode)
            span.set_attribute("margin.rag.strategy", search_strategy)
            span.set_attribute("margin.rag.repo_id", str(repo_id))
            async with self._pool.connection() as conn, conn.transaction():
                async with conn.cursor() as cursor:
                    await cursor.execute(
                        "SELECT set_config('app.current_user_id', %s, true)",
                        (str(actor_user_id),),
                    )
                    actual_ai_mode = await _require_repo_access(
                        cursor, repo_id, actor_user_id, mode
                    )
                    if (
                        mode == "STUDENT"
                        and student_ai_mode is not None
                        and student_ai_mode != actual_ai_mode
                    ):
                        raise RAGAccessError(
                            409, "studentAiMode does not match the repository policy."
                        )
                    student_rag = mode == "STUDENT" and actual_ai_mode in {
                        "SOCRATIC_HINTS",
                        "FULL_REVIEW",
                    }
                    await cursor.execute(
                        "SELECT set_config('app.student_rag_context', %s, true)",
                        ("true" if student_rag else "",),
                    )
                    await cursor.execute("SET LOCAL hnsw.iterative_scan = 'relaxed_order'")
                    if search_strategy == "vector_only":
                        await cursor.execute(
                            VECTOR_ONLY_SQL,
                            (vector_literal, str(repo_id), vector_literal, limit),
                        )
                    else:
                        await cursor.execute(
                            HYBRID_RRF_SQL,
                            (
                                vector_literal,
                                str(repo_id),
                                vector_literal,
                                query,
                                str(repo_id),
                                query,
                                limit,
                            ),
                        )
                    rows = await cursor.fetchall()
                    return [_map_chunk(row) for row in rows]

    async def retrieve_in_transaction(
        self,
        conn: AsyncConnection[Any],
        *,
        repo_id: UUID,
        actor_user_id: UUID,
        query: str,
        query_vector: list[float],
        mode: SearchMode,
        student_ai_mode: str,
        search_strategy: SearchStrategy = "hybrid",
        top_k: int = 6,
    ) -> list[RetrievedChunk]:
        """Search on an already-authorized short transaction (for stream context fetches)."""
        limit = max(1, min(int(top_k), 20))
        async with conn.cursor() as cursor:
            await cursor.execute(
                "SELECT set_config('app.current_user_id', %s, true)", (str(actor_user_id),)
            )
            actual_ai_mode = await _require_repo_access(cursor, repo_id, actor_user_id, mode)
            if mode == "STUDENT" and student_ai_mode != actual_ai_mode:
                raise RAGAccessError(409, "studentAiMode does not match the repository policy.")
            student_rag = mode == "STUDENT" and actual_ai_mode in {
                "SOCRATIC_HINTS",
                "FULL_REVIEW",
            }
            await cursor.execute(
                "SELECT set_config('app.student_rag_context', %s, true)",
                ("true" if student_rag else "",),
            )
            await cursor.execute("SET LOCAL hnsw.iterative_scan = 'relaxed_order'")
            if search_strategy == "vector_only":
                await cursor.execute(
                    VECTOR_ONLY_SQL,
                    (
                        _halfvec_literal(query_vector),
                        str(repo_id),
                        _halfvec_literal(query_vector),
                        limit,
                    ),
                )
            else:
                await cursor.execute(
                    HYBRID_RRF_SQL,
                    (
                        _halfvec_literal(query_vector),
                        str(repo_id),
                        _halfvec_literal(query_vector),
                        query,
                        str(repo_id),
                        query,
                        limit,
                    ),
                )
            return [_map_chunk(row) for row in await cursor.fetchall()]


async def _require_repo_access(
    cursor: Any, repo_id: UUID, actor_user_id: UUID, mode: SearchMode
) -> str:
    await cursor.execute(
        """
        SELECT membership.role, repository.student_ai_mode
        FROM repositories AS repository
        JOIN repo_memberships AS membership
          ON membership.repo_id = repository.id AND membership.user_id = %s
        WHERE repository.id = %s
        """,
        (str(actor_user_id), str(repo_id)),
    )
    row = await cursor.fetchone()
    if row is None:
        raise RAGAccessError(404, "Repository not found.")
    if mode == "MENTOR" and row["role"] not in REVIEWER_ROLES:
        raise RAGAccessError(403, "OWNER or REVIEWER membership is required for mentor search.")
    if row["student_ai_mode"] not in STUDENT_AI_MODES:
        raise RAGAccessError(409, "Repository AI mode is invalid.")
    if mode == "STUDENT" and row["role"] != "SUBMITTER":
        raise RAGAccessError(403, "Student search requires SUBMITTER membership.")
    if mode == "STUDENT" and row["student_ai_mode"] == "OFF":
        raise RAGAccessError(403, "Student AI help is disabled for this repository.")
    return str(row["student_ai_mode"])


def _halfvec_literal(vector: list[float]) -> str:
    if len(vector) != 384 or any(not math.isfinite(value) for value in vector):
        raise ValueError("Query embedding must contain 384 finite values")
    return "[" + ",".join(format(value, ".8g") for value in vector) + "]"


def _map_chunk(row: dict[str, Any]) -> RetrievedChunk:
    visibility = str(row["visibility"])
    filename = row.get("original_filename")
    if not filename:
        filename = "Rubric Guidance" if visibility == "RUBRIC" else "Reference Document"
    return RetrievedChunk(
        id=row["id"],
        document_id=row["document_id"],
        repo_id=row["repo_id"],
        visibility=visibility,
        content=row["content"],
        page_number=row["page_number"],
        token_count=row["token_count"],
        source_filename=str(filename),
        score=float(row["score"]),
    )


VECTOR_ONLY_SQL = """
SELECT chunk.id, chunk.document_id, chunk.repo_id, chunk.visibility, chunk.content,
       chunk.page_number, chunk.token_count, document.original_filename,
       (1.0 - (chunk.embedding <=> %s::halfvec(384)))::double precision AS score
FROM document_chunks AS chunk
LEFT JOIN repo_documents AS document ON document.id = chunk.document_id
WHERE chunk.repo_id = %s AND chunk.embedding IS NOT NULL
ORDER BY chunk.embedding <=> %s::halfvec(384), chunk.id
LIMIT %s
"""

HYBRID_RRF_SQL = """
WITH vec_candidates AS (
    SELECT candidate.id, candidate.distance,
           row_number() OVER (ORDER BY candidate.distance, candidate.id) AS vec_rank
    FROM (
        SELECT chunk.id, chunk.embedding <=> %s::halfvec(384) AS distance
        FROM document_chunks AS chunk
        WHERE chunk.repo_id = %s AND chunk.embedding IS NOT NULL
        ORDER BY chunk.embedding <=> %s::halfvec(384), chunk.id
        LIMIT 20
    ) AS candidate
),
lex_candidates AS (
    SELECT candidate.id, candidate.lex_score,
           row_number() OVER (ORDER BY candidate.lex_score DESC, candidate.id) AS lex_rank
    FROM (
        SELECT chunk.id,
               ts_rank_cd(chunk.search_vector, websearch_to_tsquery('english', %s)) AS lex_score
        FROM document_chunks AS chunk
        WHERE chunk.repo_id = %s
          AND chunk.search_vector @@ websearch_to_tsquery('english', %s)
        ORDER BY lex_score DESC, chunk.id
        LIMIT 20
    ) AS candidate
),
fused AS (
    SELECT COALESCE(vec_candidates.id, lex_candidates.id) AS id,
           COALESCE(1.0 / (60 + vec_candidates.vec_rank), 0.0)
             + COALESCE(1.0 / (60 + lex_candidates.lex_rank), 0.0) AS rrf_score
    FROM vec_candidates
    FULL OUTER JOIN lex_candidates ON lex_candidates.id = vec_candidates.id
)
SELECT chunk.id, chunk.document_id, chunk.repo_id, chunk.visibility, chunk.content,
       chunk.page_number, chunk.token_count, document.original_filename,
       fused.rrf_score::double precision AS score
FROM fused
JOIN document_chunks AS chunk ON chunk.id = fused.id
LEFT JOIN repo_documents AS document ON document.id = chunk.document_id
ORDER BY fused.rrf_score DESC, chunk.id
LIMIT %s
"""
