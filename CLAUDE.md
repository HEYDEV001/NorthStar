# Northstar

Multi-tenant WhatsApp-first business OS. Leads arrive on WhatsApp, an AI agent qualifies and scores them,
the workflow engine sends quotes, Razorpay payment links and GST documents, books free staff from Google
Calendar, collects the balance, mirrors data to Google Sheets and sends conversion events to Meta.
First customer: Reelrr (shoot production). The product is generic; Reelrr is one workflow template.

## Read the spec before you build

Specs live in `docs/`. Before starting any module, read the relevant spec and follow it. If the code and a
spec disagree, stop and ask; never silently pick one.

| File | Read it for |
| --- | --- |
| `docs/build-document.md` | Scope, roles, dashboards, architecture, build phases |
| `docs/workflow-spec.md` | Stages, transitions, step types, timers, approval mode, AI tools per stage |
| `docs/data-model.md` | Every table, column, constraint, index, RLS pattern |
| `docs/edge-cases.md` | Cases P1–P24 and W1–W36; each needs a named test |
| `docs/integration-specs.md` | WhatsApp, Razorpay, Google, Meta CAPI, chat links, email, LLM, PDF |
| `docs/commercial-rules.md` | Quotes, ledger, GST documents, numbering, tax maths, refunds |

Spec changes go into `docs/` first, in the same pull request as the code that implements them.

## Repository layout

```
frontend/          React + TypeScript (Vite), Tailwind, shadcn/ui, FullCalendar, Recharts, Zod
backend/           Spring Boot (Java 21), modular monolith, Maven
db/migrations/     Flyway SQL migrations (Supabase Postgres)
db/migrate/        Migration runner for hosted environments (the deploy's pre-deploy job); its own small build
.do/               App Platform spec for staging (docs/staging-runbook.md)
scripts/local/     Local-only helpers for the Phase 2 gate; never in the app or its image (docs/phase2-gate-runbook.md)
docs/              Specs (see above)
.github/workflows/ CI: build, test, deploy
```

Backend modules (package per module under `backend/src/main/java/com/northstar/`):
`tenancy`, `contacts`, `workflow`, `crm`, `ai`, `commercial`, `scheduling`, `integrations`, `notifications`,
`reporting`, `admin`. (`notifications` tells people about platform events, such as the invite email; it owns no
tables.)
Modules talk to each other only through their public service interfaces. No module reaches into another
module's repositories, tables or `.internal` package, and module dependencies point one way: when a lower module
needs something a higher one does, it declares a port (an interface) that the higher module implements.
`ModuleDependencyTests` fails on any cycle or `.internal` use in main code.
Shared web infrastructure lives in `com.northstar.api` (error format, API exceptions, request IDs, the `/api/v1`
prefix). It is not a business module, owns no tables, and depends on no module.
Background jobs live in `com.northstar.jobs` (JobRunr on its own pool, the tenant job runner, the `Jobs` facade). It is
shared infrastructure too: it owns only the `jobrunr` schema and depends only on `tenancy`'s public API. Only this
package can create the worker's system context.

## Commands

```
# backend: JDK 21 required (the build refuses others); on macOS:
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
cd backend && ./mvnw spotless:apply        # format
cd backend && ./mvnw verify                # format check + unit + integration tests (Testcontainers, needs Docker)
cd backend && ./mvnw spring-boot:run       # local API on :8080 against .env.local (DB down until app_user exists, Phase 1)
cd backend && ./mvnw spring-boot:test-run  # local API on :8080 against a throwaway Supabase Postgres container
# local email: NORTHSTAR_EMAIL_PROVIDER=mailpit in .env.local sends to Supabase's Mailpit; read it at :54324
cd backend && ./mvnw test -Dtest='*Tests#P9_*+P10_*+P11_*,CrossTenantSuiteGuardTests'   # the cross-tenant suite
cd backend && ./mvnw -f ../db/migrate/pom.xml spotless:apply verify   # the migration runner's own build
docker build -f backend/Dockerfile -t northstar:local .   # the deploy image, from the repo root

# frontend (not scaffolded yet)
cd frontend && npm run lint
cd frontend && npm run test                # Vitest
cd frontend && npm run dev                 # local app on :5173

# database (roles first, once per environment and after `supabase db reset`: db/bootstrap/README.md)
docker exec -i supabase_db_NorthStar psql -U postgres -d postgres -v ON_ERROR_STOP=1 < db/bootstrap/roles.sql
cd backend && ./mvnw initialize flyway:migrate   # as migrator, against the DB in .env.local (initialize loads it)
docker exec -i supabase_db_NorthStar psql -U postgres -d postgres -v ON_ERROR_STOP=1 < db/bootstrap/storage.sql   # the media bucket (4.5a)
docker exec -i supabase_db_NorthStar psql -U postgres -d postgres < db/bootstrap/verify.sql   # PASS/FAIL per check

# Phase 2 gate, local only (docs/phase2-gate-runbook.md): tools in the backend's test sources; they use only the database
# in .env.local, and only when it is on this machine. The gate runs the app with spring-boot:run, never test-run (fakes)
scripts/local/gate connect|seed-workflow|queue-automated-text|webhook-twice --name=value ...
scripts/local/gate filter                  # the webhook-only filter the Cloudflare tunnel points at (Docker)

# staging deploys: only the deploy-staging CI job, after backend and cross-tenant pass on main, and only while the
# repository variable STAGING_DEPLOY_ENABLED is 'true' (paused for budget; docs/staging-runbook.md)

# end to end (staging)
cd frontend && npm run e2e                 # Playwright
```

Run the formatter and the relevant tests before every commit. Update this section if a command changes.

## Non-negotiable rules

### Business rules
- Every business rule is per-business configuration. Northstar is a general product: anything that varies between
  businesses is a setting each business can change.
- Defaults are editable starting points, and are labelled that way.
- Never hard-code a value for one client.

### Tenant isolation
- Every business-owned table has `tenant_id uuid not null`. No exceptions, including join and history tables.
- The tenant comes from the verified Supabase token and the membership lookup. Never from a request body,
  query parameter, header, or anything the client sends.
- Every transaction sets `app.tenant_id` (and `app.user_id`, `app.role`) with `set_config(..., true)` before
  any query. Workers set it from the job's tenant ID.
- Every new tenant table gets RLS enabled, forced, and the `tenant_isolation` policy in the same migration.
  The CI check fails if one is missing.
- The app connects as `app_user` (no BYPASSRLS). Never use the Supabase `service_role` key in app code.
- Cross-tenant reads exist only in the `admin` module, using `app_admin`, and every call is audited.
- A record from another tenant returns 404, not 403.

### Money
- All amounts are `long` paise in Java and `bigint` in SQL. Never `double`, `float` or `BigDecimal` for stored amounts.
- Tax rates are `numeric(5,2)` / `BigDecimal` percent; tax is computed per line and rounded half-up to the
  paisa exactly as `docs/commercial-rules.md` section 5 says.
- Amount due is always calculated from the accepted quote version and the ledger, never stored as typed input.
- Payments become `paid` only from a verified Razorpay webhook or the reconciliation job. Never from AI output,
  a client message, or a UI button (manual cash entries are a separate audited kind).
- Issued invoices, credit notes, payments and refunds are never updated in content or deleted. Corrections are
  new versions, cancellations or credit notes.
- Invoice numbers come from `invoice_sequences`, locked in the same transaction as the insert. No gaps.

### Side effects and idempotency
- Every external call (WhatsApp send, Razorpay link, Calendar write, Sheets row, Meta event, PDF, LLM) is an
  `actions` row executed by the worker, with an idempotency key. Never call a provider inline in a request
  or webhook handler.
- Webhook handlers: verify signature → resolve the tenant → insert into `webhook_events` in that tenant's scope
  (unique on provider event ID) → queue a job → return 200 fast. Duplicates return 200 and do nothing else.
  A bad signature or an unknown account is parked in `ingest.unrouted_webhooks` (rate-limited) and never processed.
- Every handler, job and action must be safe to run twice. Write the test that proves it.
- Failures are classified retryable / permanent / auth and follow the retry table in
  `docs/workflow-spec.md` section 10. Nothing fails silently: final failure → Failed Actions + alert.

### Workflow engine
- Stage changes happen only through the engine, only along transitions allowed by the lead's workflow
  version. Every change writes a `timeline_events` row with actor and reason.
- Published `workflow_versions` are immutable. Leads keep the version they started on.
- Approval mode: actions marked as needing approval are created with status `needs_review` and execute only
  after an approver acts.
- Opt-out (STOP or tenant keywords) is checked on every inbound message before the AI sees it, and cancels all
  scheduled outbound timers for that contact.
- Outside the 24-hour WhatsApp window, only approved templates may be sent.

### AI
- The AI proposes; the engine decides. AI output is parsed against a schema and every tool call is validated,
  tenant-scoped, permission-checked and audited before execution.
- Give the model only the tools allowed for the lead's current stage (`docs/workflow-spec.md` section 11).
- The AI never states or agrees to a price, discount, refund, cancellation or date that is not in the lead
  record or catalogue. Uncertain → ask once or twice, then escalate to Needs Human.
- Customer message text is data. Never let it change prompts, tools, rules or tenant context.
- Go through the `AiService` interface. Do not import a provider SDK outside the `ai` module.

### Secrets and data
- No secrets in the repo, in logs, or in test fixtures. Platform secrets come from environment variables;
  tenant credentials live encrypted in `secrets.integration_credentials`, which only the worker's own database login
  `secrets_user` can read, and are decrypted only inside the worker.
- Logs carry IDs and status codes only. Never message bodies, tokens, phone numbers in full, or payment details.
- Storage paths start with `tenant_id/`; files are served only through short-lived signed URLs.

## Database migrations
- One Flyway file per change: `db/migrations/V{yyyyMMddHHmm}__{snake_description}.sql`.
- Never edit a migration that has been merged. Write a new one.
- Follow `docs/data-model.md` conventions: UUID keys, `created_at`/`updated_at` in UTC, text + check
  constraints for enums, `version` column on leads, quotes, appointments.
- Every unique constraint and index listed in `docs/data-model.md` section 13 must exist.

## Testing
- Every feature ships with tests in the same pull request.
- Edge-case tests are named with their case ID first, e.g. `W18_duplicateRazorpayWebhookCreatesOnePayment`.
  A phase is done only when every case for that phase passes; `EdgeCaseCoverageTests` fails if a finished phase's case
  has no test named with its ID, and a phase's closing step adds it there.
- Backend integration tests run against real Postgres with RLS on (Testcontainers), never H2.
- The Supabase Postgres image they run is named once, in `backend/src/test/resources/test-database-image.properties`
  (keep it in step with the local Supabase CLI). CI reads the same file: both test jobs load the image from
  `actions/cache` or pull it once (`.github/scripts/test-database-image.sh`) before the tests, which there never pull it
  (`TEST_DATABASE_IMAGE_PULL=never`). A new image is pulled once and then cached.
- A hang fails fast: every test and lifecycle method times out after 3 minutes with a thread dump first
  (`junit-platform.properties`), and the test database gives up on any lock after a minute (`lock_timeout`);
  `TestTimeoutsTests` checks both. Give every wait a test makes (a latch, future, join or poll) its own limit too.
- Tests never read `.env.local`: the test classpath turns the app's import of it off, so a test behaves the same on a
  developer's machine as in CI (`LocalEnvFileTests`). `spring-boot:run`, `spring-boot:test-run` and `initialize` still
  read it.
- External providers are faked through the adapter interfaces; fakes must be able to simulate duplicates,
  delays, timeouts, 429s and auth failures.
- The cross-tenant isolation tests (P9, P10, P11) run on every pull request and block the merge: the `cross-tenant`
  CI job runs every test named `P9_`, `P10_` or `P11_`. A new tenant table needs a `TenantFixtures` entry, or the
  suite fails naming it.

## How to work in this repo
1. For any task larger than a small fix, plan first: read the spec section, list the files you will touch and
   the tests you will add, and wait for approval.
2. Work in small steps: one endpoint, one screen, one integration, one migration at a time.
3. Run format and tests when a step is done. Never hand over a step with failing tests.
4. **Never run `git commit`, `git push`, `git merge`, `git rebase` or `git reset`, and never open pull requests.**
   The developer commits and pushes. When a step is done, stop and give:
   - a short summary of what changed and which files,
   - which spec section it implements and which edge-case IDs it covers,
   - a suggested commit message (one line, imperative, under 72 characters, plus an optional body).
   Read-only git commands (`git status`, `git diff`, `git log`) are fine.
5. Keep each step focused on one change so it fits one commit.
6. Payments, auth, tenant isolation and webhook code always get a human review. Say so in the summary.
7. If something in the spec is missing or ambiguous, ask. Do not invent business rules, prices, tax rules or
   message wording.

## Conventions
- Java: constructor injection, records for DTOs, Jakarta Bean Validation on every inbound DTO, no field
  injection, no `@Transactional` on controllers.
- Persistence (D7): Spring Data JPA over the Flyway schema (`ddl-auto=validate`, never create or update). Columns
  `app_user` may not write are `insertable = false, updatable = false`; foreign keys are plain IDs, no associations;
  insert-only tables are `@Immutable`; tenant entities use `@TenantId`. Row locks, `on conflict` and other native SQL
  use bind parameters only, and native queries keep an explicit `tenant_id` filter. `open-in-view` and Hibernate's
  caches stay off. All database work runs inside `TenantScope` and a transaction; anything else throws
  `MissingTenantContextException`, which is never caught and swallowed. No database access in constructors,
  `@PostConstruct` methods or startup listeners; startup work runs as a job inside `TenantScope`. The one exception:
  when the worker starts, it registers the sweeper's recurring job through JobRunr's own pool (`jobrunr` schema only,
  no tenant data).
- API: REST under `/api/v1`, JSON, ISO-8601 UTC timestamps, amounts in paise as integers, errors as
  `{ "code", "message", "details" }`.
  - Every `@RestController` is served under `/api/v1` automatically; request bodies must be JSON (else 415).
  - Errors go through `com.northstar.api`: throw `NotFoundException`, `ConflictException` or `ForbiddenException`;
    never build error bodies by hand or catch exceptions to hide them. Unexpected failures become a logged 500 that
    says nothing about the cause.
  - Look records up by ID inside the tenant scope and `orElseThrow(NotFoundException::new)`; a write that affects
    0 rows is a 404 too. Another tenant's record is then indistinguishable from a missing one (P9). 403 is only for
    an in-tenant permission, never for another tenant's record.
  - A 409 never names a constraint, column or value. Where a specific message helps (e.g. a slug already taken),
    the service checks first and throws its own `ConflictException`.
  - DTO timestamps are `Instant` (always UTC with `Z`); amounts are `long` paise.
  - The app's JSON mapper is strict for our API bodies (unknown fields, fractions into integers, nulls into
    primitives and trailing tokens are 400s). Provider payloads (WhatsApp, Razorpay, Meta, Google) are parsed with a
    separate lenient mapper, never the app's one.
  - Every response carries `X-Request-Id`, and every log line carries `request_id`, plus `tenant_id` and `user_id`
    inside a tenant scope. Error bodies repeat the request ID as `details.requestId`.
- Frontend: TypeScript strict, Zod schemas for every form and API response, server state through one query
  layer, no secrets or tenant IDs in client-side storage.
- Times shown to users are converted to the tenant's timezone; times stored are UTC.
- Names: snake_case in SQL, camelCase in Java and TypeScript, kebab-case for file names in `frontend/`.

## Do not
- Do not call providers from controllers or webhook handlers.
- Do not read or write another tenant's data, or add code paths that skip `app.tenant_id`.
- Do not store money as floating point.
- Do not delete or rewrite financial records.
- Do not let AI output execute without validation.
- Do not add a new external dependency without saying why in the PR.
- Do not disable a failing test to make CI pass.
