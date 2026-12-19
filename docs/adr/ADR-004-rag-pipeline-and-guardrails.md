# ADR-004: RAG Pipeline, Ingestion, and Guardrails

- Status: Accepted
- Date: 2026-12-19

## Context

Margin needs asynchronous document indexing, tenant-safe hybrid retrieval, and AI responses that keep database connections out of object-store and model calls. The ingestion worker consumes jobs emitted by `api-core`; the core service remains responsible for upload validation and document visibility.

## Decisions

- Documents are downloaded in memory from RustFS, parsed by content type, split into paragraph and sentence-aware chunks, embedded in bounded batches, and stored in `document_chunks.embedding` as `halfvec(384)`. PDF page numbers are retained; text and DOCX page numbers remain null when the parser cannot know them. The worker validates the queue fields against the database row and checks that the stored object size still matches verified metadata.
- Each worker job carries the repository `ownerId` in addition to the document and repository fields. `api-core` obtains that ID while the uploading reviewer has repository visibility and adds it to the internal Redis payload. The worker establishes transaction-local RLS context with that ID, confirms it is still the repository OWNER, and then reads or updates the document. This preserves the `margin_app` role and avoids a worker-side RLS bypass.
- Ingestion follows three phases: (1) claim the document and mark `INDEXING` in a short RLS transaction; (2) perform RustFS download, parsing, and embedding with no database connection held; (3) replace prior chunks and mark the document `READY` in another short transaction. Chunk replacement makes retries idempotent. Retryable dependency failures use bounded exponential backoff; permanent parse errors and exhausted retries mark the document `FAILED` and push `{originalJob, error, failedAt}` to `margin:ingestion:dlq`.
- Hybrid retrieval computes the query embedding before opening a database transaction. The transaction sets `app.current_user_id` and `app.student_rag_context` with `set_config(..., true)`, uses HNSW cosine candidates from `halfvec(384)` and GIN-backed `tsvector` candidates, then applies reciprocal rank fusion with `k=60`. Vector-only search is retained for future evaluation comparisons.
- `document_chunks` RLS is the authority for visibility. Student retrieval runs as a `SUBMITTER`; repository policy can reveal `RUBRIC` only in allowed hint modes and never reveals `SOLUTION`. The document join is a `LEFT JOIN` because RLS can hide a rubric's `repo_documents` row while allowing its chunk; the worker/API uses the neutral label “Rubric Guidance” when the filename is hidden.
- The embedding interface supports deterministic local mock vectors, optional CPU FastEmbed ONNX vectors, and Gemini embeddings. LLM responses use either an async mock streamer or Gemini async streaming. Student content, prior messages, filenames, and retrieved excerpts are XML-boundary escaped and explicitly marked untrusted. A preflight detector refuses common rubric/system-prompt extraction attempts. Student `sources` SSE events contain only `STUDENT_SAFE` citations; rubric text and hidden filenames are never sent in those events.
- Internal endpoints require `X-Internal-Secret`, compared in constant time. Mentor and student SSE flows fetch all required rows and retrieval context in a short phase-one transaction, release the connection before RustFS or LLM work, and optionally persist generated messages in a new phase-three transaction. `/health` is unauthenticated and `/metrics` exports Prometheus counters, histograms, and active-stream gauges.

## Consequences

PostgreSQL RLS stays the source of truth for both retrieval and AI context. Jobs are re-enqueued after handled failures and shutdown cancellation, and chunk replacement is idempotent. Redis `BLPOP` removes an item before processing, so a hard process or host crash between pop and retry can lose an in-flight item; a future durable-ack queue would be needed to cover that failure mode. Model providers can be swapped without changing the queue or RAG data model, and local mock modes keep unit and load tests independent of external model downloads.
