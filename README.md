# Margin

Margin is a local-first foundation for private review spaces that can run locally and on Oracle Cloud Ampere A1 (`linux/arm64`). The repository contains the infrastructure foundation and the first `api-core` data layer: dual-role PostgreSQL connectivity, Flyway schema, database-enforced tenant/RAG policies, and a Testcontainers isolation test. Authentication, CRUD endpoints, `ai-worker`, and `web` remain future sections.

## Start local infrastructure

Requirements: Docker Engine with the Compose plugin and Make.

```sh
make env          # create .env from .env.example if missing
make infra-up     # PostgreSQL, PgBouncer, Redis, RustFS, and the S3 bucket
make verify-infra
```

Run the API isolation test with `make api-test` (Docker is required for its PostgreSQL 18 + pgvector Testcontainer). After starting infrastructure, run the API with `make api-run`; its health endpoint is `/api/v1/health` and Actuator readiness is at `/actuator/health/readiness`. Spring reads configuration from process environment variables and has local defaults matching `.env.example`; export any customized values before running the API.

Optional observability stack:

```sh
make obs-up
```

Local service ports default to PostgreSQL `5432`, PgBouncer `6432`, Redis `6379`, RustFS S3 API `9000`, RustFS console `9001`, Jaeger UI `16686`, Prometheus `9090`, and Grafana `3001`. Change ports and credentials in `.env` as needed. The passwords in `.env.example` are for local development only; replace them before any shared or deployed use.

Use `make down` to stop the stack. `make reset-volumes` deletes the local database, Redis, object-storage, and observability data.

## Repository map

- `api-core/`, `ai-worker/`, `web/`: reserved for future application services.
- `infra/`: database bootstrap, PgBouncer-by-environment configuration, and observability configuration.
- `docs/adr/`: architecture decisions.

See [AGENTS.md](AGENTS.md) for the required engineering and security contract and [ADR-000](docs/adr/ADR-000-architecture-and-stack.md) for the stack rationale.

