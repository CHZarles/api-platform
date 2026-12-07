# Changelog

## Unreleased

- Document the planned [Issue #3 slice 2](docs/api-platform/ISSUE-3-SLICE-2-DESIGN.md) password reset and forced password change, including V4 data, HTTP contracts, component sequences and acceptance cases. Slice 2 is not implemented.

- Consolidate documentation for implemented features, remove obsolete progress notes, and keep current behavior separate from the slice 2 plan. Check 32 Markdown files, 227 relative links and source anchors, four rendered Mermaid diagrams, three JSON examples and 10 README shell blocks. Correct the delivery record to reflect the merged slice 1 PR.

- Replace the shared invalid-credentials message with “无法登录，请检查用户名、密码或联系管理员” so disabled users receive useful guidance without exposing account status. Keep the HTTP status and error code, and align the HTTP contract and browser assertions. All 74 backend tests and three Chromium tests passed with local PostgreSQL 16; the rebuilt backend response was also verified through the frontend proxy.

- Add Issue #3 slice 1 administrator user listing, disable and re-enable through HTTP and the management webpage. State changes invalidate old sessions; login rechecks the credential version before creating the authenticated session. A shared PostgreSQL transaction lock serializes management writes and rechecks the actor's authority and fixed expiry. The webpage recovers CSRF manually and checks the list after unknown outcomes without repeating writes. Add frontend CI for locked installation, component tests, type checking and production build.
  Verification: 74 backend tests with Testcontainers PostgreSQL 16, including real #2 Cookie migration, controlled concurrency and injected faults; 17 component tests, the frontend build and three Chromium tests against a separate local PostgreSQL 16 database passed. The README HTTP walkthrough and packaged redacted `/docs/` passed local verification. HTTP commit `c16a215` and webpage commit `43220fe` were merged into `master` through [PR #10](https://github.com/CHZarles/api-platform/pull/10) on 2026-12-06. Acceptance and CI evidence are in [Issue #3](https://github.com/CHZarles/api-platform/issues/3). Password reset and role management remain unimplemented; user acceptance is pending.

- Add Issue #2 administrator account creation through HTTP and the console, conditional Argon2id hash upgrades, isolated session-storage fault injection, and test-generated, redacted API documentation packaged in the backend JAR. Account creation distinguishes confirmed rollback from unknown commit outcomes and supports manual page recovery. Verification at delivery: 51 backend tests with real HTTP and Testcontainers PostgreSQL 16, nine component tests, the frontend build and two Chromium tests passed. Missing snippets, failed contract assertions and redaction failures stopped the documentation build as expected; `/docs/` was verified through Spring Boot and Vite. Acceptance and delivery evidence are in [Issue #2](https://github.com/CHZarles/api-platform/issues/2).

Production deployment, HTTPS behavior and real storage-failure recovery have not been verified. Automated storage and commit failures above use fault injection.

## 2026-12-05

- Add the React, TypeScript and Vite login page with identity recovery and logout. Component tests, a production build and a Chromium walkthrough against Spring Boot and PostgreSQL 16 passed. Commands are in [local verification](README.md#本地登录验证); acceptance evidence is in [Issue #2](https://github.com/CHZarles/api-platform/issues/2).

- Make authenticated session Cookies persistent until the original 12-hour deadline. Check the session and deadline before CSRF on protected requests. Reject invalid or incompatible session attributes, preserve the Cookie on temporary session reads and unconfirmed logout deletion, and prevent a failed login save from authenticating the browser. HTTP regression tests with Testcontainers PostgreSQL 16 cover the deadline using a controlled clock and storage failures using injection. Current behavior is defined by the [HTTP contract](docs/api-platform/IDENTITY-HTTP-API.md#错误及处理顺序).

- Verify browser reopening and redeployment locally with Chromium 148, PostgreSQL 16.16 and two separate JVM processes running the same JAR. The original browser profile recovered the same identity and deadline after reopening and redeployment. Changed bootstrap settings preserved the sole original administrator; a fresh browser profile could sign in with the original credentials. The automated restart test separately covers two application instances in one JVM and rejection at the original deadline. See the [redeployment checklist](README.md#浏览器重开与重复部署) and [Issue #2](https://github.com/CHZarles/api-platform/issues/2).

## 2026-12-04

- Add the Spring Boot backend, Maven Wrapper and Flyway V1–V2 migrations. Bootstrap creates the first administrator and its completion marker in one locked transaction; subsequent starts preserve the original account. Login, current identity, CSRF and logout use PostgreSQL-backed sessions, session ID rotation and a fixed 12-hour deadline. The login response waits for session persistence. Bootstrap and real HTTP tests passed with Testcontainers PostgreSQL 16. Current dependency versions are in [Maven configuration](backend/pom.xml), and session wiring is in the [implementation design](docs/api-platform/ISSUE-2-IMPLEMENTATION.md).

## 2026-12-02

- Establish the independent repository with the confirmed [first-release product scope](docs/api-platform/PRODUCT_SCOPE.md), [glossary](docs/api-platform/GLOSSARY.md) and [architecture decisions](docs/api-platform/adr/). These describe the product and deployment plan; they do not indicate implementation or operational verification. The approved specification is tracked in [Issue #1](https://github.com/CHZarles/api-platform/issues/1).
