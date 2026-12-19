# Margin

Margin is a local-first foundation for private review spaces that can run locally and on Oracle Cloud Ampere A1 (`linux/arm64`). It includes the API data layer, authentication and repository RBAC, private submissions and document storage, the AI worker and gateway, observability tooling, and a Next.js workspace for mentor and student flows.

## Start local infrastructure

Requirements: Docker Engine with the Compose plugin and Make.

```sh
make env          # create .env from .env.example if missing
make infra-up     # PostgreSQL, PgBouncer, Redis, RustFS, and the S3 bucket
make verify-infra
```

`s3-bucket-init` creates the private upload bucket and reapplies its browser CORS policy on each run. It permits presigned `PUT`, `GET`, and `HEAD` requests from `http://localhost:3000` and `http://localhost:5173`, with all request headers allowed and `ETag` exposed. If you change this policy on an already-running stack, rerun it with `docker compose run --rm s3-bucket-init`.

Run the API isolation test with `make api-test` (Docker is required for its PostgreSQL 18 + pgvector Testcontainer). After starting infrastructure, run the API with `make api-run`; its health endpoint is `/api/v1/health` and Actuator readiness is at `/actuator/health/readiness`. Spring reads configuration from process environment variables and has local defaults matching `.env.example`; export any customized values before running the API.

## Run the web workspace

Install dependencies with `make web-install`, then run `make web-dev` and open [http://localhost:3000](http://localhost:3000). The development target copies `web/.env.local.example` to `web/.env.local` when needed. `make web-build` creates the standalone Next.js build and `make web-lint` runs ESLint. The frontend keeps access tokens in memory and relies on the API for authorization; it uploads files directly to RustFS using short-lived presigned URLs.

Optional observability stack:

```sh
make obs-up
```

Local service ports default to PostgreSQL `5432`, PgBouncer `6432`, Redis `6379`, RustFS S3 API `9000`, RustFS console `9001`, Jaeger UI `16686`, Prometheus `9090`, and Grafana `3001`. Change ports and credentials in `.env` as needed. The passwords in `.env.example` are for local development only; replace them before any shared or deployed use.

Use `make down` to stop the stack. `make reset-volumes` deletes the local database, Redis, object-storage, and observability data.

## Repository map

- `api-core/`, `ai-worker/`, `web/`: the API, AI worker, and browser workspace.
- `infra/`: database bootstrap, PgBouncer-by-environment configuration, and observability configuration.
- `docs/adr/`: architecture decisions.

See [AGENTS.md](AGENTS.md) for the required engineering and security contract and [ADR-000](docs/adr/ADR-000-architecture-and-stack.md) for the stack rationale.

