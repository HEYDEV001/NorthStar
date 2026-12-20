# Database bootstrap

`roles.sql` creates Northstar's five database roles and makes `migrator` the owner of the `northstar`, `jobrunr`,
`secrets` and `ingest` schemas (`data-model.md` section 12). Since step 2.8a it also installs the `btree_gist`
extension in the `extensions` schema (creating that schema on a database that lacks it), for exclusion constraints
on plain columns; migrations never install extensions. Run it once per environment as `postgres`, before the first
Flyway migration. It is safe to run again, and it puts back any role attribute changed by hand.

| Role | Login used by | Bypasses RLS |
| --- | --- | --- |
| `migrator` | Flyway (`FLYWAY_USER`) | Yes |
| `app_user` | Spring Boot API and worker (`DB_USER`) | No |
| `app_admin` | Northstar admin module, from Phase 8 | Yes, read-only by default |
| `jobrunr_user` | JobRunr's private pool, step 1.10 (`JOBRUNR_DB_USER`) | No; may use only the `jobrunr` schema |
| `secrets_user` | The worker's credential pool, step 2.1b; its login is set only on the worker | No; may use only the `secrets` schema |

`secrets` holds tenant credentials, which only `secrets_user` may read. `ingest` holds webhooks that could not be
routed to a tenant, which only `app_admin` may read. Neither schema has default privileges: each migration grants
exactly what its one role needs.

The roles are created without login. Passwords never go in the repo, in this script or in a migration.

`storage.sql` (step 4.5a) creates the private Storage bucket `media`, where the worker keeps inbound voice notes and
images (`data-model.md` section 12, Storage), with its size limit and allowed types, then prints one `PASS` or `FAIL`
line per check. Run it as `postgres` once per environment, after Storage is up (Storage's own service creates
`storage.buckets`, so it is a file of its own and not part of `roles.sql`), and again after any change to it. It is safe
to run again, and it puts back any setting of the bucket changed by hand. Every line must say `PASS`.

## Local Supabase

Run from the repo root, with `supabase start` running. No local `psql` needed.

```
# 1. Create the roles (again after every `supabase db reset`)
docker exec -i supabase_db_NorthStar psql -U postgres -d postgres -v ON_ERROR_STOP=1 < db/bootstrap/roles.sql

# 2. Turn on login and set passwords (psql prompts; choose your own local passwords)
docker exec -it supabase_db_NorthStar psql -U postgres -d postgres
  alter role migrator login;
  \password migrator
  alter role app_user login;
  \password app_user
  alter role jobrunr_user login;
  \password jobrunr_user
  alter role secrets_user login;
  \password secrets_user
  \q
```

Then the media bucket (step 4.5a), with `supabase start` running:

```
docker exec -i supabase_db_NorthStar psql -U postgres -d postgres -v ON_ERROR_STOP=1 < db/bootstrap/storage.sql
```

Local Supabase turns Storage's S3 protocol on (`supabase/config.toml`, `[storage.s3_protocol]`); `supabase status` shows
its endpoint and local key pair, which go in `.env.local` as `NORTHSTAR_MEDIA_STORE=supabase`,
`NORTHSTAR_MEDIA_STORE_ENDPOINT`, `NORTHSTAR_MEDIA_STORE_REGION=local`, `NORTHSTAR_MEDIA_STORE_ACCESS_KEY_ID` and
`NORTHSTAR_MEDIA_STORE_SECRET_ACCESS_KEY` (`.env.example`).

Then in `.env.local`: `FLYWAY_USER=migrator`, `FLYWAY_PASSWORD=` the migrator password, `DB_USER=app_user`,
`DB_PASSWORD=` the app_user password, `JOBRUNR_DB_USER=jobrunr_user`, `JOBRUNR_DB_PASSWORD=` the jobrunr_user
password. `secrets_user`'s password goes in `.env.local` with step 2.1b, which adds its variables. Run
`cd backend && ./mvnw initialize flyway:migrate`.

`\password` sends only a hash of the password to the server, so the password itself never appears in database logs.
Do not use `alter role ... password '...'` with a plain-text password.

## Staging and production (hosted Supabase)

**Verify this script on the staging project before production.** On hosted Supabase `postgres` is not a full
superuser, so check that the script runs cleanly there and that `verify.sql` passes. `verify.sql` is read-only and
prints one `PASS` or `FAIL` line per check, then a summary line. It checks:

- `migrator` and `app_admin` have `BYPASSRLS`; `app_user`, `jobrunr_user` and `secrets_user` do not;
- no Northstar role is a superuser or can create roles or databases;
- `migrator`, `app_user`, `jobrunr_user` and `secrets_user` can log in, `app_admin` not yet;
- `app_user`, `jobrunr_user` and `secrets_user` are members of no other role, and `postgres` can act as `migrator`
  and, since step 3.8d, as `app_admin` (to flip the platform's automation switch, `docs/staging-runbook.md`);
- `migrator` owns all four schemas; `jobrunr_user` and `secrets_user` cannot reach `northstar`, and `app_user` cannot
  reach `jobrunr`, `secrets` or `ingest`;
- the two findings from the local image that Phase 1 relies on: `migrator` cannot use schema `auth` (so `user_profiles`
  has no foreign key to `auth.users` and the service enforces it), and `citext` is available but not installed (so
  `invites.email` is plain text with a `lower(email)` index);
- `btree_gist` is installed in schema `extensions` (step 2.8a: one tenant per WhatsApp Business Account).

**A database bootstrapped before step 2.8a** lacks `btree_gist`: run `roles.sql` again, then `verify.sql`, before
deploying it. Otherwise the migration `one tenant per waba` stops the deploy: the migration runner prints
`migrate_failed ... sql_state=NSB01 version=202611221000 description="one tenant per waba"` (it prints SQL states,
never messages), and `flyway:migrate` locally prints "btree_gist is not installed: run db/bootstrap/roles.sql as
postgres, then verify.sql, and migrate again". Migrations before it are applied, it and those after it are not; run
`roles.sql`, then migrate (or deploy) again.

**If any line says FAIL, stop and report it before running Flyway.** In particular, if `migrator` cannot get
`BYPASSRLS` on hosted Supabase, stop: the fix is never to weaken a policy, drop `force row level security`, or give
`app_user` more rights. If the two `auth`/`citext` findings differ, update `data-model.md` section 3 before production.

### Commands (hosted)

Connect through the **session pooler** (port 5432), never the transaction pooler: `\password` and the bootstrap need a
session. The pooler's user names carry the project ref, e.g. `postgres.<project-ref>`; the host and ref are in the
Supabase dashboard under **Connect → Session pooler** (the connection string shown there has only a
`[YOUR-PASSWORD]` placeholder). No local `psql` is needed; Docker runs one. Run these from the repo root:

```
# 1. Create the roles (psql asks for the postgres password; type it at the prompt)
docker run --rm -it -v "$PWD/db/bootstrap:/bootstrap:ro" postgres:17-alpine \
  psql "host=<session-pooler-host> port=5432 dbname=postgres user=postgres.<project-ref> sslmode=require" \
  -v ON_ERROR_STOP=1 -f /bootstrap/roles.sql

# 2. Open a session (same command without -v and -f), then:
alter role migrator login;
alter role app_user login;
alter role jobrunr_user login;
alter role secrets_user login;
\password migrator
\password app_user
\password jobrunr_user
\password secrets_user
\q

# 3. Verify (same command as step 1 with -f /bootstrap/verify.sql); every line must say PASS

# 4. The media bucket (step 4.5a; same command as step 1 with -f /bootstrap/storage.sql); every line must say PASS
```

For each `\password`, generate the password straight onto the clipboard in a second terminal, so it is never shown and
never on a command line: `openssl rand -base64 32 | pbcopy`. Paste it at both prompts, then paste it into its
DigitalOcean variable (`docs/staging-runbook.md`), then clear the clipboard with `pbcopy < /dev/null`. Do one role at a
time. Before starting, turn off any clipboard-history app (Raycast, Alfred, Maccy, Paste and the like) or pause its
history, so no password is kept in it.

Run `roles.sql` before `verify.sql` after pulling a change to it: `verify.sql` names every role and schema, and stops
with an error rather than a FAIL line if one does not exist yet. Leave `app_admin` without a login until Phase 8. Then run `verify.sql` again after the first deploy has migrated the
database. Only after it passes does Flyway run as `migrator`, through the deploy's pre-deploy job.
