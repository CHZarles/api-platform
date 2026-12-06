# Changelog

## Unreleased

- Add the Issue #3 slice 1 account-management webpage. Administrators can read and refresh the user list, disable other users and re-enable them; their own disable control is unavailable. The page reuses the existing session and CSRF recovery, requires a manual resubmission after token refresh, and reads current state after an unknown outcome without repeating the write. Failed outcome checks keep further writes disabled until a successful list read. Add the minimal frontend GitHub Actions workflow required by ADR-0019: locked npm install, component tests, type checking and production build. No new dependencies or password and role-management features are included.

- Verify the webpage after a locked npm install with 17 component tests and a production build, including all nine existing tests. The first management test failed on the HTTP-only baseline and passed after implementation. Three Chromium tests passed against the existing backend JAR and a fresh local PostgreSQL 16 database: existing login and account-creation flows, plus administrator status changes with independent visited and dormant user sessions and fresh login. Desktop and 390-pixel screenshots were captured locally; temporary services were stopped. All 177 relative document links and `git diff --check` passed. The HTTP baseline `c16a215` passed all 74 backend tests in GitHub Actions `clean verify`. Commit, push and final CI evidence are recorded in [Issue #3](https://github.com/CHZarles/api-platform/issues/3). User acceptance and production deployment remain pending.

- Prepare the reviewed Issue #3 slice 1 HTTP implementation and documentation for delivery on `issue-3-account-management`. The existing local verification is recorded below; commit, push and GitHub Actions results are tracked in [Issue #3](https://github.com/CHZarles/api-platform/issues/3). The account-management webpage and its end-to-end acceptance follow this HTTP baseline. No production deployment is included.

- Align the Issue #3 slice 1 documents with the implementation. Update the shared login sequence and account-creation authority checks, document the current session fields and V3 constraint, link acceptance scenarios to their test methods, and add a runnable HTTP walkthrough. Keep future password and role behavior separate from the status-management scope, and keep delivery evidence in Issue #3. Verification for this documentation update: 167 relative links and source anchors passed; all three Mermaid diagrams rendered in headless Chromium; the four README shell blocks passed syntax checking and ran against the existing backend JAR with a fresh local PostgreSQL 16 container. The walkthrough verified listing, disable, rejection of an old session, re-enable, rejection of a second session left unused during disable, and fresh login. The packaged `/docs/` returned the account-management reference with redacted placeholders. No application code or API template changed, and no backend or frontend test suite was rerun. At that point, changes were local, uncommitted and unpushed; account-management browser acceptance, user acceptance and production deployment were pending. Current delivery status is recorded in Issue #3.

- Implement the first HTTP delivery of Issue #3: administrator user listing, disable and re-enable through `PUT /api/admin/users/{id}/enabled`, and rejection of all target sessions after an actual state change. A PostgreSQL transaction lock serializes management writes, rechecks the actor's authority and fixed expiry, and protects existing account creation. Login rechecks the credential version before the successful authentication path can persist a new identity. Confirmed rollback and uncertain commit results have separate responses; user listing provides the recovery check. No account-management UI, password reset, or role-management feature is included.

- Verify the delivery with 74 backend tests on local Testcontainers PostgreSQL 16: 22 account-status HTTP cases, a real #2 application-to-current-application cookie migration test, and all 51 existing tests. The first new HTTP test failed on the baseline and passed after implementation. Tests control login and management interleavings, observe real database lock waits, cover duplicate concurrent state requests, and simulate storage and commit faults. `./mvnw clean verify` passed 72 tests before the review additions; the final `./mvnw verify` passed all 74 and built four redacted API examples. Removing a required example response caused API document conversion to fail; restoring it allowed conversion to pass. The existing frontend's nine component tests and production build passed. Two Chromium tests against the 72-test JAR and a separate local PostgreSQL 16 database passed, and `/docs/` returned the account-management reference. At that point, production deployment and account-management browser acceptance were pending, and changes were local, uncommitted and unpushed. Issue #3 holds current delivery progress.

- Add account creation to the administrator console for Issue #2. The form shows field errors and lets the administrator retry manually after a CSRF refresh or an uncertain result. The frontend build and nine component tests passed. Two Chromium tests against Spring Boot and an isolated PostgreSQL 16 database verified administrator session recovery and sign-out, and account creation followed by sign-in in a separate browser context. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for acceptance and delivery status.

- Add administrator account creation through `POST /api/admin/users`. JPA persists the account in a transaction. Concurrent requests for one username return one `201` and one `409`. The endpoint distinguishes a transaction that cannot start from a commit whose outcome cannot be confirmed. Real HTTP tests with Testcontainers PostgreSQL 16 cover independent sign-in, session and role checks, input validation, and simulated transaction failures. `./mvnw --batch-mode clean verify` passed 51 backend tests and built the packaged API reference with six redacted account creation examples. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for acceptance, commit, and deployment status.

- Stabilize the session storage fault tests by installing a test-only fault injector at application startup. A marked HTTP request triggers its selected repository fault once. This prevents overlapping requests from interfering with Mockito configuration and preserves the assertions for `503`, cookie handling, and recovery. The seven fault cases passed in a focused run. All 43 backend tests and the REST Docs build passed locally with Testcontainers PostgreSQL 16, both with the default environment and with `SESSION_COOKIE_SECURE=true`. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for CI and deployment status.

- Generate the first-step authentication reference with Spring REST Docs and Asciidoctor. Six verified HTTP exchanges produce twelve redacted snippets and versioned HTML packaged in the backend JAR. Verified all 43 backend tests, the frontend build and four component tests, and local access through Spring Boot and Vite at `/docs/`. Confirmed that missing snippets, a failed contract assertion, and a redaction failure stop the build. The GitHub Actions backend job uses the same Maven Wrapper command. See [build instructions](README.md#文档构建) and [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for commit and deployment status.

- Upgrade outdated Argon2id password hashes after verifying the password and before creating an authenticated session. A conditional update protects concurrent changes. If the credential re-read fails after a conflict, login returns `503 CREDENTIAL_READ_FAILED`. A failed write returns `503 CREDENTIAL_UPDATE_FAILED` and logs the request ID without credential data. All 43 backend tests passed with Testcontainers PostgreSQL 16. On local HTTP with Java 21 and PostgreSQL 16, login took 17.4 ms median and 19.0 ms p95 with a current hash, and 20.4 ms median and 21.6 ms p95 when upgrading an old hash. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for verification and commit status.

## 2026-12-05

- Verified Issue #2 browser reopening and redeployment locally with Chromium 148, PostgreSQL 16.16, and two separate JVM processes running the same Spring Boot JAR. The original browser profile recovered the same identity and deadline after reopening and after redeployment. Changed bootstrap settings left only the original administrator in the database, and a fresh browser profile could sign in with the original credentials. See [the local redeployment checklist](README.md#浏览器重开与重复部署) and [Issue #2](https://github.com/CHZarles/api-platform/issues/2). Production HTTPS remains unverified.

- Added browser login, identity recovery, and logout for Issue #2 using React, TypeScript, Vite, and locally adapted shadcn/ui controls. The frontend build, four component tests, and one Chromium test against Spring Boot and a freshly initialized PostgreSQL 16 database passed. See [local verification](README.md#本地登录验证) for the commands and [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for acceptance evidence and commit status.

- Added an HTTP regression test for session recovery after an application restart. Two Spring Boot instances start in sequence in the same JVM and share a Testcontainers PostgreSQL 16 database. The original cookie restores the same identity and deadline one millisecond before expiry and is rejected at the original deadline. All 36 backend tests passed with `SESSION_COOKIE_SECURE=true` in the test environment. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for the test commands, commit status, and remaining browser and separate-process acceptance work.

- Handle unconfirmed session deletion during logout according to the [HTTP contract](docs/api-platform/IDENTITY-HTTP-API.md#错误及处理顺序). HTTP regression tests with Testcontainers PostgreSQL 16 simulate a failed delete and a lost confirmation after a successful delete. The suite verifies retries, isolation between sessions, and the existing session read failure response. All 35 backend tests passed with `SESSION_COOKIE_SECURE=true` in the test environment. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for acceptance evidence, commit status, and restart recovery. No deployment was performed.

- Invalidate the affected session when Spring Session cannot deserialize its authentication data. The response follows the [HTTP contract](docs/api-platform/IDENTITY-HTTP-API.md#错误及处理顺序). A real HTTP regression test with Testcontainers PostgreSQL 16 verifies that the old cookie stays invalid, a separate session still works, and the user can sign in again. All 33 backend tests passed, including the temporary database read failure cases. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for the commit and remaining acceptance work. No deployment was performed.

- Handled temporary session read failures for current-identity and logout requests. Both return `503 SESSION_READ_FAILED` and preserve the original cookie. WARN logs record the response request ID and exception type. Regression tests verify that the original cookie restores the same identity and deadline after a simulated failure. They also verify that a missing or incorrectly typed `expiresAt` causes the original session to be deleted and its cookie cleared. The HTTP tests pin the local cookie setting. All 32 backend tests passed with Testcontainers PostgreSQL 16 and `SESSION_COOKIE_SECURE=true` in the test environment. Incompatible serialized sessions and logout revocation failures remain pending. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for acceptance evidence and branch status. No deployment was performed.

- Implemented persistent session cookies for Issue #2. See the [HTTP contract](docs/api-platform/IDENTITY-HTTP-API.md#第一步登录读取身份退出) for cookie behavior and the [implementation design](docs/api-platform/ISSUE-2-IMPLEMENTATION.md#已确认的实现选择) for the TLS proxy setting. The backend suite passed 26 tests for the implementation, including local HTTP with Testcontainers PostgreSQL 16 and simulated servlet requests for `Secure`. Review found that `SESSION_COOKIE_SECURE=true` in the caller's environment can affect the local HTTP tests. Test isolation is pending. See [Issue #2](https://github.com/CHZarles/api-platform/issues/2) for the commit and branch status. Browser behavior, deployed TLS, and restart recovery remain unverified.

- Check the authenticated session and its fixed deadline before CSRF validation on identity and logout requests. Anonymous logout returns `401 AUTHENTICATION_REQUIRED`. At the deadline, logout returns `401 SESSION_EXPIRED` with or without a CSRF token. An active session still needs a valid token to log out. Verified with `cd backend && ./mvnw -q clean test` (24 passed), a real HTTP port, Testcontainers PostgreSQL 16, and a controlled clock. Committed locally, with no push or deployment. Persistent cookies, session storage failure handling, restart recovery, and browser acceptance remain pending at this point.

- Aligned the Issue #2 identity documents with slice 2. Linked the database design to the Flyway migrations, documented the authentication package layout and save behavior, and consolidated pending implementation work under the implementation design. Issue #2 remains the source of acceptance status. Checked 98 repository-relative links and anchors, parsed two JSON example blocks, and rendered both Mermaid diagrams in headless Chrome. Documentation changes are local. No application tests or deployment were run for this update.

- Finalized Issue #2 slice 2 for local commit. Split authentication and session code from HTTP handlers in `auth.web` and documented the methods in Chinese. Fixed username validation for non-breaking spaces, preserved the full 12-hour session deadline, and discarded the request's session after a failed login save so response processing cannot retry the write and authenticate the browser.
- Verification: `cd backend && ./mvnw -q clean test` passed 22 tests. The HTTP integration tests used a real application port and Testcontainers PostgreSQL 16. A controlled clock verified `/api/auth/me` one millisecond before expiry and at expiry. A simulated session write failure verified `503 SESSION_SAVE_FAILED` and unauthenticated requests after storage recovered. `git diff --check` passed.
- Status: local slice 2 commit on `issue-2-internal-login`, pending push. Remaining work includes browser acceptance, restart verification, applying the fixed deadline before protected writes, the persistent cookie and production `Secure` configuration, conditional hash upgrade, session recovery errors, and REST Docs. No deployment or user acceptance was performed.

## 2026-12-04

- Implemented Issue #2 slice 2: login, current-identity and logout endpoints with a fixed 12-hour session. Added a `V2` Flyway migration creating `SPRING_SESSION` and `SPRING_SESSION_ATTRIBUTES`, enabled JDBC session storage via `@EnableJdbcHttpSession` with a 12-hour idle limit, and on successful login the session ID is rotated and a lightweight `SessionPrincipal` (only user ID, username and role) plus `authenticatedAt`/`expiresAt` are written, returning `200` only after the session is saved. Implemented `GET /api/auth/csrf`, `POST /api/auth/login`, `GET /api/auth/me` and `POST /api/auth/logout` with shared `X-Request-ID` and `Cache-Control: no-store` headers, and mapped stable error codes including `INVALID_CREDENTIALS`, `VALIDATION_FAILED`, `CSRF_TOKEN_INVALID`, `CSRF_TOKEN_UNAVAILABLE`, `INVALID_REQUEST`, `UNSUPPORTED_MEDIA_TYPE`, `AUTHENTICATION_REQUIRED`, `SESSION_EXPIRED`, `SESSION_SAVE_FAILED` and `CREDENTIAL_READ_FAILED`. Verification: `AuthApiTests` (14 tests against Testcontainers PostgreSQL 16 with a replaceable clock), `AuthFailureHandlerTests` (4 unit tests) and `BootstrapInitializationTests` (2 tests) all pass; `xmllint`, `./mvnw validate` and `git diff --check` pass. Not done: conditional hash upgrade, REST Docs generation, production cookie `Secure` flag, and browser or real-service acceptance. Local changes only; not committed, pushed or deployed.

- Implemented the first Issue #2 slice: Flyway migration creating `platform_user` and `bootstrap_state`, JPA entities, the Argon2id password encoder, and an idempotent bootstrap service that creates the first administrator under a `PESSIMISTIC_WRITE` lock and marks bootstrap complete. Added `spring-boot-starter-flyway` after finding Boot 4.0 no longer ships Flyway auto-configuration in `spring-boot-autoconfigure`. Verification: `BootstrapInitializationTests` passed against Testcontainers PostgreSQL 16 (2 tests, 0 failures) — first boot creates exactly one `ADMIN` with a verifiable credential and marks `bootstrap_state` completed; re-running initialization keeps one admin and the original hash. No HTTP, browser or deployment verification was run. Local changes only; not pushed or deployed.

- Expanded the README delivery workflow with the design deliverables required by each touched layer: domain model or class diagram, database design, HTTP contract, sequence diagram, and ADR. Added an implementation-type table to the Issue #2 design so transport and session types keep their Java field types without a second class diagram. Verification: `git diff --check` and the 88 relative-link check passed; no application tests or deployment were run. Local documentation commit on `issue-2-internal-login`; not pushed or deployed.

- Pinned the backend dependency matrix for Issue #2 and added the Maven Wrapper: Spring Boot 4.0.10, Spring Security 7.0.9, Spring Session JDBC 4.0.6, Flyway 11.14.1, Bouncy Castle 1.87, PostgreSQL 42.7.14, Testcontainers 2.0.5, Spring REST Docs 4.0.3, Java 21, Maven 3.9.16. Replaced the removed Spring REST Docs Rest Assured module with MockMvc and switched Testcontainers to its 2.x artifacts. Verification: `xmllint --noout backend/pom.xml`, `./mvnw -q validate` and `./mvnw dependency:resolve` passed; no application code, tests or service acceptance were run. Local changes only; not pushed or deployed.

- Reorganized the identity documentation around single-owner boundaries. Added explicit document ownership and maintenance rules to the README, reduced the Issue #2 implementation design from 404 to 111 lines, removed the duplicate implementation class diagram and repeated decision prose, moved initialization transactions to the database design, and corrected authoritative links across the identity model, HTTP contract and ADRs. Verification: 83 relative links across 30 Markdown files passed the file/anchor check; both Mermaid diagrams parsed with Mermaid 11.17.2; `git diff --check` passed. No application tests, service acceptance or deployment were run. Local documentation commit on `issue-2-internal-login`; not pushed or deployed.

- Added the initial Spring Boot backend build configuration for Issue #2, including the Java 21 runtime, Spring Security, JPA and JDBC sessions, Flyway/PostgreSQL, Argon2 support, Testcontainers and Spring REST Docs dependencies. Maven Wrapper and application source remain pending. Verification: `xmllint --noout backend/pom.xml` and `mvn -q -f backend/pom.xml validate` passed; no application build, tests, service acceptance or database verification was run. Local commit only; not deployed.

- Specified shared HTTP response assertions, coverage checks for rendered API examples, and session recovery across an application restart with the original expiry. Runtime and documentation build verification are pending.

- Strengthened acceptance cases for administrator credentials across redeployments and per-session logout. Specified rejection of duplicate account creation fields before binding. Runtime verification is pending.

- Clarified when implementation may start, when acceptance evidence needs updating, and when Spring REST Docs examples must be redacted.

- Added the administrator login UML class diagram, showing credential, session and HTTP response fields and their ownership.

- Specified how login handles a temporary account lookup failure and how protected requests handle a missing or invalid session deadline. Added HTTP acceptance cases for both. Runtime verification is pending.

- Added a detailed design step to the delivery workflow and documented the administrator login responsibilities and UML sequence diagram. Application acceptance is pending.

- Defined separate [account creation errors](docs/api-platform/IDENTITY-HTTP-API.md#错误及处理顺序) for a confirmed rollback and an unknown commit outcome. Added HTTP, browser and database acceptance cases for both. Runtime verification is pending.

- Clarified account creation after a lost response and session-read failures before protected writes. Added acceptance cases for explicit retries and database state. Runtime verification is pending.

- Specified session read and logout failures, CSRF recovery after successful login, and account creation with non-object JSON. Added corresponding acceptance cases. Runtime verification is pending.

- Documented error messages, field corrections and CSRF recovery for the identity endpoints. Added acceptance cases for missing login passwords and combined input errors. The confirmed credential upgrade write failure returns `503 CREDENTIAL_UPDATE_FAILED` and leaves a fresh session unauthenticated. Runtime verification is pending.

- Clarified [username validation](docs/api-platform/IDENTITY-HTTP-API.md#用户名校验) for login and account creation, including Unicode whitespace and the distinction between malformed names and invalid credentials. Added HTTP and browser acceptance cases. Runtime verification is pending.

## 2026-12-03

- Finalized the five [identity HTTP endpoints](docs/api-platform/IDENTITY-HTTP-API.md), including CSRF fields, request IDs, logout and stable error codes. Review clarified the `/api` cookie path, fixed cookie expiry, login state after a session write failure, and the page shown when a session disappears. HTTP and browser acceptance are pending implementation.

- Added the [Issue #2 design](docs/api-platform/ISSUE-2-IMPLEMENTATION.md), covering startup initialization, authentication, password handling, session expiry, CSRF, HTTP responses and the two local acceptance steps. The overall design is approved. Implementation awaits the user’s start instruction. Step one ends with a local handoff for the user to verify administrator login before step two begins.
- Confirmed the [identity domain model](docs/api-platform/IDENTITY-DOMAIN-MODEL.md) and the [user table](docs/api-platform/IDENTITY-DATABASE-DESIGN.md). The bootstrap record and Spring Session JDBC table mapping are approved. The accepted [error contract](docs/api-platform/adr/0017-structured-logging-errors.md) covers field validation and request-level failures. Earlier discussions are preserved in the [design snapshot](https://github.com/CHZarles/api-platform/blob/d89ced281b92433c469f0ef0cab8bbbfa15a8595/docs/api-platform/ISSUE-2-IMPLEMENTATION.md) and [Issue #2](https://github.com/CHZarles/api-platform/issues/2).
- Verified the corrected class diagram with Mermaid 11.17.2 and jsdom after reproducing the Chinese label parse error. The login design review checked Spring Security 7.0.0 source. GitHub visual rendering, application tests, database verification and deployment are pending.
- Added a [document map and maintenance conventions](README.md), consolidated duplicate schema descriptions and corrected stale review status. Checked repository-relative document links and whitespace. Documentation is tracked on `issue-2-internal-login`.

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
