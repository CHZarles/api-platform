# Changelog

## 2026-12-03

- Confirmed the user table field and constraint scope. Fixed the identity domain model's Mermaid class labels by quoting Chinese aliases; a subagent reproduced the original parse failure and verified the corrected diagram with Mermaid 11.17.2 and jsdom in a temporary directory. `git diff --check` passed; GitHub visual rendering and database behavior remain unverified.
- Added the pending user table data dictionary, named constraints, indexes, concept-to-storage mapping, transaction behavior and verification plan in a dedicated identity database design document. The physical design remains under review and untested.
- Documented the confirmed internal identity domain model in a dedicated Markdown document with a Mermaid conceptual diagram, lifecycle tables and invariants; linked it from the implementation design and added the user term to the glossary. Physical schema review and runtime verification remain pending.
- Preserved the prior Issue #2 design as an immutable commit link and added a design progression baseline, retaining confirmed decisions while scheduling domain, schema/transaction and interface consistency review before implementation approval.
- Added a pending Issue #2 entity and table design draft, covering user, bootstrap state and framework-managed sessions, proposed fields and relationships, and transaction boundaries. Model review now precedes remaining HTTP-contract decisions; application verification remains pending.
- Added the Issue #2 implementation design with confirmed user-visible behavior, existing ADR references, technical decisions awaiting discussion, delivery stop points, and planned HTTP/browser/database verification.
- Recorded the confirmed startup initialization, standard JPA pessimistic lock, automatic local startup migration, string-based user-role, and BIGINT/IDENTITY user identifier choices, including rollback and concurrent-start behavior.
- Recorded the preference for portable persistence capabilities.
- Recorded the confirmed username length and character rules and form-encoded login choice after GPT-6.2 design review, including raw username validation before framework trimming and planned session/CSRF verification. Framework behavior was reviewed against Spring Security 7.0.0 source; application verification remains pending.
- Recorded the confirmed shared 401 response for unknown usernames and incorrect passwords, persistent login cookies bounded by the fixed 12-hour deadline, and simultaneous independent sessions for the same account.
- Recorded the confirmed 409 response for duplicate usernames, preserving the existing account credentials and role and using a unique constraint to handle concurrent creation.
- Recorded the confirmed persistence of authentication and absolute expiry timestamps in each server-side session, and the confirmed 12-hour idle timeout alongside the fixed deadline.
- Recorded the confirmed dedicated CSRF token endpoint, in-memory frontend token handling, request-header submission, and token refresh after login and logout.
- Recorded the confirmed CSRF failure recovery flow, preserving in-memory form input and requiring manual resubmission after token refresh, with expired sessions following the 401 login flow.
- Recorded the confirmed initial Argon2id parameters of 19 MiB memory, two iterations, parallelism one, a 16-byte random salt, and a 32-byte hash, with local performance measurement still pending.
- Recorded the confirmed on-success password hash upgrade policy, with conditional updates to preserve concurrent credential changes and regression verification pending.
- Recorded the confirmed minimal session identity containing user ID, username and role, alongside the previously confirmed timestamps. Passwords, password hashes and full JPA entities are excluded from persisted authenticated session identity; implementation verification remains pending.
- Recorded the confirmed default Java session serialization choice, with incompatible session data requiring login again and recovery behavior still to be implemented and verified.
- Recorded the confirmed login/current-user success contract, string user IDs, UTC expiry timestamps, no-store responses, and frontend identity restoration flow.
- Recorded the confirmed 401 categories for detectable expired sessions and unavailable authentication, with frontend messages based on recoverable session information.
- Verification is limited to documentation review and `git diff --check`. Application implementation and service acceptance remain pending.
- Published documentation is tracked on branch `issue-2-internal-login`; the original issue links to the design. Commit and publication are verifiable through the branch history. No application deployment was performed.

## 2026-12-02

- Corrected outdated follow-up sections in ADRs 0004, 0006, and 0007 to reflect the confirmed GitHub Actions CI, Flyway migration, and daily same-host backup decisions; left implementation and deployment details open where they remain undecided.
- Verification: reviewed the wording against ADRs 0005, 0008, and 0019; `git diff --check` passed. No tests or service acceptance were run; documentation-only change.
- Changes are not committed or deployed; no remote documents or issues were changed.

## 2026-12-02

- Migrated the confirmed API platform product scope, glossary, and three architecture decision records from the `developer-center` workspace into this independent repository.
- Added a repository README linking the product documents and approved first-release specification.
- Verification: compared migrated documents byte-for-byte with their source copies; `git diff --check` passed.
- No automated tests or service acceptance were run; this migration contains documentation only.
- Changes are not committed or deployed. No implementation exists in this repository yet.

## 2026-12-02

- Confirmed first-release delivery includes a web interface for login, administration, and API catalog browsing; API execution remains HTTP-based.
- Set the initial password policy to a 12-character minimum without character-class requirements or scheduled rotation. Sessions expire 12 hours after login. Password reset forces a password change at next login and revokes existing sessions; disabling a user also revokes all sessions.
- Verification: documentation review only; no tests or service acceptance were run.
- Documentation changes are not committed or deployed.

## 2026-12-02

- Confirmed the call-record boundary: authenticated requests associated with an API are recorded, including validation and upstream failures; invalid or revoked keys are excluded from ordinary call records, with security auditing still undecided.
- Confirmed deployment-configured platform concurrency protection returns HTTP 503 without forwarding excess requests and recovers automatically as load falls. The limit value and performance acceptance thresholds remain undecided.
- Verification: documentation review only; no tests or service acceptance were run.
- Documentation changes are not committed or deployed.

## 2026-12-02

- Confirmed API publishing checks, stable platform call addresses across republishing, archive-only-from-unlisted lifecycle, `{parameter}` path templates, name-preserving query/body forwarding, and no field conversion.
- Confirmed no-auth or Bearer Token upstream authentication, protected token injection, 30-second default timeout with a 1–120 second administrator range, no automatic retries, and explicit errors for non-JSON upstream responses.
- Confirmed the platform will not restrict configured HTTP/HTTPS targets; reachable localhost, internal, and cloud-metadata targets remain allowed, with risk owned by the configuring administrator.
- Verification: documentation review only; no tests or service acceptance were run.
- Documentation changes are not committed or deployed.

## 2026-12-02

- Synchronized confirmed decisions and remaining questions in GitHub specification issue #1; corrected the local scope document's specification status and left administrator API calling as undecided.
- Verification: compared the published issue with the prepared text; only trailing blank lines differed. `git diff --check` passed. No tests or service acceptance were run.
- GitHub issue is updated. Local documentation changes are not committed or deployed; no application deployment was performed.

## 2026-12-02

- Recorded the confirmed web architecture: React, TypeScript, Vite, and shadcn/ui for a separately built static frontend; Java HTTP API backend; no Next.js SSR in the first release.
- Verification: documentation review only; no tests or service acceptance were run.
- Documentation changes are not committed or deployed; no application deployment was performed.

## 2026-12-02

- Recorded that off-host backup is currently unavailable and is not a prerequisite for the first release, along with its recovery limitation and the remaining backup decisions.
- Verification: documentation review only; no backup or restore test was performed.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded environment-variable configuration with external protected production files and GitHub Secrets for CI; secrets are excluded from repositories, images, frontend assets, logs and ordinary errors.
- Verification: documentation review and `git diff --check` passed; no secret-management or deployment workflow was run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded GitHub Actions as the first-release CI mechanism for backend and frontend checks; production deployment remains manual and is not triggered by CI.
- Verification: documentation review and `git diff --check` passed; no CI workflow or application build was run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded the testing stack: JUnit 5, Spring Boot Test and Testcontainers for the backend; Vitest and React Testing Library for the frontend; Playwright for selected browser flows; simulated upstreams for proxy behavior.
- Verification: documentation review and `git diff --check` passed; no application, browser or container tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded structured Spring Boot application logs with request IDs, stable external error responses, and explicit exclusion of credentials and full request/response bodies; application logs remain separate from call records.
- Verification: documentation review and `git diff --check` passed; no application or log pipeline tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded same-origin browser access for frontend and backend, with `/api` proxied to Spring Boot and Vite proxying the same path during local development.
- Verification: documentation review and `git diff --check` passed; no frontend or backend server was run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded npm as the frontend dependency manager and `package-lock.json` as the reproducible dependency lockfile.
- Verification: documentation review and `git diff --check` passed; no frontend install, build or tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded Docker Compose as the first-release single-host deployment approach; persistent PostgreSQL data uses a dedicated volume, while public Nginx/TLS integration remains for deployment design.
- Verification: documentation review and `git diff --check` passed; no container image was built or deployed.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded a single Git repository for frontend, backend, platform documentation and deployment configuration, while keeping frontend and backend builds independent.
- Verification: documentation review and `git diff --check` passed; no application build or tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded Spring Data JPA with Spring Boot-managed Hibernate for PostgreSQL access; Flyway remains the only schema migration mechanism and Hibernate schema auto-update is disabled.
- Verification: documentation review and `git diff --check` passed; no application build or database tests were run.
- Documentation changes are not committed or deployed; no database or server configuration was changed.

## 2026-12-02

- Recorded Argon2id password hashing with per-password salt and stored algorithm parameters; plaintext passwords are never persisted.
- Verification: documentation review and `git diff --check` passed; no application or password-hashing tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded API Key generation with cryptographically secure randomness, one-time full-value display, prefix/identifier plus digest storage, and per-key revocation.
- Verification: documentation review and `git diff --check` passed; no application or security tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded Spring Security server-side sessions in PostgreSQL for browser login, with a 12-hour expiry, immediate revocation on account disable/password reset, secure cookies and CSRF protection.
- Verification: documentation review only; no application build, security tests or service acceptance were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded Flyway with versioned SQL scripts as the database schema migration approach across local, test and production environments.
- Verification: documentation review and `git diff --check` passed; no application build or database migration was run.
- Documentation changes are not committed or deployed; no database or server configuration was changed.

## 2026-12-02

- Recorded Maven as the Java build and dependency-management tool, with Maven Wrapper to align local and CI versions.
- Verification: documentation review and `git diff --check` passed; no application build or tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Deferred the recovery-time target to deployment planning; it is not a prerequisite for current product and implementation work.
- Verification: documentation review only; no backup or restore test was performed.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded PostgreSQL as the database product for local development, tests and production. This does not authorize sharing the existing production PostgreSQL instance; isolation and operational details remain undecided.
- Verification: documentation review and `git diff --check` passed; no application tests, database backup or restore tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded the decision to use periodic same-host database backups and verify restoration for the first release; backup frequency, retention and verification arrangements remain undecided.
- Verification: documentation review only; no backup or restore test was performed.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded the production isolation direction: a dedicated PostgreSQL container, data volume and account, with no database port exposed to the internet. The existing PostgreSQL instance remains separate.
- Verification: documentation review only; no deployment, connectivity check, backup or restore test was performed.
- Documentation changes are not committed or deployed; no server configuration was changed. Shared-host failures remain a limitation.

## 2026-12-02

- Recorded Spring Boot as the Java backend framework for the HTTP API, authentication, permissions and database access.
- Verification: documentation review only; no application build or tests were run.
- Documentation changes are not committed or deployed; no server configuration was changed.

## 2026-12-02

- Recorded the accepted maximum data-loss window of 24 hours and daily same-host backups as the corresponding first-release plan. Recovery time target remains undecided.
- Verification: documentation review only; no backup or restore test was performed.
- Documentation changes are not committed or deployed; no server configuration was changed.
