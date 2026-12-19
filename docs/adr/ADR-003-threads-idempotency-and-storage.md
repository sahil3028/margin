# ADR-003: Submission Threads, Idempotency, and Secure Object Storage

- Status: Accepted
- Date: 2026-12-19

## Context

Margin needs private student submission threads, reliable retry semantics for writes, and secure file uploads without keeping application database connections open during object-store or image-processing work. Mentor knowledge documents also need a durable handoff contract for the future ingestion worker.

## Decisions

- Threads are unique per `(repo_id, student_id)`. PostgreSQL RLS remains the access boundary for thread and message reads and writes; mentor drafts are hidden by the existing message policy for submitters. Messages use descending keyset pagination on `(created_at, id)`, matching `idx_messages_thread_cursor`; opaque cursors encode the timestamp and UUID and avoid offset scans or duplicate page boundaries.
- Idempotency keys are validated, SHA-256 hashed, and stored in `idempotency_keys` for 24 hours. The operation and reservation are committed in one RLS-scoped transaction. Replays with the same method and path return the original status and JSON response with `Idempotency-Replayed: true`; reuse on another path or method conflicts.
- Uploads use short-lived (60 second) path-style S3 presigned URLs against RustFS. Object keys are generated from repository, thread/document, and UUID values; client filenames never become keys. Finalization follows three phases: authorize/read metadata in a short transaction, download and verify/sanitize bytes without a database connection, then update status in a second short transaction. Invalid uploads are deleted from S3 and marked failed.
- Validation checks declared size limits and file magic bytes, verifies DOCX structure with archive expansion guards, and rejects invalid UTF-8 or NUL bytes in text files. JPEG and PNG uploads are decoded and re-encoded to remove metadata. Knowledge document SHA-256 is checked against the original upload before image sanitation, and the original hash remains the deduplication identity.
- Verified knowledge documents transition to `QUEUED` in PostgreSQL before a JSON job is pushed to Redis list `margin:ingestion:queue` with `RPUSH`. The payload includes job/document/repository IDs, object key, original filename, content type, visibility, source SHA-256, attempt number, and enqueue timestamp. Redis enqueue failure marks the document `FAILED`; a future worker must treat the queue as the handoff contract and make processing retry-safe.

## Consequences

The database remains authoritative for tenant and visibility isolation, while RustFS stores bytes and Redis carries ingestion jobs. Presigned URLs are short-lived and scoped to generated keys. Queue delivery is at-least-once in practice around process failure, so the future worker must be idempotent by `jobId` or `documentId`.
