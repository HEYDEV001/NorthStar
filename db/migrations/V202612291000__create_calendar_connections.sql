-- Step 6.1a: Google calendar connections (data-model.md sections 8, 12 and 13; integration-specs.md section 4).
--
-- One row per member who connected their own Google account, and one with no member for the business's. A member who
-- reconnects reuses their row. google_calendar_id is the separate calendar Northstar creates for its jobs, null until
-- it exists. The refresh token sits encrypted in the private secrets schema; here it is only an ID.
create table northstar.calendar_connections (
  id                 uuid primary key default gen_random_uuid(),
  tenant_id          uuid not null references northstar.tenants (id),
  membership_id      uuid,
  google_calendar_id text check (char_length(google_calendar_id) between 1 and 1024),
  credential_id      uuid,
  status             text not null check (status in ('connected', 'error', 'disconnected')),
  last_synced_at     timestamptz,
  last_error_code    text check (last_error_code ~ '^[a-z0-9_]{1,64}$'),
  last_error_at      timestamptz,
  created_at         timestamptz not null default now(),
  updated_at         timestamptz not null default now(),
  unique (tenant_id, id),
  constraint calendar_connections_one_per_owner unique nulls not distinct (tenant_id, membership_id),
  -- No two connections share a Google grant (nulls are distinct: a disconnected one has none).
  constraint calendar_connections_credential_key unique (tenant_id, credential_id),
  constraint calendar_connections_credential_present check (status = 'disconnected' or credential_id is not null),
  constraint calendar_connections_error_complete check ((last_error_code is null) = (last_error_at is null)),
  constraint calendar_connections_membership_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id),
  -- The foreign key check runs as the owner, so app_user needs no access to the secrets schema.
  constraint calendar_connections_credential_fk
    foreign key (tenant_id, credential_id) references secrets.integration_credentials (tenant_id, id)
);

create trigger calendar_connections_set_updated_at before update on northstar.calendar_connections
  for each row execute function northstar.set_updated_at();

-- Whose connection it is never changes, and a connection is never deleted (a disconnected one keeps its row).
revoke insert, update on northstar.calendar_connections from app_user;
grant insert (id, tenant_id, membership_id, google_calendar_id, credential_id, status, last_synced_at, last_error_code,
              last_error_at)
  on northstar.calendar_connections to app_user;
grant update (google_calendar_id, credential_id, status, last_synced_at, last_error_code, last_error_at)
  on northstar.calendar_connections to app_user;

alter table northstar.calendar_connections enable row level security;
alter table northstar.calendar_connections force row level security;
create policy tenant_isolation on northstar.calendar_connections for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only their own connection (P11), never a colleague's or the business's; admins and the system
-- actor see the tenant's. Restrictive, so it only narrows tenant_isolation.
create policy calendar_connections_staff_own on northstar.calendar_connections
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')))
  with check (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));
