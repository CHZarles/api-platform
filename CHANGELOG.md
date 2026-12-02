# Changelog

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
