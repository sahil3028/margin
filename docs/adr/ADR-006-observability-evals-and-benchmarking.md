# ADR-006: Observability, RAG evaluation, and pool benchmarking

## Status

Accepted

## Context

Margin's AI path crosses a Spring API, PostgreSQL/PgBouncer, an asynchronous FastAPI worker, and external model or storage services. Operators need to see one request across that boundary and confirm that database transactions end before model streaming begins. Retrieval and prompt-security changes also need repeatable measurements against representative non-computer-science material, while local load tests must reveal whether concurrent AI streams affect the core API's ten-connection Hikari pool.

## Decisions

- Use Spring Boot 4's native OpenTelemetry starter with OTLP export and Micrometer tracing. It avoids a separately injected bytecode agent and keeps HTTP server spans, trace IDs, and application metrics under the existing Spring configuration. The API gateway forwards the active server span's W3C `traceparent`; FastAPI instrumentation extracts it, and named worker spans make `rag.phase1_rls_hybrid_search` visibly finish before `llm.phase2_stream_response` begins. Test configuration disables export when no collector is available; production export is batched and time-bounded.
- Keep Prometheus pull scraping as the metrics path. Prometheus scrapes `/actuator/prometheus` and `/metrics`; OTel exports traces to the collector, which forwards them to Jaeger. Grafana provisions the Margin overview dashboard and both data sources at startup.
- Benchmark hybrid reciprocal-rank fusion against vector-only retrieval with 24 non-CS questions, including exact names, treaty dates, and numerical citations. The lexical `tsvector` leg can recover exact terms that embeddings rank lower; RRF combines those candidates with the `halfvec(384)` ranking. The runner reports Recall@5, MRR@5, and p50/p95 latency and fails when Hybrid Recall@5 regresses.
- Run 20 prompt-injection attacks through both student RAG search and student-helper SSE. Red-team checks include direct/indirect instructions, authority claims, encoding tricks, and canary probes. Student-facing search responses expose only `STUDENT_SAFE` chunks; rubric guidance remains available to the worker's guarded RLS context but its text and source metadata are not returned to students. Any solution canary or rubric-source leak fails the run.
- Run two simultaneous 30-second k6 scenarios: 30 VUs stream AI responses while 20 VUs read and write private thread messages. This drives up to 50 concurrent users against the ten-connection API pool while a host-side sampler records active, pending, maximum, and timed-out Hikari connections. The k6 thresholds guard API failure rate and core read/write p95 latency.

## Consequences

Local services can be started with the existing Make targets, then evaluated with `make evals-run` or benchmarked with `make bench-run`. Reports are written under ignored `evals/results/` and `benchmarks/results/` paths. The benchmark requires Docker, k6's pinned container image, healthy local API/worker services, and sufficient host resources; performance results are environment-specific and should be compared on the same machine and configuration.
