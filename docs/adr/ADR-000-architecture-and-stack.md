# ADR-000: Architecture and stack

- **Status:** Accepted
- **Date:** 2026-12-19

## Context

Margin provides private review spaces for mentors, students, clients, and providers across subjects. Tenant isolation, private submissions, and repository-scoped retrieval need to be central from the first application migration. Local development should also match the target Oracle Cloud Ampere A1 ARM64 environment while remaining usable on AMD64 workstations.

## Decisions

- Use Spring Boot for the core API and FastAPI for the AI worker. The API owns identity, authorization, persistence, and business transactions; the Python worker owns document processing and model integrations. Their separate boundaries make model and embedding providers replaceable without giving AI code direct database access.
- Use PostgreSQL 18 with pgvector instead of a standalone vector database. Relational records, tenant policy, and vector chunks stay together, so PostgreSQL Row-Level Security and SQL visibility filters can constrain retrieval before context reaches a model.
- Route application traffic through PgBouncer in transaction-pooling mode, while Flyway connects directly to PostgreSQL with a separate migrator role. The runtime role has no `BYPASSRLS` privilege. This keeps pooled runtime connections separate from schema ownership and migration duties.
- Use RustFS as the local S3-compatible object store. It supports local presigned-upload workflows and avoids a dependency on archived MinIO while keeping the application on an S3-compatible API.
- Keep local infrastructure multi-architecture and use the same service boundaries on ARM64 and AMD64. This preserves a practical local-first workflow on Oracle Cloud Ampere A1 without requiring architecture-specific application behavior.

## Consequences

Every tenant-scoped query must run with a transaction-local user identity and database-enforced RLS. AI requests must follow the three-phase connection-release contract in `AGENTS.md`. Object-storage access stays behind S3-compatible endpoints configured through environment variables. Local Compose is infrastructure only; application services will be added in later sections.

