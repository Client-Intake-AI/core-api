# core-api

Backend (API + background worker) for the **[P0] Client Intake Portal**: prospective clients submit an intake form; a law firm reviews it, runs a conflict check, and generates an AI-assisted draft Ontario Statement of Claim (Form 14A) for Personal Injury matters. A lawyer authorizes and certifies every step. The AI never signs or files.

- Design (source of truth): [P0] Low Level Design Overview — https://linear.app/prince-minhas/document/p0-low-level-design-overview-bad9d0acf55d
- Requirements + prototype code (`IntakePortalAndClaimDrafter.jsx`): https://linear.app/prince-minhas/document/client-intake-portal-requirements-bf9511462ee6
- PI intake question set: https://linear.app/prince-minhas/document/client-intakepleadings-generator-810e091a4496
- Work items: Linear project "[P0] Client Intake Portal", milestone **M1 (backend)**, issues PRI-7 to PRI-32
- Frontend: `core-web-app` (Next.js on Vercel, functions in Montréal) calls this API from the browser; client data goes straight to core-api, never through Vercel server code (PRI-33)

## Stack

Kotlin · JDK 25 · Micronaut · Gradle (Kotlin DSL) · REST/JSON · Postgres · Liquibase (SQL changesets) · jOOQ · Apache POI (DOCX) · JUnit 5 / Kotest · Testcontainers · Docker (plain JVM) · DigitalOcean App Platform (Canadian region).

No gRPC to the browser. No GraalVM native image for P0.

JDK 25 is required: the Micronaut 5 Gradle plugin won't run on older JDKs. Local builds, CI, and the Docker base image (`eclipse-temurin:25-jre`) all use it.

**Auth:** Firebase Authentication. The browser signs in with the Firebase JS SDK and sends the ID token as `Authorization: Bearer <token>`. core-api verifies it with the Firebase Admin SDK and maps the `uid` to a local `app_user` row. Firm, role, and LSO number live in core-api's database, not in Firebase claims. See "Auth" below.

## Commands

- Build + lint + tests + OpenAPI: `./gradlew build`
- Tests only: `./gradlew test`
- Run API locally: `docker compose up -d && set -a && . ./.env && set +a && ./gradlew run` (first time: `cp .env.example .env`)
- Run worker locally (needs the `clamav` service from compose, which takes about a minute to load signatures): `docker compose up -d && set -a && . ./.env && set +a && ./gradlew runWorker` (first time: `cp .env.example .env`)
- Apply migrations locally: `docker compose up -d && set -a && . ./.env && set +a && ./gradlew migrate`
- Seed the P0 firm (idempotent, run after migrate): `./gradlew seed --args="<firm name>"` (same env as migrate)
- Create or disable a firm user (Firebase + `app_user`): `./gradlew provisionUser --args="create --email=a@firm.test --name='Jane Doe' --role=lawyer --lso-number=12345A"` or `--args="disable --email=a@firm.test"`. Prints the temporary password once. If the email already has a Firebase account (made in the console, or by Google sign-in), `create` links it instead: marks its email verified, sets the display name, leaves its password and providers alone, and prints no password. A disabled Firebase account is refused. Same env as the API.
- Regenerate jOOQ classes: `./gradlew generateJooq`. Runs automatically before compiling, whenever the changelog changes.
- Update the committed OpenAPI spec after an API change: `./gradlew updateOpenApi` (`./gradlew build` fails until you do).

Docker is needed to compile, not just for integration tests: jOOQ codegen starts a Testcontainers Postgres.

## Working on a Linear ticket

1. Read the ticket (e.g. PRI-17) in full. Its **Acceptance Criteria** define done. Its **Stack** line names the library to use.
2. Check the tickets it is blocked by are merged. If not, stop and say so.
3. Stay inside the ticket's scope. Aim for roughly ≤1,000 changed lines including tests. If it is clearly going over, propose a split instead of continuing.
4. Every acceptance criterion needs a test. Name tests after the behaviour they check.
5. Use the Linear branch name (e.g. `prince4161/pri-17-...`). The PR description lists each acceptance criterion with how it is met.
6. If the ticket and the design disagree, or the ticket depends on an open decision (see below), do not pick silently. Flag it in the PR.

## Rules that must always hold

These cut across every ticket. Breaking one is a bug even if the ticket's tests pass.

1. **No client data in logs, errors, metrics, or audit metadata.** Never log intake answers, narratives, names, emails, phone numbers, prompts, model responses, or draft text. Log IDs only.
2. **Firm scoping on every query.** Every firm-side read or write filters by the signed-in user's `firm_id`. Another firm's resource returns 403.
3. **Submission status changes only through the state machine** (PRI-18). Never write `submission.status` directly.
4. **Gated endpoints go through the shared guard** (PRI-26): resolve, authorize, draft, certify, download. Check order: 401 → 403 → 409 `INVALID_STATE` → 409 `MATTER_DECLINED` → 422 `PRECONDITION_FAILED` → handler.
5. **Audit events are written in the same transaction as the change they record.** `audit_log` is append-only; never update or delete it. Write events only through `AuditLog.record` (see "Audit log" below).
6. **Background jobs are enqueued in the same transaction as the write that triggers them.** A failed AI call or scan must never lose or alter submitted data.
7. **The conflict check only flags matches.** It never decides; a lawyer resolves each match. Soft-deleted conflict entries are never matched.
8. **AI drafting rules:**
   - The LLM is called server-side only, through the OpenAI-compatible client (PRI-11); the key never reaches the browser. OpenRouter is the default provider. In production it must require zero data retention and pin the provider.
   - Use only the client's facts. No invented facts, dates, amounts, or names; missing facts become bracketed placeholders and appear in `gaps`.
   - No case citations. Statutes come only from the matter template.
   - The Form 14A shell is deterministic code, never model output.
   - Store the model, prompt version, and template version with every draft.
   - The signature block stays blank. Drafts are labelled DRAFT until a lawyer certifies.
9. **Lawyer-only actions** (resolve, authorize, certify) need the `lawyer` role, and the LSO number sent must match the one on the lawyer's profile. Approving and rejecting sign-ups (PRI-63) are lawyer-only too, with **no** LSO number check (decision of 13 Dec 2026).
10. **No email or SMS sending** in P0.
11. **Secrets come from the environment only.** Nothing secret in the repo, tests, or logs.
12. **Data stays in Canada.** Don't add an external service that stores or processes client data without flagging data residency.
13. **No AI-generated text is ever returned by public (`/public/*`) endpoints.**

## API conventions

- REST/JSON. JSON fields in camelCase. Enum values exactly as in the design (`conflict_review`, `review_needed`, `no-conflict`, …).
- Error shape everywhere: `{ "error": { "code": "MACHINE_CODE", "message": "Human text" } }`.
  - From a handler, throw `ApiException(status, code, message, fields)`; `fields` (a list of `FieldError`) gives per-field 422 errors. Never echo submitted values in messages.
  - 401 unauthenticated · 403 other firm or wrong role · 404 not found · 409 `INVALID_STATE` / `MATTER_DECLINED` / conflicts · 422 validation or `PRECONDITION_FAILED` (with per-field errors when relevant) · 429 rate limited.
- Async work returns 202 with the ID of the thing being created (draft, conflict re-run).
- Lists use keyset cursor pagination: `?limit=&cursor=` in, `{ "items": [...], "nextCursor": "..." }` out (`nextCursor` omitted on the last page). The cursor is opaque base64url of the sort key; see `QueueCursor` in `submission/SubmissionQueries.kt`. When the sort key is client data (e.g. a name), the cursor holds only the last row's ID and the query reads its sort key from that row, within the firm (see `ConflictListQuery` in `conflicts/ConflictList.kt`): names never travel in URLs.
- Query parameters are camelCase like JSON fields (`conflictStatus`, `assignedTo`); enum values are the database literals. Bind them as `String?` and parse by hand so a bad value is 422 `VALIDATION_FAILED` (per-parameter `fields`) rather than a 400 binding error.
- Micronaut Serde omits null **and empty** values by default (`NON_EMPTY`). A response type with a list field must be annotated `@JsonInclude(JsonInclude.Include.NON_NULL)`, or `[]` disappears from the JSON.
- Every endpoint has OpenAPI annotations. The spec is the contract with `core-web-app`; don't break it without saying so in the PR.
  - It is committed at `openapi/core-api.yml` (PRI-57). `checkOpenApi` (part of `check`) fails when it differs from the spec KSP generates; `./gradlew updateOpenApi` copies it over. core-web-app's CI compares its copy with this file on `main`.
  - Incremental KSP is off (`ksp.incremental=false` in `gradle.properties`): it wrote a spec holding only the changed controllers.
  - A field or query parameter that holds an enum value (status, role, category, …) declares it with `@Schema(type = "string", allowableValues = [...])` using the database literals, so core-web-app's generated types are unions, not `string`. `OpenApiEnumsTest` checks every such field against its jOOQ enum (or code constant); add new ones there.

## Database conventions

- Liquibase SQL changesets only. Never edit a changeset that has been merged; add a new one.
  - Changelogs live in `src/main/resources/db/changelog/`. Add a new numbered `.sql` file (e.g. `0002-job-queue.sql`) and include it at the end of `db.changelog-master.yaml`.
  - Every changeset has a `--rollback`. `MigrationsIntegrationTest` applies, rolls back to empty, and re-applies, so a missing rollback fails CI.
  - New tables, columns, enums, or foreign keys must also be added to the expectations in `SchemaIntegrationTest`.
- jOOQ classes are generated from the migrated schema into `build/generated-src/jooq` (package `com.clientintake.coreapi.db.jooq`). Don't hand-edit generated code. Table references are in `...db.jooq.tables.references` (e.g. `SUBMISSION`).
- Postgres enum types back status fields. jOOQ enum constants are UPPER_SNAKE_CASE (`ConflictResolution.NO_CONFLICT` is stored as `no-conflict`). To add a value, write a new changeset with `ALTER TYPE ... ADD VALUE`.
- Table names avoid Postgres reserved words. The LLD's `user` is `app_user`, and its `authorization` is `lawyer_authorization`.
- Foreign keys never cascade (`ON DELETE` is always NO ACTION). Deleting a referenced row fails, so audit, authorization, and certification rows can't disappear as a side effect.
- Postgres 15+ is required, because the conflict record key uses `NULLS NOT DISTINCT`. Local, tests, and codegen use `postgres:17-alpine`.
- The single P0 firm has a fixed id, `P0_FIRM_ID` in `db/SeedCommand.kt`. Code that needs "the firm" before multi-tenancy (e.g. public intake) uses it.
- Liquibase usage analytics are switched off (`runLiquibase` in `db/Migrations.kt`). Run Liquibase only through that function.
- UUID primary keys. `timestamptz` in UTC. `firm_id` on every firm-owned table (directly or via `submission`).
- Use enums or check constraints for status fields, so the database rejects bad values.
- Soft delete (`deleted_at`) for conflict entries. Authorizations, certifications, and audit events are never deleted.

## Auth

Built in PRI-13 (`auth/`).

- Secure by default (Micronaut Security). Only `/health`, `/ready`, and `/public/**` are anonymous, listed in `micronaut.security.intercept-url-map` in `application.properties`. Every firm-side controller is annotated `@Secured(SecurityRule.IS_AUTHENTICATED)`; never use `IS_ANONYMOUS` outside `/public`, except `POST /auth/register`, which checks the token itself (see "Self sign-up").
- `BearerTokenAuthenticationFetcher` verifies the token through `TokenVerifier` (`FirebaseTokenVerifier` checks revocation and reports the email and `email_verified`), then loads the `app_user` (`firebase_uid` match, `disabled_at IS NULL`). Only an `active` user with a verified email gets a `CurrentUser`; anything else is 401 `UNAUTHENTICATED`, except a `pending` user, who gets 403 `ACCOUNT_PENDING` on every secured route (`ACCOUNT_PENDING_ATTRIBUTE`, answered by `AuthorizationErrorHandler`).
- In a handler, declare a `user: CurrentUser` parameter (id, firmId, role, lsoNumber). Use `dsl.fetchFirmOwned(TABLE, TABLE.ID, TABLE.FIRM_ID, id, user)` to load a firm-owned row (404 missing, 403 other firm) and `user.requireLawyer()` for lawyer-only actions (`user.requireAnyRole(roles)` for other role limits). Gated endpoints compare the submitted LSO number through the guard (`Preconditions.lsoNumberMatches`, see "Gated endpoint guard").
- Handlers that touch the database are `@ExecuteOn(TaskExecutors.BLOCKING)`. The `DSLContext` bean comes from `micronaut-jooq`.
- Config: `FIREBASE_PROJECT_ID` and `FIREBASE_SERVICE_ACCOUNT` (base64 service account JSON). `FIREBASE_AUTH_EMULATOR_HOST` switches to the Auth emulator (`firebase-auth` in `compose.yaml`, built from `docker/firebase-auth-emulator`); the API accepts it only in the `dev` or `test` Micronaut environment, because the emulator accepts forged tokens.
- Tests: Micronaut tests get `FakeTokenVerifier` (`Bearer valid-<uid>` is accepted with a verified email `fakeTokenEmail(uid)`; `unverified-<uid>` the same, unverified; `no-email-<uid>` has no email; `expired`, `revoked`, anything else refused). Create users with `Fixtures.lawyer(firm, uid)` / `Fixtures.staff(firm, uid)`. `FirebaseEmulatorIntegrationTest` is the only test that runs the real Admin SDK, against the emulator.
- Active users are created (or linked to an existing Firebase account) and disabled through `provisionUser` (`UserProvisioning`): a user exists in both Firebase and `app_user`, or in neither. It is how the first lawyer gets in. Everyone else may sign up themselves and waits for approval (see "Self sign-up"). If the `app_user` insert fails, it deletes the Firebase account only if it created it; a linked account keeps everything but the verified flag and display name it set. Firebase calls go through `IdentityAdmin` (`findUserByEmail`, `createUser`, `markEmailVerified`, …) so tests can fake them.

## Self sign-up

`auth/UserRegistration.kt` and `POST /auth/register` in `AuthController` (PRI-62). Product decision of 13 Dec 2026: anyone may sign up for the firm portal, but the account has no access until a lawyer approves it. Approve and reject are PRI-63 (see "Sign-up approval").

- Lifecycle (`app_user.status`, Postgres enum `user_status`): `pending` → `active` (approved) or `rejected`. Existing and provisioned users are `active`. A pending user has no role; the database requires a role, and an LSO number for lawyers, only when `active` (`app_user_active_has_role`, `app_user_active_lawyer_has_lso_number`). `approved_at` and `approved_by` are set on approval (PRI-63).
- The browser creates the Firebase account (email and password, or Google), then calls `POST /auth/register` `{ name }` with its ID token. It creates a `pending` user in `P0_FIRM_ID` with the email from the token (never from the body) and one `user_registered` event (entity `app_user`, actor the new user, no metadata) in the same transaction: 201 `{ status: "pending" }`. Again while pending: 200, nothing written. Already active, or the email (case-insensitive) belongs to another uid: 409 `ALREADY_REGISTERED`. Rejected or disabled: 403. No or bad token, or no email in it: 401. `name` trimmed, 1–200 characters, else 422 `VALIDATION_FAILED` on `name` (checked after the token).
- It is `IS_ANONYMOUS` at the security layer, because the fetcher can't authenticate a user who isn't active, and reads and verifies the bearer token itself. It is the **only endpoint that accepts an unverified email**: P0 sends no email (rule 10), so the lawyer's approval stands in for verification. Every other endpoint refuses an unverified token with 401, except that a pending user gets `ACCOUNT_PENDING`, which grants nothing. So approval (PRI-63) must also mark the Firebase email verified (`IdentityAdmin.markEmailVerified`), or an email-and-password user stays locked out.
- Until approved, `GET /auth/me` and every other secured route answer 403 `ACCOUNT_PENDING`. Rejected, disabled, and unknown accounts get 401. Pending and rejected users never appear in `GET /users` and can't be assigned (`assignableUser`).
- Rate limited per IP (`rate-limit.routes.register`, 10/h by default, `RATE_LIMIT_REGISTER_*`), through the same filter as the public routes.
- Logs carry the new user's ID only; never the email, name, or Firebase uid.
- Tests: `RegisterIntegrationTest`, `PendingAccountIntegrationTest` (every route from the router, so new endpoints are covered), and an email-and-password sign-up against the emulator in `FirebaseEmulatorIntegrationTest`. `Fixtures.registeredUser(firm, status, uid)` makes a pending or rejected user.

## Sign-up approval

`users/UserApproval.kt`, endpoints in `UserController` (PRI-63). Lawyer only (`requireLawyer`, no LSO number check, rule 9); not gated endpoints, so not through the guard. The target user is loaded within the firm (404 missing, 403 another firm), locked `FOR UPDATE`, and must be `pending` (409 `INVALID_STATE`; this also refuses acting on yourself, since you are active).

- `GET /users/pending`: the firm's pending users `{ id, name, email, registeredAt }` (`registeredAt` = `created_at`), oldest first, keyset-paginated like `GET /users` (the cursor holds only the last user's ID).
- `POST /users/:id/approve` `{ role, lsoNumber? }` → 200 `{ id, name, role, lsoNumber? }`. `role` is `lawyer` or `staff` (422 `VALIDATION_FAILED` on `role`); a lawyer needs a non-blank `lsoNumber` (trimmed; 422 on `lsoNumber`), staff get none (ignored). One transaction: status `active`, role, LSO number, `approved_at`, `approved_by`, one `user_approved` event (entity `app_user`, metadata `role`), then `IdentityAdmin.markEmailVerified` **before commit**. If Firebase fails, everything rolls back: 502 `IDENTITY_UPDATE_FAILED`. The verified flag is a token claim, so the browser must refresh the user's ID token after approval.
- `POST /users/:id/reject` → 200 `{ id, status: "rejected" }`. Local first, as `UserProvisioning.disable`: status `rejected` and one `user_rejected` event (no metadata) commit, then `IdentityAdmin.disableUser` (disable and revoke). If Firebase fails the user stays rejected (already refused with 401) and the answer is 502 `IDENTITY_UPDATE_FAILED`. **Exception to the 409 rule:** rejecting an already rejected user retries only the Firebase step and returns 200, with no second event. Rejected users are never deleted.
- `IdentityAdmin` is a bean in the API (`FirebaseFactory.identityAdmin`); Micronaut tests get `FakeIdentityAdmin` (`failing = true` makes every call throw), and `FirebaseEmulatorIntegrationTest`'s server the real one against the emulator.
- Logs carry user IDs and the role only: never the name, email, LSO number, Firebase uid, or the Firebase exception's message.
- Tests: `UserApprovalIntegrationTest` (caller × target status × endpoint table, approve, reject, pagination, no client data), and approve → `/auth/me` 200 in `FirebaseEmulatorIntegrationTest`.

## Audit log

`audit/AuditLog.kt` (PRI-12) is the only writer to `audit_log`.

- Call `auditLog.record(tx, actor, action, entity, entityId, metadata)` with the `DSLContext` of the transaction making the change (`dsl.transaction { cfg -> val tx = DSL.using(cfg); ... }`). `AuditActor(firmId, userId)` takes `userId = null` for system actions (worker, public intake).
- Actions are the `AuditAction` enum. The database also checks them (`audit_log_known_action`). To add an action, add the constant and a new changeset that drops and re-creates that constraint with the full list.
- Metadata keys must be in `AUDIT_METADATA_KEYS`. Values must be UUIDs, integers, booleans, jOOQ enums, enums implementing `AuditName` (code-defined names such as field names), or lists of those; strings are refused so client data can't get in. Add a key only if its value can never hold client data.
- Change events list the changed fields' JSON names under `changedFields` (e.g. `ConflictRecordField`), never the values.
- Triggers reject UPDATE, DELETE, and TRUNCATE on `audit_log` (SQLState `42501`), even for the table owner.
- `auditLog.eventsFor(dsl, firmId, entity, entityId)` lists an entity's events, oldest first. It is internal: no endpoint exposes it yet.

## Background jobs

`jobs/` (PRI-14) is a Postgres queue (`job` table) run by the `worker` entry point (`./gradlew runWorker`). No job library.

- Enqueue with `jobQueue.enqueue(tx, type, entityId)` using the `DSLContext` of the transaction making the triggering write. It returns the new job ID, or null when a pending or running job of that type already exists for that entity (the duplicate is a no-op).
- A job carries only a type and an entity ID (submission, attachment, or draft). Handlers load everything else from the database. Don't add a payload: client data must not be copied into the queue.
- Add a job type by writing a `@Singleton` class that implements `JobHandler` (`type` is lower_snake_case). The worker registers every `JobHandler` bean; two handlers for one type stop it at startup. A worker never claims a type it has no handler for.
- Delivery is at least once (crash, expired lease, interrupted shutdown), so handlers must be idempotent. Throw `JobFailedException("UPPER_SNAKE_CODE")` for a known failure; any other exception is stored as `UNEXPECTED_ERROR` and only its class name is logged.
- Failures retry with exponential backoff (`WorkerSettings`: 10s doubling, capped at 10 min) up to `max_attempts` (default 5), then the job is `failed` with its error code. Handlers update their own domain status (e.g. `conflict_status = failed`); the queue doesn't. Do that in `JobHandler.onFailed(job)`, which the worker calls once when a job fails for good (last attempt failed, or its worker died on the last attempt: `LEASE_EXPIRED`). It isn't retried, and a newer job for the entity may already be queued, so check before overwriting (see `ConflictCheck.onFailed`).
- Claims use `FOR UPDATE SKIP LOCKED` and a lease (`locked_by`, `locked_until`) renewed by a heartbeat. A job whose lease expired is taken over by another worker. Results are fenced on worker and attempt, so a worker that lost its lease can't overwrite a newer attempt.
- On shutdown the worker stops claiming, waits up to 30s for in-flight jobs, then releases the rest to `pending` without using an attempt.
- `jobQueue.stats(dsl)` returns queue depth (pending), running, and failed counts for monitoring (PRI-21).
- `WORKER_CONCURRENCY` (default 4) sets jobs per worker process. Finished jobs stay in the table; there's no clean-up yet.
- Tests: `JobQueueIntegrationTest` builds `JobWorker` directly against a Testcontainers Postgres with short timings. Give each test its own job type.
- `jobQueue.activeJob(dsl, type, entityId)` returns the pending or running job's ID, if any.
- Job types in use: `conflict_check` (`CONFLICT_CHECK_JOB`, entity = submission), handled by `ConflictCheck` and enqueued by public intake and the manual re-run. See "Conflict check". `draft_generation` (`DRAFT_GENERATION_JOB`, entity = draft), handled by `DraftGeneration` and enqueued by `POST /submissions/:id/draft`. See "Draft generation". `attachment_cleanup` (`ATTACHMENT_CLEANUP_JOB`, entity = attachment), handled by `AttachmentCleanup` and enqueued with every upload, due at the end of its link window (`enqueue(..., runAfter = ...)`). See "Attachments". `attachment_scan` (`ATTACHMENT_SCAN_JOB`, entity = attachment), handled by `AttachmentScan` and enqueued when the intake links the attachment. See "Malware scan".

## Conflict matching

`conflicts/ConflictMatcher.kt` (PRI-9) is the matching engine: pure, no database or HTTP. The check job (`ConflictCheck`, see "Conflict check") loads the data, calls it, and stores the results.

- Inject `ConflictMatcher` (bean: `TokenOverlapConflictMatcher`). `match(enteredNames, records)` takes the names to check (the client's `fullName` plus the name answers `enteredNames` reads, see "Conflict check") and the firm's **active** entries as `ConflictCandidate(id, name, aliases)`. Filter out soft-deleted entries before calling; the engine doesn't see `deleted_at`.
- It returns `ConflictMatchResult(enteredName, recordId, risk, matchedOn)` using the jOOQ enums `ConflictRisk` (`exact`/`possible`) and `ConflictMatchedOn` (`name`/`alias`), ready for `conflict_match`. One result per (entered name, record): the best of the record's name and aliases (exact over possible, name over alias on a tie). Entered names that normalize the same are checked once.
- Rules, as in the prototype: identical normalized names are `exact`; containment (plain substring, so "Crest" hits "Crestline") or a shared token of 4+ characters is `possible`. Names or aliases that normalize to "" are skipped.
- `normalizeName` lower-cases, folds accents, turns punctuation into spaces, drops legal suffixes anywhere in the name (`LEGAL_SUFFIXES`), and collapses whitespace. Non-Latin letters are kept. Use it to fill `conflict_record.normalized_name` (PRI-19, PRI-24) so the import upsert key matches what the engine compares.
- `PrototypeRegressionTest` pins the prototype's results for its four seed records. A rule change that alters them must say so in the PR.
- `ConflictMatchResult.toString()` leaves out the entered name (client data). Keep it that way.

## Conflict list

`conflicts/ConflictList.kt`, `ConflictListController.kt`, `ConflictRecordInput.kt` (PRI-19). Any signed-in firm user.

- `GET /conflicts`: the firm's entries by `lower(name), id`, keyset-paginated (`limit` 1–100, default 25; the cursor is the last entry's ID). `q` matches part of the name (also accent- and suffix-folded, via `normalized_name`) or of any alias, case-insensitive; LIKE wildcards match literally. Filters `relationship`, `matterStatus`; deleted entries only with `includeDeleted=true`.
- `POST /conflicts` (201), `PATCH /conflicts/:id` (200), `DELETE /conflicts/:id` (204). Bodies are bound as `JsonNode` and validated by `applyConflictRecordBody`, so PATCH tells an absent field (unchanged) from `null` (cleared), and type errors are 422 per field, not 400. Unknown fields are refused. Text is trimmed; blank counts as absent.
- Every change runs in one transaction that first sets `firm.conflict_list_updated_at = clock_timestamp()` (locking the firm row until commit), then writes the entry and one audit event (`conflict_record_created`/`_updated`/`_deleted`, metadata `changedFields`). A PATCH that changes nothing and a second DELETE write nothing. Changes never re-run checks (LLD §8.5).
- `normalized_name` is always written from `normalizeName(name)`. A name that normalizes to "" is refused (it could never match).
- A duplicate active entry (same normalized name, relationship, and file number, missing file numbers equal) is 409 `DUPLICATE_ENTRY`, raised from the `conflict_record_active_key` unique index. A deleted entry can't be edited (409 `INVALID_STATE`) and can be re-added.
- Who may edit is an open decision: `CONFLICT_LIST_EDITOR_ROLES` (all roles for now) is the one place to narrow it.
- The check job loads candidates with `conflictList.activeCandidates(tx, firmId)`, which excludes deleted entries, while holding the firm row `FOR SHARE` (see "Conflict check").

## Conflict check

`conflicts/ConflictCheck.kt` and `ConflictCheckController.kt` (PRI-25): the `conflict_check` job handler, the manual re-run, and "re-check needed".

- The job checks the client's name plus the `CoreFields.CONFLICT_CHECKED` answers, `opposingParties`, `othersInvolved`, and `otherDriverInsurer` (one name as text) (`enteredNames`), against the firm's active entries. It runs in one transaction: lock the firm row `FOR SHARE`, lock the submission `FOR UPDATE`, match, reconcile, set `conflict_status`, `conflict_checked_at = clock_timestamp()`, and `conflict_no_other_parties` (see "Intake answers: core fields vs other answers"). Lock order is firm, then submission; keep it in new code that takes both.
- Reconciling against the current (not superseded) matches, keyed on (record, entered name): a match found again is kept as it is, resolution included; one not found again gets `superseded_at` (never deleted); a new one is inserted unresolved. A match that disappears and comes back is a new, unresolved row.
- `conflict_status`: `clear` (no current matches), `review_needed` (any current match unresolved), `resolved` (all resolved, including `decline`). `failed` is set by `onFailed` after the last attempt, only if the submission is still `pending` and no newer check is queued; nothing else is touched.
- An `authorized` submission with a new match goes back to `conflict_review` via `REOPEN_FOR_CONFLICTS` (system actor, metadata `matchIds`). No other status changes: a new match on `drafted` or `certified` only sets `review_needed`.
- Idempotent: running it again with nothing changed only moves `conflict_checked_at`.
- `POST /submissions/:id/conflicts/check` (lawyer only, F12): 202 `{ jobId }`. It enqueues the job and sets `pending` in one transaction; if a check is already pending or running it returns that job's ID and changes nothing. Any status may be re-checked.
- Resolve (PRI-28) recomputes `conflict_status` the same way; see "Conflict resolution and authorization".
- `recheckNeeded` (`recheckNeeded()` in `ConflictCheck.kt`) is on `SubmissionSummary` and `SubmissionDetail`: true when `conflict_checked_at < firm.conflict_list_updated_at` and no check is pending. Never checked is false.
- Tests: `ConflictCheckIntegrationTest` runs the handler directly (`conflictCheck.handle(Job(...))`) or through a `JobWorker` with short timings. A worker started in a test also runs any pending `conflict_check` jobs left by earlier tests.

## Conflict import

`conflicts/ConflictImport.kt`, `ConflictImportFile.kt`, `ConflictImportTemplate.kt`, `ConflictImportController.kt` (PRI-24, F13, LLD §8.5): add or update many entries from a spreadsheet. Import needs `CONFLICT_LIST_EDITOR_ROLES`; the template, any firm user.

- `GET /conflicts/template`: an .xlsx with the `ImportColumn` headers (LLD §8.5 names, in order), one synthetic example row (`TEMPLATE_EXAMPLE`), and dropdowns of the choice labels ("Current client", from `choiceLabel`) on Entity type, Relationship, and Matter status. Columns are text-formatted so typed dates stay YYYY-MM-DD.
- `POST /conflicts/import?mode=preview|commit`, multipart: `file` (.xlsx first sheet, or UTF-8 .csv, chosen by extension) and, to commit, `previewToken`. Both return `ConflictImportResponse`: every non-blank row (`row` = spreadsheet row number, header is row 1) with `outcome` `add`/`update`/`unchanged`/`error`, `changedFields` for updates, `errors` (`field` = column header) for errors, and a `summary`.
- Parsing (`parseImportFile`): headers match ignoring case and spaces; unknown columns are ignored; a missing required column (Name, Relationship), a repeated column, an unreadable file, no rows, or more than `CONFLICT_IMPORT_MAX_ROWS` rows is 422 `INVALID_FILE` for the whole file. xlsx cells are read as their .csv text (date cells as YYYY-MM-DD, numbers as displayed), so both formats give the same rows. Choice cells take labels or literals, any case. Aliases split on `;`.
- Rows are validated by `applyConflictRecordBody` (`toRecordBody` + `validateRow`), so imported and hand-entered entries follow the same rules. A column absent from the file keeps the entry's value; a blank cell clears it.
- `planImport` (pure) matches rows to **active** entries on the `conflict_record_active_key` key: `normalizeName(name)`, relationship, file number as entered (trimmed). Match with different values: `update`; same: `unchanged`; none: `add`. A later row with the same key as an earlier one is an `error`. Deleted entries are never matched or touched; an import never deletes.
- Preview writes nothing to the list. It stores a `conflict_import_preview` row (no client data: firm, user, file SHA-256, `list_version` = `firm.conflict_list_updated_at`, `expires_at` after `CONFLICT_IMPORT_PREVIEW_TTL`); its ID is the token. Commit re-sends the same file and, with the preview locked, checks: firm (404/403), same user (403), not committed (409 `PREVIEW_USED`), not expired (409 `PREVIEW_EXPIRED`), same file hash (422 `VALIDATION_FAILED` on `file`), list unchanged with the firm row locked `FOR UPDATE` (409 `LIST_CHANGED`). Re-planning the same file against the same list then gives exactly the preview.
- Commit, in one transaction: one `conflict_import` row (added, updated, failed counts; filename stored, never logged or returned), adds and updates stamped with `import_id`, the preview marked with `import_id`, one `conflict_import_committed` event (entity `conflict_import`, metadata `rowsAdded`, `rowsUpdated`, `rowsFailed`; no per-entry events). It moves `conflict_list_updated_at` only when an entry was added or updated, so a no-op re-import doesn't mark checks "re-check needed".
- Limits: `CONFLICT_IMPORT_MAX_FILE_SIZE` is the server's multipart limit (`micronaut.server.multipart.max-file-size`; a larger file is 413 `REQUEST_ENTITY_TOO_LARGE`), `CONFLICT_IMPORT_MAX_ROWS`, `CONFLICT_IMPORT_PREVIEW_TTL`. Preview rows are never cleaned up (they hold no client data).
- Tests: fixtures in `src/test/resources/conflicts/import/` are .csv; `ImportFixtures.xlsx` builds each one's .xlsx twin with Excel-typed cells (dates, numbers), so every case runs through both readers. `ConflictImportPlanTest` (pure), `ConflictImportTemplateTest`, `ConflictImportIntegrationTest` (HTTP, multipart). After a template change, open it in LibreOffice (`debian:bookworm-slim` + `libreoffice-calc-nogui`; the alpine build crashes under emulation).

## Public intake

`intake/` (PRI-17) serves `POST /public/intake` (anonymous): it creates a submission for `P0_FIRM_ID` with status `new` and conflict status `pending`, and enqueues `conflict_check` in the same transaction. The response is `201 { "reference": "<submission id>" }` and nothing else.

- The body is `fullName`, `email`, optional `phone`, `matterType`, `answers`, `questions`, `disclaimerAcknowledged` (must be `true`; stored as `disclaimer_acknowledged_at`), and optional `attachmentIds` (up to 10, linked to the submission in the same transaction; see "Attachments"). `answers` is stored in `submission.answers`, the parsed `questions` in `submission.questions`.
- See "Intake answers: core fields vs other answers" for how `answers` and `questions` are checked.
- Envelope (bean validation), answer, and snapshot errors are returned together in one 422 `VALIDATION_FAILED`. Malformed JSON, a wrong top-level type, or a `questions` that isn't a list is 400.
- `IntakeRequest.toString()` hides everything but the matter type. Keep it that way.
- It needs a CAPTCHA token and is rate limited per IP (see "CAPTCHA and rate limits"). No audit event is written for intake (no `AuditAction` for it).
- Tests: `IntakePayloads` builds synthetic payloads; `IntakeIntegrationTest` uses test-only triggers keyed on a client email to simulate commit and enqueue failures.

## Intake answers: core fields vs other answers

`intake/CoreFields.kt`, `IntakeAnswers.kt`, `IntakeQuestions.kt`, `IntakeSchema.kt` (PRI-66). Product decision of 21 Dec 2026: the questionnaire lives in core-web-app, and the product manager changes it there (wording, order, sections, questions) with no core-api change or deploy. There are no question-set versions.

- **Core fields** are the answers core-api reads, defined once in `CoreFields` with the type and limits question set v2 had: `opposingParties` (text list: conflict-checked, the defendants, so a draft may show `[DEFENDANT]`), `othersInvolved` (text list: conflict-checked, a prompt line), `otherDriverInsurer` (text ≤200: conflict-checked, never a defendant; meant for collisions but checked for every matter type), `occurredOn` (text ≤200: the prompt's date line), `narrative` (text ≤10,000: the client's account), `outcomeSought` (text: a prompt line). Read them through `CoreFields` (`CoreFields.OPPOSING_PARTIES.texts(answers)`, `CONFLICT_CHECKED`), never as string literals.
- **No answer is required** (product decision of 21 Dec 2026, PRI-69), core fields included: core-web-app decides which questions are asked and which are required. The contract is key and type only: a core field that is answered must have its type and fit its limits (422 on `answers.<key>`); an absent, null, or blank one is fine, and no core field has to be listed in `questions`. An intake with only contact details and the matter type is valid. Code that reads a core field must cope with it missing: the draft prompt marks a missing defendant, date, or account "not stated" (rule 8 makes them placeholders and gaps).
- **No other parties** (PRI-69): the conflict check always checks the client's name, and the `CONFLICT_CHECKED` answers when they name someone. When none does (a name that normalizes to "" doesn't count), it sets `submission.conflict_no_other_parties` in the same update as `conflict_status`, and `GET /submissions/:id` returns it as `conflictCheckNoOtherParties`: a `clear` result then proves little. It is information for the lawyer only (rule 7): `conflict_status`, the guard, and authorize ignore it. Every completed check (re-runs included) recomputes it; a pending or failed check leaves the last completed check's value; false before any check completes. core-web-app shows the notice (PRI-70).
- **A core field changes only with a matching core-web-app change and a developer's review** (core-web-app checks its copy in `src/question-sets/core-fields.ts`, PRI-67). That includes adding one: if new code needs to read an answer, make it a core field first.
- **Every other answer** is accepted under any key matching `ANSWER_KEY` (`^[a-zA-Z][a-zA-Z0-9]{0,63}$`) and checked for shape and size only (`validateAnswers`): text ≤10,000 characters, a list of ≤20 texts, or a group (a list of ≤10 objects of ≤30 text fields; nothing deeper); ≤100 answers; the `answers` JSON ≤200 KB. Null counts as unanswered. A bad key is reported on `answers`, never in a path (it could hold anything). Error paths look like `answers.vehicles[0].driver`; messages never echo a value.
- **`questions`** is the ordered snapshot of what the client was shown, `[{ key, label, section?, kind, choices?: [{ value, label }], fields?: [{ key, label }] }]`, `kind` one of `text`, `textList`, `choice`, `choiceSet` (several choice values), `group` (`QuestionKind`). `checkQuestions` allows ≤150 entries and ≤200 KB; unique keys; labels, section names, and choice values non-blank, ≤500 characters (stored trimmed); `choices` only for `choice`/`choiceSet`, `fields` (≤30, unique keys) only for `group`. Other properties are dropped. Every answered key must be listed (else 422 on `answers.<key>`), and a listed core field must have its kind. The snapshot may list unanswered questions. Answer shapes aren't cross-checked against `kind`.
- The snapshot is client text, as untrusted as an answer: never log it, and `IntakeQuestion.toString` leaves labels out. `GET /submissions/:id` returns it (`questions`) so the portal shows what was asked; no `/public/*` endpoint returns it. The draft prompt labels answers with it (see "LLM client and draft analysis").
- `attachment_category` stays backend-owned (see "Attachments").
- Tests: `IntakeAnswersTest` (core fields table, each generic limit), `IntakeQuestionsTest` (snapshot rules), `IntakeIntegrationTest`. `IntakePayloads` builds v2-worded snapshots (`motorVehicleQuestions()`, `question(...)`). The no-other-parties flag is in `ConflictCheckIntegrationTest`; drafting with no core fields uses `DraftAnalysisFixtures.noCoreFieldsIntake()` (prompt snapshot `no-core-fields.txt`).

## Attachments

`attachments/` (PRI-23, F3): client files live in an S3-compatible bucket (AWS S3 SDK, `AttachmentStorage`) and travel between the browser and the bucket through signed URLs; the API never handles their bytes.

- `POST /public/attachments` (anonymous) `{ filename, mimeType, size, category }` → 201 `{ attachmentId, uploadUrl, uploadMethod: "PUT", uploadHeaders, expiresAt }`. Type (`ALLOWED_ATTACHMENT_TYPES`: PDF, JPEG, PNG; HEIC is an open decision), size (`ATTACHMENTS_MAX_SIZE`), and `category` are checked first: 422 `VALIDATION_FAILED`, nothing stored or signed. Then one transaction inserts the row for `P0_FIRM_ID` (scan status `pending`) and enqueues its `attachment_cleanup` job. The PUT URL signs `Content-Type` and `Content-Length`, so the store refuses any other type or size.
- `category` (Postgres enum `attachment_category`, PRI-54) is the form's attachment area: `police_report` (collision, `policeReportFiled` = yes), `medical` (`medicalTreatment`), `income` (`lostIncome`), `photos` (slip-and-fall, `photosOrVideo` = yes). It is required on new rows (`attachment_category_required`, `NOT VALID`: rows uploaded before it have none, so readers must allow null). The detail returns it on each attachment. It isn't checked against the matter type, and the 10-file limit is per intake across all areas.
- The LLD lists this as `POST /attachments`; it is under `/public` because only `/public/**` is anonymous. It needs a CAPTCHA token and is rate limited per IP, like the intake.
- Storage keys are `attachments/<random UUID>`: never the attachment ID, filename, or client name. Keys and signed URLs are as sensitive as client data: never log them (`SignedUrl.toString` hides the URL; `software.amazon.awssdk` logs at `warn`).
- The intake links uploads (`Attachments.linkProblems` then `link`, in the intake's transaction, rows locked in ID order). `link` also queues each attachment's `attachment_scan` job. Unknown (or another firm's), already linked, expired (older than `ATTACHMENTS_LINK_WINDOW`), or repeated IDs are 422 `VALIDATION_FAILED` on `attachmentIds[i]`, together with the form's other errors; nothing is saved.
- `attachment_cleanup` runs when the link window ends: if the row is still unlinked it deletes the file, then the row (row locked meanwhile). Linked or already removed attachments are left alone.
- `GET /submissions/:id/attachments/:attachmentId/url` (any firm user) → 200 `{ url, expiresAt }`: 404/403 for the submission (`fetchFirmOwned`), 404 for an attachment not on it, 409 `INVALID_STATE` unless `scan_status` is `clean` (set only by the malware scan, below). The URL downloads as `<attachmentId>.<ext>` with the stored type, never the client's filename.
- Config: `STORAGE_*` (endpoint, region, bucket, keys, `STORAGE_PATH_STYLE` for MinIO; API and worker), `ATTACHMENTS_*`. Signed URLs live at most 15 minutes and the link window must outlast the upload URL (`attachmentSettingsProblems`, checked at startup). The bucket must be in Canada and allow CORS `PUT`/`GET` from the core-web-app origin. Local: `minio` and `minio-bucket` in `compose.yaml`.
- Tests: `AttachmentIntegrationTest` (Postgres and MinIO; PUTs and GETs the signed URLs). Simulate the scan by setting `scan_status` directly. `application-test.properties` points storage nowhere: signing needs no connection.

## Malware scan

`attachments/AttachmentScan.kt` and `AttachmentScanner.kt` (PRI-27, LLD §10): every linked attachment is scanned before firm users can open it.

- The `attachment_scan` job streams the file from the bucket to the `AttachmentScanner` bean (`ClamdScanner`: clamd's `INSTREAM` over TCP, one connection per scan) and checks its first bytes (`detectFileType`) against the declared `mime`. Scanning happens outside any transaction; the result is written with the row locked, only if it is still `pending`.
- Outcomes: `clean` (download URL works); `infected` for malware **or** a type mismatch: one `attachment_infected` event (entity `attachment`, system actor, metadata `submissionId`, `scanFinding` = `malware`/`type_mismatch`) in the same transaction, then the file is deleted from the bucket after commit. The row stays. Scanner outage (`SCANNER_UNAVAILABLE`), a clamd error reply (`SCANNER_ERROR`), or a file not in the bucket (`FILE_MISSING`) fail the attempt; the queue retries, then `onFailed` sets `failed` (only from `pending`). Nothing is ever `clean` without a verdict, and the scan never touches the submission.
- Idempotent: `clean` and `failed` are left alone; `infected` re-deletes the file (a crash between commit and delete).
- The signature name clamd reports is not kept or logged. Logs carry the attachment ID, `scanStatus`, and `scanFinding` only.
- Config (worker only): `CLAMD_HOST`, `CLAMD_PORT` (3310), `CLAMD_TIMEOUT` (60s). clamd's `StreamMaxLength` must be at least `ATTACHMENTS_MAX_SIZE`. The scanner reads client files: run it next to the worker, in Canada. Local: `clamav` in `compose.yaml`.
- Images: `clamav/clamav-debian` (multi-arch, signatures bundled). `clamav/clamav` has no arm64 build.
- Tests: Micronaut tests get `FakeAttachmentScanner` (test env, replaces `ClamdScanner`): content containing `EICAR_TEST_FILE` is infected, anything else clean. `AttachmentScanIntegrationTest` covers each outcome (outage = a `ClamdScanner` pointed at a closed port); `ClamavIntegrationTest` runs `ClamdScanner` against real ClamAV (pinned by digest, `CLAMAV_NO_FRESHCLAMD` so signatures don't change between runs); `AttachmentScannerTest` covers the protocol against a stub socket and the file signatures.

## CAPTCHA and rate limits

`captcha/` and `ratelimit/` (PRI-22, F1, LLD §8.1): bot protection on the public endpoints.

- `POST /public/intake` and `POST /public/attachments` call `CaptchaCheck.require(token)` first, before validating or storing anything. The token comes in the `X-Captcha-Token` header (`CAPTCHA_HEADER`). Missing: 422 `CAPTCHA_REQUIRED`; refused, expired, or over 2,048 characters: 422 `CAPTCHA_INVALID`; provider unreachable, erroring, or rejecting our secret: 503 `CAPTCHA_UNAVAILABLE` (fail closed). A new public endpoint that creates something must call it too. Tokens are single use, so the browser needs a fresh one per request (each upload and the intake).
- The provider is an open decision: `CAPTCHA_PROVIDER` is `turnstile`, `hcaptcha`, `recaptcha` (v2: no v3 score check), or `test`. The three real ones share `SiteVerifyCaptchaVerifier` (form POST of `secret` and `response` through the `captcha` Micronaut HTTP client, timeout `CAPTCHA_TIMEOUT`); only the token is sent, never the client's IP. It logs the provider, HTTP status, and cause, never the token or secret.
- `TestCaptchaVerifier` (`test`) accepts only `TEST_CAPTCHA_TOKEN` (`test-captcha-pass`). `CaptchaSettingsFactory` stops startup with `test` outside the `dev` and `test` environments, or with a real provider and no `CAPTCHA_SECRET`. `.env.example` and `application-test.properties` use `test`; the worker doesn't load any of it.
- `PublicRateLimitFilter` limits every route under `/public/`, and any other route listed under `rate-limit.routes` (`/auth/register`), per client IP (Bucket4j token buckets in a bounded Caffeine cache; in memory, so per API instance). Routes under `rate-limit.routes.<name>` (`path`, `limit`, `period`) have their own bucket (intake 10/h, attachments 40/h by default; `RATE_LIMIT_*`); other public paths, unknown ones included, share `rate-limit.default` (60/min). The rule is picked by the matched route template, not the raw path (`//public/intake` reaches the intake handler). Over the limit: 429 `RATE_LIMITED` with `Retry-After` (seconds; exposed through CORS). Every request counts, failed ones too. Firm routes and `/health`, `/ready` are never limited. Add a `rate-limit.routes` entry for a new public route that needs its own limit.
- The filter runs after CORS (so a 429 carries CORS headers) and before security. It logs the rule name only: IP addresses are personal information, never log them.
- `ClientIpResolver`: `CLIENT_IP_HEADER` (default `X-Forwarded-For`) is believed only when the connection comes from `TRUSTED_PROXIES` (comma-separated addresses or CIDR ranges of the load balancer); the client is then the right-most address in it that isn't a trusted proxy. Otherwise, and by default (empty), the connection's address is used, so behind a load balancer every client shares one limit until `TRUSTED_PROXIES` is set (PRI-16). Addresses are parsed as literals only (no DNS).
- Tests: send `.withCaptcha()` (support `Http.kt`) on public requests. `application-test.properties` sets the limits very high; `RateLimitTest` (fresh context per test) and `TrustedProxyRateLimitTest` lower them. `CaptchaIntegrationTest` runs the real verifier against `FakeCaptchaServer` (the token picks the reply) with Postgres; `CaptchaSettingsTest` starts a `prod` context (Firebase replaced by an eager test bean) to check the startup refusal.

## Conflict resolution and authorization

`conflicts/ConflictResolveController.kt` and `submission/AuthorizeController.kt` (PRI-28): the two lawyer gates before drafting. Both run through the guard (`RESOLVE_CONFLICT`, `AUTHORIZE`): lawyers only, `conflict_review` only, blocked by any current `decline` (409 `MATTER_DECLINED`).

- `POST /submissions/:id/conflicts/:matchId/resolve` `{ resolution }` → 200 `{ matchId, resolution, resolvedBy, resolvedAt, conflictStatus }`. `resolution` is bound as a string and checked by a guard precondition, so a missing or unknown value is 422 `PRECONDITION_FAILED` on `resolution`. A match not on this submission is 404; a superseded match is 409 `INVALID_STATE`.
- It sets `resolution`, `resolved_by`, `resolved_at`, then recomputes `conflict_status` from current matches (`review_needed` ↔ `resolved`). A `pending` or `failed` status is left alone, so authorize keeps refusing until a check completes. One `conflict_resolved` event (entity `conflict_match`, metadata `submissionId`, `resolution`).
- A resolution may be changed while the submission is in `conflict_review` (each change is one event). `decline` is final in practice: after it, the guard refuses every gated call, resolve included.
- `POST /submissions/:id/authorize` `{ lawyerName, lsoNumber }` → 200 `{ id, status, authorization }` (`AuthorizationSummary`, as in the detail). Body preconditions: `lawyerName` present (not compared or stored: the profile name is shown), `Preconditions.lsoNumberMatches`. It inserts `lawyer_authorization` with the profile's LSO number and applies `AUTHORIZE` through the state machine, whose `submission_authorized` event (metadata `authorizationId`) is the only event.
- Tests: `LawyerGatesIntegrationTest`.

## Matter templates and Form 14A

`drafting/MatterTemplates.kt` and `drafting/Form14A.kt` (PRI-10). Pure code, no database or HTTP.

- `templateFor(matterType)` (jOOQ `MatterType` or its literal) returns `NEGLIGENCE_TEMPLATE` for `pi_motor_vehicle` and `OCCUPIERS_LIABILITY_TEMPLATE` for `pi_slip_and_fall`; anything else throws `UnsupportedMatterTypeException`. A template holds causes of action, elements, standard relief, fact scaffold, statutes, `version`, and `counselApproved`.
- To draft, get the template from the `MatterTemplateSelector` bean (`forDrafting(matterType)`): it throws `TemplateNotApprovedException` for a template counsel hasn't approved while `drafting.require-approved-templates` (`DRAFTING_REQUIRE_APPROVED_TEMPLATES`, default `true`) is on. It must stay on in production. No template is approved yet (counsel review pending), so `.env.example` sets it to `false` for local runs, and tests that draft must set the property to `false` themselves (`MatterTemplatesTest` checks the default with the `test` environment, so don't add it to `application-test.properties`). Store the template's `version` on the draft (`template_version`).
- Changing a template's content means bumping its `version` and resetting `counselApproved` to `false` until counsel reviews it again.
- `buildForm14A(Form14AInput)` returns the `Form14A` document model (title block, notice to defendant, claim paragraphs, signature block). `renderForm14AText` renders it as plain text (`draft.body`) and `renderForm14ADocx` as Word (PRI-31, see "Certified draft download"). Fixed lines of the shell (`COURT_FILE_LINE`, `SIGNATURE_LINES`, …) are shared constants so every renderer prints the same words; a new format (e.g. PDF) is another renderer of the same model.
- Statutes come from `Form14AInput.template`; there is no statutes input, so model output can't add one. Relief and material facts are used as given: gaps arrive already written as bracketed placeholders (`[DATE TO BE CONFIRMED]`). The signature block has no name or LSO fields: the shell is never signed.
- `Form14AInput.simplified` (Rule 76) is decided by the caller; its default is an open decision.
- Output is deterministic (`\n` line endings, no clock or locale). Golden files in `src/test/resources/drafting/form14a/` pin it (and `form14a-docx/` the DOCX text and layout); after an intended change, run the tests with `UPDATE_GOLDEN=true` and review the diff. Golden inputs are synthetic.
- `Form14A.toString()` and `Form14AInput.toString()` leave out client data. Keep it that way.

## LLM client and draft analysis

`llm/` (transport) and `drafting/DraftPrompt.kt`, `DraftAnalysis.kt`, `DraftAnalysisGenerator.kt` (PRI-11).

- Call `DraftAnalysisGenerator.generateDraftAnalysis(DraftingIntake(clientName, matterType, answers), template)` from the worker (it blocks). It returns `DraftAnalysisResult` (`analysis`, `model` as served, `provider` when the server reports it, `promptVersion`, `templateVersion`): store all of them with the draft. Failures throw `LlmException(error)`; `error.code` is `invalid_output`, `timeout`, `rate_limited`, or `provider_error`, safe to log and to use as a job error code.
- Only invalid output is retried here: once, with the assistant's answer and the problems fed back, then `invalid_output`. Timeouts, 429, and provider errors are not retried here; the job queue's backoff does that.
- Validation never trusts the provider: JSON, then `src/main/resources/drafting/draft-analysis.schema.json` (networknt validator; the same document goes out as `response_format`), then the drafting rules in `draftingRuleProblems`: no blank text (element notes excepted), nothing that looks like a case citation (`citesCase`), no Act, statute citation, or regulation outside the template's statutes and relief (`namesStatuteOutside`). Keep the schema to keywords strict structured output accepts (no `minLength`); check anything else in code.
- The prompt (`buildDraftPrompt`) holds only template content and intake facts: the client's name as plaintiff, the core fields on their own lines (Defendant(s), When it happened, the account last; "Others involved" and "Outcome sought" only when asked), then every other answer under the wording stored with the submission (`DraftingIntake.questions`, PRI-66): snapshot order, a `Section:` line when the section changes, choice values by their choice label, group entries by their field labels, unanswered questions "not stated", keys missing from the snapshot last under `humanize(key)`. Rule (5) of the system prompt covers the question wording too: it is client data, not instructions. Never contact details or IDs. Any change to the prompt text means bumping `PROMPT_VERSION`; snapshots in `src/test/resources/drafting/prompt/` catch unplanned changes (`UPDATE_GOLDEN=true`, then review the diff).
- Gaps (prompt v4, PRI-55): every gap is both listed in `gaps` and placed as a bracketed placeholder in `materialFacts` or `relief`. That includes facts given only vaguely (a described but unnamed party, an approximate date, a vague location, an unidentified hazard): the client's words stay and the placeholder follows them. A fact given in full gets no placeholder. Examples in the prompt must not come from an eval fixture or contain a date, amount, or name: the invented-facts check treats the whole prompt as source, so such an example would hide an invented fact.
- Code outside `llm/` uses `LlmClient`, never a vendor SDK. `OpenAiCompatibleLlmClient` posts to `{LLM_BASE_URL}/chat/completions` with the `llm` Micronaut HTTP client (read timeout `LLM_TIMEOUT`). Switching OpenRouter ↔ vLLM/Ollama/other is config only (`LLM_BASE_URL`, `LLM_MODEL`, `LLM_API_KEY`).
- OpenRouter is detected by host. Only then is the `provider` object sent: `only` + `allow_fallbacks: false` from `LLM_PROVIDERS`, and `zdr: true` + `data_collection: deny` when `LLM_REQUIRE_ZDR` (default true). Outside the `dev` and `test` environments (so in the API and the worker), startup fails without `LLM_MODEL`, or with OpenRouter unless ZDR is required and at least one provider is pinned (`llmSettingsProblems`).
- Logs: one `llm call` line per request (model, provider, generation ID, token counts, cost, latency, or the error code and exception class) and one `draft analysis attempt` line per attempt (valid, problem count). Never messages, output, validation problems (they quote output), or provider error bodies. `LlmMessage`, `LlmCompletion`, `DraftingIntake`, and `DraftAnalysis` keep content out of `toString`.
- `LLM_REASONING_EFFORT` (`llm.reasoning-effort`) sets reasoning for models that reason: OpenRouter's `reasoning.effort`, `reasoning_effort` elsewhere. Run production with the setting the model was evaluated with. `LlmCompletion` carries `usage` (tokens, cost) and `generationId`.
- Tests: `FakeLlmServer` (test support) is the mocked OpenAI-compatible server. To exercise OpenRouter's request shape against it, set `llm.base-url` to OpenRouter and `micronaut.http.services.llm.url` to the fake (see `OpenAiCompatibleLlmClientTest`).

## Draft generation

`drafting/DraftController.kt`, `DraftQueries.kt`, `DraftGeneration.kt`, `DraftAssembly.kt` (PRI-29). Any signed-in firm user (the guard's `DRAFT` row is not lawyer-only).

- `POST /submissions/:id/draft` `{ placeOfTrial?, simplified }` → 202 `{ draftId, version }`, through the guard (`authorized` or `drafted`, `authorizationExists`). `simplified` (Rule 76) is required: no default until the open decision is settled. In the guard's transaction it inserts the next version as `queued` (with `place_of_trial` and `simplified`, which the job reads, since jobs carry no payload), enqueues `draft_generation`, and records `draft_requested` (entity `draft`, metadata `submissionId`, `draftVersion`). If a draft is already `queued` or `running`, it returns that one and writes nothing.
- The job: marks the draft `running`, loads the intake and the template (`MatterTemplateSelector.forDrafting`), calls `DraftAnalysisGenerator`, builds the Form 14A with `draftForm14AInput`, then in one transaction (submission locked, then draft) saves analysis, the Form 14A `document` (JSON) and its text `body`, model, provider, prompt and template versions, sets `completed`, and applies `DRAFT_COMPLETED` (system actor, metadata `draftId`, `draftVersion`; that event is the only one).
- `draftForm14AInput`: the client is the plaintiff, `CoreFields.OPPOSING_PARTIES` are the defendants, relief falls back to the template's standard relief when the model gives none. Every gap ends up as a placeholder in the body: a gap that no placeholder names is appended as `[FACT TO OBTAIN: <gap>]` after the material facts (`unplacedGapPlaceholders`). A placeholder names a gap when it holds all the gap's words (4+ characters, boilerplate ignored), or when it shares one of them and is the only placeholder in a relief item or material fact whose words hold the rest (`General damages for personal injury [AMOUNT TO BE CONFIRMED]` places "Amount of general damages for personal injury", PRI-56). When in doubt it adds the placeholder.
- Failures: LLM errors become `JobFailedException(<LLM code upper-cased>)` (`TIMEOUT`, `INVALID_OUTPUT`, `RATE_LIMITED`, `PROVIDER_ERROR`) and retry with the queue's backoff; `onFailed` sets the draft `failed` with the job's error code. `TEMPLATE_NOT_APPROVED`, `UNSUPPORTED_MATTER_TYPE`, and `SUBMISSION_STATE_CHANGED` (the submission left `authorized`/`drafted` while the model ran, e.g. reopened for conflicts) fail the draft at once. On failure only the draft changes; a new request then makes the next version.
- Idempotent: a `completed` or `failed` draft's job does nothing.
- `GET /drafts/:id`: `DraftDetail` with `analysis`, `factsToObtain` (the gaps), and `body` headed by `DRAFT_LABEL` until certified (the stored `draft.body` has no label; the DOCX has none because only certified drafts download). 403 for another firm's draft.
- `GET /submissions/:id/drafts`: `DraftSummary` items newest version first, keyset on the version (`limit`, `cursor`). Metadata only.
- `DraftAnalysis` and its nested types are `@JsonInclude(ALWAYS)`: the stored analysis must keep empty notes and lists to read back.
- Tests: `DraftGenerationIntegrationTest` (HTTP and the handler run directly) with `FakeLlmServer`; retries until the draft fails are in `EndToEndWorkflowIntegrationTest`; `DraftAssemblyTest` for the pure assembly. Tests that draft set `drafting.require-approved-templates=false`.

## Draft certification

`drafting/CertifyController.kt` (PRI-30): the lawyer gate before download (F9, LLD §8.4).

- `POST /drafts/:id/certify` `{ factsVerified, lawConfirmed, lawyerName, lsoNumber }` → 200 `{ draftId, version, submissionId, status, certification }` (`CertificationSummary`: id, lawyerId, profile `lawyerName`, `lsoNumber`, `certifiedAt`). Through the guard (`CERTIFY`): lawyers only, `drafted` only, the latest completed draft only (any newer version, whatever its status, is 409 `INVALID_STATE`, as is a draft that isn't `completed`), no `decline`.
- Body preconditions (422 `PRECONDITION_FAILED`, all together): both attestations `true` (missing, `null`, or `false` fail), `lawyerName` present (not stored: the profile's name is shown), `lsoNumberMatches`. The attestations are bound as `Boolean?` so a missing one is 422, not 400. Their meaning (prototype wording) is in `CertifyRequest`'s KDoc.
- It inserts `certification` with the profile's LSO number and applies `CERTIFY` through the state machine; its `draft_certified` event (entity `submission`, metadata `certificationId`, `draftId`, `draftVersion`) is the only event. After it the submission is `certified`, so `POST /draft` and a second certify are 409 by the matrix, and `GET /drafts/:id` drops the DRAFT label.
- Tests: `CertifyIntegrationTest`. `Fixtures.draft(submission, version, status)` makes a `completed` draft with synthetic output that reads back (analysis, `Fixtures.draftDocument()`, and its rendered body).

## Certified draft download

`drafting/DownloadController.kt` and `drafting/Form14ADocx.kt` (PRI-31): the certified Statement of Claim as a Word file (F9, LLD §6.3). Any signed-in firm user.

- `GET /drafts/:id/download` → 200 with the DOCX streamed in the body (`Content-Disposition: attachment`, `Cache-Control: no-store`). Nothing is stored or linked, so there is no URL to expire. Through the guard (`DOWNLOAD`): `certified` only, and `draftCertified` (another version of the submission is 422 `PRECONDITION_FAILED` on `draft`).
- The filename is `docxFilename(submissionId, version)`: `statement-of-claim-<submission id>-v<version>.docx`. Never a client name.
- Every download writes one `draft_downloaded` event (entity `draft`, metadata `submissionId`, `draftVersion`) in the guard's transaction. Downloading changes no status.
- It renders `draft.document`, the `Form14A` stored as JSON when the draft completed (`0007-draft-document.sql`), never the current template: the file is what the lawyer certified even after a template changes. Drafts completed before that changeset have no document and can't be downloaded (development data only; the check constraint is `NOT VALID` for them).
- `renderForm14ADocx` (Apache POI XWPF): Times New Roman 12 pt, US Letter, one-inch margins. Each non-blank line of `renderForm14AText` is one DOCX paragraph with the same words; layout comes from alignment and indents, with a tab after paragraph numbers and relief letters. Numbers and letters are literal text, not Word list numbering, so they match the body. The lawyer block stays blank. No DRAFT label. Each text, tab, and break is its own run (mixing them in one run can reorder them in the XML).
- POI logs through log4j-api, routed to logback by `log4j-to-slf4j`.
- Tests: `Form14ADocxTest` reads the DOCX XML with `DocxXml` (no POI) and compares it with the Form 14A golden files line for line; `DownloadIntegrationTest` covers the endpoint. CI can't open the file in Word or LibreOffice: after a layout change, convert the golden cases with headless LibreOffice (e.g. in an `alpine` container with `libreoffice-writer`) and look at the result.

## Drafting evals

`evals/` and `src/test/kotlin/.../evals/` (PRI-15): the suite that chose the production model and now guards it. See `evals/README.md`.

- `./gradlew runEvals --args="..."` runs synthetic fixtures (`evals/fixtures/`) through `DraftAnalysisGenerator` and the Form 14A shell for each model, checks every output (schema, invented facts, case citations, statutes, gap detection), and writes a Markdown report. It exits 1 when the production model misses a threshold. Only it may turn ZDR off and leave providers unpinned (synthetic data only).
- Thresholds (`Thresholds` in `EvalReport.kt`, agreed before any run): 0 invented facts, ≥95% schema-valid after retry, ≥90% gap detection. Don't change them without saying so in the PR.
- Responses are saved in `evals/responses/` (gitignored) and reused for the same request, so re-scoring is free; a new `PROMPT_VERSION` means new calls. Any prompt change needs an eval run before merge, and its report in `evals/reports/`.
- The checkers are unit-tested in `./gradlew test`; the live runner never runs per PR (`.github/workflows/evals.yml`: weekly and by hand, key from the `OPENROUTER_API_KEY` secret).
- `LLM_MODEL` defaults to `google/gemma-4-31b-it` (prompt v4, reasoning off), pending counsel review of `evals/golden/pending-review/`. Production pins `LLM_PROVIDERS=Parasail,Makora,Friendli` (strict ZDR; US-based).
- Status 2026-12-09 (PRI-55): prompt v4 passes every threshold on the full suite, 16 fixtures × 3 runs (`evals/reports/2026-12-09-prompt-v4.md`): 0 invented facts, 100% schema-valid, 100% gap detection. The invented-facts check skips all-caps words in `gaps` when looking for names (a gap written in placeholder style); dates and amounts there are still checked.
- Prompt v5 (PRI-66) labels answers with the stored question wording. It has no eval run yet: run the suite before relying on it in production. The fixtures carry a `questions` snapshot in v2's wording (v1's wording for the few keys only v1 asked).

## Testing

- Unit tests for pure logic (matching, Form 14A assembly, state machine, guard).
- Integration tests with Testcontainers: Postgres, MinIO (storage), ClamAV (scanner; `clamav/clamav-debian` pinned by digest in `ClamavIntegrationTest`, about 20s to start). MinIO no longer publishes images on Docker Hub: tests use Chainguard's build pinned by digest (`MINIO_IMAGE` in `support/TestStorage.kt`), and `compose.yaml` its `latest`. CI pulls these images (and builds the Firebase emulator) while Gradle compiles: keep the digests in `.github/workflows/ci.yml` in step with the tests'.
- Test classes run in parallel JVMs (`maxParallelForks` in `build.gradle.kts`, half the CPUs). Each JVM starts one Postgres (`TestPostgres` in `support/TestDatabase.kt`) and, if needed, one MinIO (`TestStorage`). Never start your own Postgres or MinIO container in a test: take `TestPostgres.migratedDatabase()` (a fresh database cloned from a template migrated once per JVM; seed the P0 firm yourself if you need it) and pass `database.properties()` to Micronaut, or `TestPostgres.emptyDatabase()` for migration tests. Give each class its own bucket name with `TestStorage.properties(bucket)`. Nothing is shared between classes, so tests may still assume a database of their own.
- Because JVMs run side by side, nothing may depend on a fixed port (`application-test.properties` sets `micronaut.server.port=-1`), a file outside `build/`, or global state across processes.
- Don't repeat another test's checks. The guard's checks (role, firm, status matrix, decline, stored-state preconditions) live only in `GatedEndpointGuardIntegrationTest`; firm isolation across every endpoint and the full flow live in `EndToEndWorkflowIntegrationTest`. An endpoint's own test covers its handler and body preconditions.
- `EndToEndWorkflowIntegrationTest` (PRI-32, `workflow/`) drives the LLD §11 scenarios through public HTTP endpoints and a real `JobWorker` running every `JobHandler`, with MinIO, the fake scanner, and `FakeLlmServer`. Only firms and users are written directly. Each step asserts status, conflict status, and the submission's full audit trail (`Matter.expect`), and every test asserts the captured logs hold no client data. All intakes share the P0 firm's conflict list, so each scenario names random parties (`partyName()`). Add a scenario there when a new step joins the flow.
- Status and guard rules use table-driven tests that mirror the matrix below.
- CI never calls a live LLM. Use a mocked OpenAI-compatible server. The eval suite and model comparison (PRI-15) is the only thing that calls real models, with synthetic fixtures only, and it runs on demand or nightly.
- CAPTCHA and the malware scanner have fakes for local and CI use; the CAPTCHA fake (`CAPTCHA_PROVIDER=test`) refuses to run in production.
- Tests that touch logging assert that no client data appears in the output.

## Submission status

`new` → `triage` (assign) → `conflict_review` (accept) → `authorized` → `drafted` → `certified`, or `declined`.
A re-check that finds a new unresolved match moves `authorized` back to `conflict_review`.

Conflict status: `pending`, `clear`, `review_needed`, `resolved`, `failed`.

### State machine

`submission/SubmissionStateMachine.kt` (PRI-18) is the only writer of `submission.status`.

- `transition(status, event)` is the pure rule: it returns the new status or throws 409 `INVALID_STATE`. Events: `ASSIGN`, `ACCEPT`, `DECLINE`, `AUTHORIZE`, `REOPEN_FOR_CONFLICTS`, `DRAFT_COMPLETED`, `CERTIFY`. Decline is allowed from `new`, `triage`, and `conflict_review` only (decline after authorization is an open decision).
- Apply a transition with the `SubmissionStateMachine` bean, passing the transaction's `DSLContext`: `assign(tx, actor, id, assigneeId)`, `decline(tx, actor, id, reason)`, or `apply(tx, actor, id, event, metadata)` for the rest. It locks the row (`FOR UPDATE`), checks the transition, updates the status, and writes **exactly one** audit event (entity `submission`, metadata `fromStatus`, `toStatus`, plus yours).
- That event is the audit record for the action (`submission_authorized`, `draft_completed`, `draft_certified`, …). Don't record a second one; pass IDs such as `authorizationId`, `draftId`, or `certificationId` as `metadata` instead.
- The row is looked up within `actor.firmId` (another firm's submission is 404 there). Controllers call `fetchFirmOwned` first so it is 403.
- Assign accepts only an active user of the same firm (422 `VALIDATION_FAILED` on `userId` otherwise, also for other firms' users, so their existence isn't revealed).
- A declined submission stores `decline_reason` (Postgres enum `decline_reason`; the database requires it exactly when status is `declined`). The code list is provisional until Product confirms it.
- Triage endpoints (`submission/TriageController.kt`): `POST /submissions/:id/assign` `{ userId }`, `/accept`, `/decline` `{ reasonCode }`. Any signed-in firm user; they return `{ id, status, assignedTo, declineReason }`.
- Tests may set `status` directly through `Fixtures.submission(firm, status)`; production code never does.

### Submission queue and detail

`submission/SubmissionController.kt` and `SubmissionQueries.kt` (PRI-20). Any signed-in firm user.

- `GET /submissions`: the firm's submissions, newest first (`created_at DESC, id DESC`), keyset-paginated (`limit` 1–100, default 25). Filters `status`, `conflictStatus`, `assignedTo`, `matterType`, combinable. Items are summaries only (`SubmissionSummary`): never answers or other intake content.
- `GET /submissions/:id`: `SubmissionDetail` with client info, answers, attachments (metadata and `scanStatus`, never `storage_key` or URLs), all conflict matches (superseded ones carry `supersededAt`) with the matched record (`ConflictRecordSummary`: name, relationship, file number, matter status, responsible lawyer; the entry's current values, also once soft-deleted, PRI-53), the latest authorization, and draft metadata (no draft text; `certifiedAt` once certified).
- The list query (`listQuery`) must keep using `submission_firm_created_idx` / `submission_queue_idx`; `SubmissionQueuePlanIntegrationTest` checks it with EXPLAIN. Re-run it if you change the query or those indexes.
- Both carry `recheckNeeded` (PRI-25, see "Conflict check"). The list reads the firm's `conflict_list_updated_at` once per page instead of joining `firm`, so the query plan is unchanged.

### Firm users

`users/UserList.kt` and `UserController.kt` (PRI-52): the assignee picker for triage. Any signed-in firm user.

- `GET /users`: the firm's active users as `FirmUserView` `{ id, name, role }` (never email or LSO number), by `lower(name), id`, keyset-paginated (`limit` 1–100, default 25). The cursor holds only the last user's ID, as in `GET /conflicts`; its position is read within the firm whatever the user's status, so disabling a user between pages doesn't break the next page.
- `assignableUser(firmId)` is the one definition of "can be assigned" (same firm, `status = active`, `disabled_at IS NULL`). Both this list and `SubmissionStateMachine.assign` use it: change it there, never in one place only.
- Tests: `UserListIntegrationTest`. `Fixtures.lawyer`/`staff` take an optional `name`.

### Status-to-endpoint matrix (LLD §9.2)

| Endpoint | conflict_review | authorized | drafted | certified | declined |
| -- | -- | -- | -- | -- | -- |
| POST /submissions/:id/conflicts/:matchId/resolve | ✅ | ❌ | ❌ | ❌ | ❌ |
| POST /submissions/:id/authorize | ✅ | ❌ | ❌ | ❌ | ❌ |
| POST /submissions/:id/draft | ❌ | ✅ | ✅ (new version) | ❌ | ❌ |
| POST /drafts/:id/certify | ❌ | ❌ | ✅ | ❌ | ❌ |
| GET /drafts/:id/download | ❌ | ❌ | ❌ | ✅ | ❌ |

`new` and `triage` allow none of these. ❌ returns 409 `INVALID_STATE`.

### Gated endpoint guard

`guard/GatedEndpointGuard.kt` and `guard/GatedEndpoint.kt` (PRI-26). Every gated endpoint (resolve, authorize, draft, certify, download) runs its handler through `guard.run(user, GatedEndpoint.X, id, preconditions) { ctx -> ... }`; never re-implement these checks in a controller.

- `GatedEndpoint` holds the rules as data: `allowedStatuses` (the matrix above), `lawyerOnly` (resolve, authorize, certify), the stored-state `preconditions` from LLD §9.1, `targetsDraft` (certify and download take a draft ID; the guard finds its submission), and `latestCompletedDraftOnly` (certify: the path's draft must be `completed` and the submission's newest version, else 409 `INVALID_STATE`, checked with the status). Change the matrix there, and in `GatedEndpointMatrixTest`.
- `run` opens one transaction and locks the submission `FOR UPDATE` until it ends, then checks: lawyer role (403) → firm (404 missing, 403 other firm) → status, then the latest-completed-draft rule where set (409 `INVALID_STATE`) → any current (non-superseded) match resolved as `decline` (409 `MATTER_DECLINED`) → preconditions (422 `PRECONDITION_FAILED`, all failures together as `fields`) → handler. 401 comes earlier, from Micronaut Security.
- The handler gets a `GuardContext` (`tx`, `user`, the locked `submission` record, `draftId`). Write the change, the audit event, any status transition (state machine), and any job with `ctx.tx`, so they commit together or not at all. Return the response from the handler; don't open a second transaction.
- Built-in preconditions (`Preconditions`): authorize needs `conflictCheckCompleted` (not `pending`/`failed`) and `allMatchesResolved` (current matches); draft needs `authorizationExists`; download needs `draftCertified` (the draft in the path). Body preconditions are the endpoint's: pass them as `preconditions`, e.g. `Preconditions.lsoNumberMatches(body.lsoNumber)` and `Preconditions.lawyerNamePresent(body.lawyerName)` (both required for authorize and certify; the LSO number is compared with the profile, the name only checked present), the resolution value for resolve, `Preconditions.attested(field, value)` for each of certify's two attestations. Field errors name the field, never echo the value.
- Body shape errors (missing JSON, wrong types) stay 400/422 `VALIDATION_FAILED` from binding and bean validation, before the guard runs. Content rules that the LLD lists as preconditions go through the guard as 422 `PRECONDITION_FAILED`.
- Why the lock matters: a handler that inserts a row referencing the submission (FK key-share lock) and then transitions it would deadlock with a concurrent request without it. With it, the second request waits and then sees the first one's result (usually 409). The conflict check job locks the same row, so it serializes with gated requests too. A gated handler must not lock the firm row (the job's order is firm, then submission).
- Tests: `GatedEndpointGuardIntegrationTest` drives the guard over HTTP through the test-only `GatedTestEndpoints` (`POST /test/gated/{endpoint}/{id}`). Real endpoints test their own handler and body preconditions; the guard's checks are already covered.

## Open decisions (don't settle silently)

Flag these in the PR if a ticket runs into them:

- Whether decline is allowed after authorization — PRI-18
- HEIC uploads — PRI-23
- Who can edit the conflict list (and import) — PRI-19, PRI-24
- Rule 76 simplified-procedure default — PRI-10, PRI-29 (`POST /draft` requires the lawyer to send `simplified`; no default until decided)
- Form 14A notice text: ported from the prototype, pending counsel review — PRI-10
- PDF output in addition to DOCX — PRI-31
- Retention period for declined submissions
- Fuzzy matching beyond token overlap — PRI-9
- Which firm a sign-up joins: in P0 every sign-up joins the single P0 firm; choosing a firm at sign-up is deferred to multi-firm — PRI-62
- Whether the PI templates should list the Limitations Act, 2002: until they do, the limitation assessment can't name it (statutes come only from the template) — PRI-10, PRI-11

External blockers (build against fakes until resolved): counsel review of the PRI-15 model's drafts (`evals/golden/pending-review/`), CAPTCHA keys, Canadian hosting and object storage, counsel review of the PI template and Form 14A shell.

## Ticket map (M1 backend)

| Area | Tickets |
| -- | -- |
| Foundation | PRI-7 scaffold · PRI-8 schema · PRI-12 audit log · PRI-13 auth · PRI-14 job queue · PRI-62 self sign-up · PRI-63 sign-up approval |
| Intake | PRI-17 intake endpoint · PRI-22 CAPTCHA/rate limits · PRI-23 attachments · PRI-27 malware scan · PRI-66 core fields and stored question wording |
| Triage and queue | PRI-18 state machine/triage · PRI-20 submission list/detail · PRI-52 firm user list (for M2's PRI-45) |
| Conflicts | PRI-9 matching engine · PRI-19 conflict list · PRI-24 Excel import · PRI-25 check job/re-run |
| Lawyer gates | PRI-26 guard · PRI-28 resolve/authorize |
| Drafting | PRI-10 templates/Form 14A · PRI-11 OpenAI-compatible LLM client · PRI-29 draft generation · PRI-15 evals and model comparison |
| Certify and download | PRI-30 certify · PRI-31 DOCX download |
| Cross-cutting | PRI-21 observability · PRI-32 end-to-end tests · PRI-16 deployment |
