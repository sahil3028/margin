# ADR-001: Schema and RLS isolation

- **Status:** Accepted
- **Date:** 2026-12-19

## Context

Margin stores private mentor/student threads and repository resources with three visibility tiers. Queries must remain tenant-isolated even when a service query omits an explicit tenant predicate, and student-facing retrieval must keep solution material out of the context before any LLM request.

## Decisions

- Use two application PostgreSQL roles. Flyway runs directly against PostgreSQL as `margin_migrator`, which owns the migrated schema objects. Runtime JDBC uses `margin_app` through PgBouncer transaction pooling; the role is `NOSUPERUSER NOBYPASSRLS` and receives only the data privileges and default grants it needs.
- Set `app.current_user_id` with transaction-local `set_config(..., true)` within a transaction. `RlsTransactionRunner` scopes this setting to one database action; anonymous work clears the setting and fails closed.
- Enable and force RLS on thread, message, attachment, document, and chunk data. Membership and repository helpers use fixed-search-path `SECURITY DEFINER` functions to avoid policy recursion. Student chunk visibility is enforced in PostgreSQL: `STUDENT_SAFE` is visible to members, `RUBRIC` is available only in an allowed student RAG context, and `SOLUTION` is reviewer-only.
- Enable RLS on repository and membership lookup tables, while leaving `FORCE ROW LEVEL SECURITY` off those two tables so the migrator-owned `SECURITY DEFINER` lookup functions can read them without recursively reapplying their policies. Runtime `margin_app` is not the owner and remains subject to those policies.
- Store embeddings as `halfvec(384)` with an HNSW cosine index and generated English `tsvector` with a GIN index. Hybrid retrieval can rank vector and text matches while the chunk RLS policy filters inaccessible visibility tiers.
- Set PostgreSQL JDBC `prepareThreshold=0` on the runtime URL to avoid named prepared-statement reuse across PgBouncer transaction-pooled server connections.
- Verify the policies against the same PostgreSQL 18 + pgvector 1.0.0 image used locally, with Flyway and runtime traffic connecting under their separate production roles.

## Consequences

Every tenant database operation must run through the RLS context runner or an equivalent transaction boundary. The application must bind the authenticated user identity server-side and never accept the RLS setting from request input. Any schema change that adds tenant data must include grants, RLS policies, and isolation coverage.

