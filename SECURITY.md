# Security Policy

Margin handles private student submissions, mentor review material, user files, and AI-generated context. This document summarizes the main trust boundaries and how to report a suspected vulnerability.

## Threat model and enforced controls

| Threat | Control |
| --- | --- |
| Cross-tenant or cross-role reads and writes | Tenant tables use PostgreSQL `FORCE ROW LEVEL SECURITY`. Runtime connections use `margin_app`, a non-superuser with `NOBYPASSRLS`; each scoped transaction sets its user context locally. |
| A student retrieving mentor-only source material | Retrieval filters visibility in SQL. `STUDENT_SAFE`, `RUBRIC`, and `SOLUTION` are distinct tiers; student RLS cannot return `SOLUTION`, and rubric access additionally depends on the repo's student AI mode. |
| Leaking mentor drafts or triage notes into student threads | `AI_MENTOR_DRAFT` visibility is enforced by database policies. Batched review/triage data lives in `thread_ai_reviews` and is reviewer-only. |
| Stolen passwords or replayed refresh tokens | Passwords use Argon2id; access JWTs are short-lived; refresh values are opaque, stored only as SHA-256 hashes, rotated, and revoked by family on reuse detection. Cookies are `HttpOnly`, `SameSite=Lax`, and `Secure` in production. |
| Malicious or mislabeled uploads and image metadata leakage | Browser uploads use short-lived presigned RustFS URLs. The API enforces size limits, verifies magic bytes and SHA-256, rejects malformed content, and re-encodes supported JPEG/PNG images to strip EXIF/GPS metadata. |
| AI abuse or worker outages | Internal worker calls require a shared service secret; AI routes are rate limited atomically in Redis and wrapped by a Resilience4j circuit breaker. Core thread and upload functions remain available if the worker is down. |
| Secret leaks or vulnerable dependencies | GitHub Actions run Gitleaks, Semgrep Java/Python/TypeScript and security-audit rules, and Trivy filesystem vulnerability/misconfiguration scans. `.env` files and local runtime data are ignored by Git and Docker build contexts. |
| Connection starvation during slow model responses | API and worker release all Postgres connections before external network work or streaming, then use a separate short transaction only when persistence is needed. |

These controls reduce risk but do not eliminate vulnerabilities in application code, dependencies, cloud configuration, or operator practices. Keep production credentials out of source control, restrict VM ingress to the documented web ports, patch images regularly, and back up database and object-storage volumes separately.

## Reporting a vulnerability

Please do not disclose suspected vulnerabilities in public issues or discussions. Use GitHub's **Private vulnerability reporting** for this repository when available. Include the affected component or version, security impact, and concise reproduction steps. Do not include real user data, access tokens, or production secrets in a report.

If private vulnerability reporting is unavailable, contact the repository maintainer privately through the contact method listed on the GitHub profile. Allow time for acknowledgement and coordinated remediation before sharing details publicly.
