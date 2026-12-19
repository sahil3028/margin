# ADR-002: Authentication and repository authorization

- **Status:** Accepted
- **Date:** 2026-12-19

## Context

Margin needs stateless API authentication, recoverable browser sessions, and repository-scoped roles. Login responses must not reveal whether an account exists, private grading constraints must stay hidden from submitters, and authorization should be checked both in service code and at the database boundary.

## Decisions

- Hash passwords with Spring Security's Argon2id `defaultsForSpringSecurity_v5_8()` parameters: 16-byte salt, 32-byte output, 16 MiB memory, two iterations, and one lane. Normalize emails by trimming and lowercasing with `Locale.ROOT`. Unknown-email login attempts use a precomputed Argon2id hash and return the same `401` detail as a wrong password.
- Issue 15-minute HS256 JWT access tokens with the configured issuer, UUID `sub`, and normalized `email`. Require a configured UTF-8 secret of at least 32 bytes at startup. The refresh credential is a separate 32-byte cryptographically random value encoded as URL-safe Base64 without padding; only its SHA-256 hex digest is stored.
- Keep refresh credentials in an HttpOnly, `SameSite=Lax` cookie scoped to `/api/v1/auth`. Rotation is atomic within a short transaction. A rotated or revoked token replay revokes every still-active token in its family. Logout revokes the family and clears the cookie. Auth cookie endpoints validate `Origin` against the configured CORS allowlist.
- Run auth and repository queries through `RlsTransactionRunner` with transaction-local user context. A narrowly scoped database setting permits lookup of only the presented refresh-token hash before the transaction switches to that token's user context. `SECURITY DEFINER` lookup functions have a fixed `search_path`; runtime `margin_app` remains non-superuser, `NOBYPASSRLS`, and subject to policies.
- Apply repository RBAC to both endpoint operations and database write policies: owners manage reviewer and submitter memberships and alone delete a repository; reviewers manage submitters and may edit repository details; submitters read repository details and cannot see `constraintsMarkdown`. Repository detail lookups return the same `404` for a missing repository and a non-member.
- Return RFC 7807 `ProblemDetail` responses with validation field errors while keeping SQL errors and stack traces out of client responses. Unexpected server errors are retained in application logs for diagnosis.

## Consequences

JWT and cookie settings must be supplied through environment configuration, and production must use a secret manager backed key plus secure cookies over HTTPS. New auth or repository routes must preserve Origin checks for cookie-authenticated operations, normalize email inputs, and keep service checks consistent with PostgreSQL RLS policies. Integration tests exercise authentication rotation/reuse and role-based repository projections against PostgreSQL 18 with pgvector.
