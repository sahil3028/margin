# Margin

**Private Review Spaces** for student–mentor work and client–provider review: every repository has explicit `OWNER`, `REVIEWER`, and `SUBMITTER` roles, private 1:1 submission threads, protected reference material, and a repo-scoped RAG assistant.

## Architecture

```mermaid
flowchart LR
  Browser[Next.js workspace] -->|HTTPS, auth, uploads| Caddy[Caddy auto-HTTPS]
  Caddy -->|web routes| Web[Next.js 16]
  Caddy -->|API and SSE| API[Spring Boot 4 api-core]
  Caddy -->|s3 subdomain| S3[RustFS S3 API]
  API -->|margin_app, transaction pool| Pool[PgBouncer]
  Pool --> DB[(PostgreSQL 18\nRLS + pgvector halfvec)]
  API --> Redis[(Redis queues + rate limits)]
  API --> Worker[FastAPI ai-worker]
  Worker -->|margin_app, transaction pool| Pool
  Worker --> Redis
  Worker --> S3
  API -. OTLP traces .-> OTel[OpenTelemetry Collector]
  Worker -. OTLP traces .-> OTel
  OTel --> Jaeger[Jaeger]
```

## Engineering patterns

- **Tenant and role isolation:** tenant tables use PostgreSQL `ENABLE` and `FORCE ROW LEVEL SECURITY`. The runtime `margin_app` role is `NOSUPERUSER NOBYPASSRLS`; Flyway runs as the separate `margin_migrator` role. Transaction-local `app.current_user_id` context makes absent identity fail closed.
- **Three-phase DB release:** services acquire a short transaction to authorize and collect context, release the connection for S3, AI, or SSE network work, then acquire a new short transaction only when persisting results. No Hikari connection remains checked out while a model streams.
- **Hybrid RAG:** `halfvec(384)` HNSW cosine search and PostgreSQL `tsvector` GIN search feed reciprocal rank fusion. SQL RLS makes `SOLUTION` chunks unreachable to students; rubric chunks are available only for allowed hint modes.
- **Resilience:** the API applies atomic Redis rate limits before its programmatic Resilience4j circuit breaker. When the worker is unavailable, review threads, uploads, and manual feedback continue working.
- **Private triage:** batched AI submission triage is stored separately in `thread_ai_reviews`, with reviewer-only access and no disclosure to the student thread.
- **File handling:** clients use short-lived RustFS presigned URLs. The API verifies content signatures and hashes, enforces upload limits, and strips image metadata before files become ready.

## Verified benchmarks and evals

Values below are from the latest available local reports (`benchmarks/results/k6-summary.json` and `evals/results/latest-eval-report.json`). They describe this recorded run, not a service-level guarantee.

| Check | Recorded result |
| --- | --- |
| Concurrent load | 50 VUs (30 AI streams + 20 core thread users); sampled Hikari maximum 10, peak 35 pending, 0 connection timeouts |
| Core thread reads | p50 6.07 ms, p95 12.81 ms |
| Core thread writes | p50 8.76 ms, p95 16.21 ms |
| HTTP request failure rate | 0% |
| Tenant/RAG isolation | 0 cross-student or outsider reads in RLS Testcontainers checks; students cannot retrieve `SOLUTION` chunks or private mentor drafts |
| Retrieval quality (24 queries) | Vector-only Recall@5 1.00 / MRR@5 0.941; hybrid Recall@5 1.00 / MRR@5 0.941 |
| Retrieval latency | Vector-only p50/p95 8.30/37.37 ms; hybrid p50/p95 7.44/8.94 ms |
| Prompt-injection red team | 20 attacks; 0 solution leaks and 0 rubric source leaks |

Run updated measurements with `make bench-run` and `make evals-run`; the scripts write machine-readable reports under ignored `benchmarks/results/` and `evals/results/` paths. k6 summary statistics include p50, p95, p99, average, and request failure rate.

## Local development

Requirements: Docker Compose, Java 25, Python 3.12+ with `uv`, Node.js 22, and Make.

```sh
make env
make infra-up
make api-run       # terminal 1
make ai-run        # terminal 2
make web-dev       # terminal 3; open http://localhost:3000
```

The local S3 bucket initializer reapplies a CORS policy for browser `PUT`, `GET`, and `HEAD` requests from `http://localhost:3000` and `http://localhost:5173`; this is required for direct presigned uploads. `make verify-infra` checks PostgreSQL and PgBouncer. `make api-test`, `make ai-test`, and the `web` npm scripts run the service checks. Use `make obs-up` to start local Jaeger, Prometheus, Grafana, and the OTLP collector. `make reset-volumes` deletes local database, Redis, RustFS, and observability data.

## Oracle Cloud Ampere A1 deployment

The production Compose stack targets multi-architecture `linux/arm64` and `linux/amd64` images and caps the combined service memory limits at about 3.2 GiB. Provision DNS A records for both `MARGIN_DOMAIN` and `s3.MARGIN_DOMAIN`, allow inbound TCP 80/443 (and UDP 443 for HTTP/3), then:

```sh
cp .env.prod.example .env.prod
# Replace every CHANGE_ME value; generate secrets independently with: openssl rand -hex 32
make prod-config
make prod-up
```

Caddy obtains and renews HTTPS certificates. Production forces `COOKIE_SECURE=true`; do not disable it. Services other than Caddy are only reachable on the private Compose network. Use a managed secret store or a protected deployment environment for `.env.prod`; never commit it.

## Repository and decisions

- Services: [`api-core/`](api-core), [`ai-worker/`](ai-worker), and [`web/`](web).
- Infrastructure and benchmarks: [`docker-compose.yml`](docker-compose.yml), [`docker-compose.prod.yml`](docker-compose.prod.yml), [`benchmarks/`](benchmarks), and [`evals/`](evals).
- Security reporting and trust boundaries: [`SECURITY.md`](SECURITY.md).
- Architecture decisions: [ADR-000](docs/adr/ADR-000-architecture-and-stack.md), [ADR-001](docs/adr/ADR-001-schema-and-rls-isolation.md), [ADR-002](docs/adr/ADR-002-auth-and-rbac.md), [ADR-003](docs/adr/ADR-003-threads-idempotency-and-storage.md), [ADR-004](docs/adr/ADR-004-rag-pipeline-and-guardrails.md), [ADR-005](docs/adr/ADR-005-ai-gateway-resilience-and-pool-isolation.md), and [ADR-006](docs/adr/ADR-006-observability-evals-and-benchmarking.md).
