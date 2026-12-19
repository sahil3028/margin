# ADR-005: AI Gateway Resilience and Pool Isolation

- Status: Accepted
- Date: 2026-12-19

## Context

`api-core` owns public authentication, repository authorization, rate admission, and the stable client-facing API. `ai-worker` owns model-side retrieval and generation. The gateway must preserve tenant isolation while proxying potentially long SSE streams and must keep the Hikari pool available to normal repository and thread traffic.

## Decisions

- Each gateway endpoint performs authorization inside `RlsTransactionRunner.runAsUser`. That transaction resolves the thread or repository, role, and database-owned student AI mode, then commits before Redis rate limiting or any HTTP request. Repository search mode and student policy are derived from membership and repository rows; request payloads cannot select their own mode.
- AI requests use a single atomic Redis Lua fixed-window limiter keyed by user and aligned time bucket. Rate rejection returns RFC 7807 `429`, `Retry-After`, and rate limit headers before a circuit-breaker permission or upstream call is attempted. The rejected request counter is exported through Micrometer.
- A programmatic Resilience4j 2.4.0 registry owns the named `ai-worker` breaker, with tagged Micrometer metrics. Only transport errors, timeouts, upstream `5xx`, and upstream `429` count as breaker failures. Domain `4xx` responses count as completed upstream calls. An open breaker returns a clean `503` while repository and message endpoints remain independent.
- The gateway uses Java's HTTP/1.1 `HttpClient` on a virtual-thread executor. SSE events are parsed and relayed through `SseEmitter`; timeout, completion, or client disconnect closes the upstream body, cancels the virtual-thread task, and releases an unresolved breaker permission. Successful completion and upstream availability failure each resolve the permission once.
- W3C `traceparent` is validated and propagated to `ai-worker`; missing or malformed values receive a new version-00 context. `X-Trace-Id` and rate limit headers are returned to clients and exposed through CORS.
- `rag/search` returns asynchronously and uses the same rate and breaker admission. Its phase-one database transaction has ended before scheduling the worker call. If the worker is unavailable, the gateway response is a ProblemDetail; message reads and writes continue through their independent API paths.

## Consequences

SSE generation does not reserve a database connection, so long model latency does not consume Hikari capacity. Redis and Resilience4j state protect the worker independently of PostgreSQL. The gateway repeats key authorization checks performed by the worker, and the worker remains authoritative for its own RLS access. Micrometer exports breaker state/call metrics and AI rate-limit rejection counts for Prometheus.
