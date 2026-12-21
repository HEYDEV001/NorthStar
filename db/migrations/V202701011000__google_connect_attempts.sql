-- Step 6.2a: Google connect attempts (data-model.md sections 9, 12, 13 and 14; integration-specs.md section 4).
--
-- One row per attempt to connect a Google calendar: a member's own (target_membership_id is theirs) or the business's
-- (no target member, admins only). The one-time state is stored only as its SHA-256; the PKCE verifier and the code
-- Google returned are held only while the attempt waits, and cleared as the worker takes them. The code is of no use
-- without the client secret, which only the worker holds, and it is never logged.
create table northstar.google_connect_attempts (
  id                   uuid primary key default gen_random_uuid(),
  tenant_id            uuid not null references northstar.tenants (id),
  membership_id        uuid not null,
  target_membership_id uuid,
  state_hash           text not null check (state_hash ~ '^[0-9a-f]{64}$'),
  code_verifier        text check (code_verifier ~ '^[A-Za-z0-9_-]{43,128}$'),
  state_expires_at     timestamptz not null,
  status               text not null check (status in ('started', 'code_received', 'exchanging', 'connected',
                                                       'failed', 'replaced', 'expired')),
  result_code          text check (result_code ~ '^[a-z0-9_]{1,64}$'),
  authorization_code   text check (char_length(authorization_code) between 1 and 2048),
  code_expires_at      timestamptz,
  action_id            uuid,
  connection_id        uuid,
  created_at           timestamptz not null default now(),
  updated_at           timestamptz not null default now(),
  unique (tenant_id, id),
  -- A state completes one attempt only, however often it is replayed.
  constraint google_connect_attempts_state_key unique (tenant_id, state_hash),
  -- A member connects their own calendar, or the business's: never a colleague's.
  constraint google_connect_attempts_target_own
    check (target_membership_id is null or target_membership_id = membership_id),
  constraint google_connect_attempts_verifier_while_open
    check ((code_verifier is not null) = (status in ('started', 'code_received'))),
  constraint google_connect_attempts_code_while_waiting
    check ((authorization_code is not null) = (status = 'code_received')),
  constraint google_connect_attempts_code_expiry_present
    check (status <> 'code_received' or code_expires_at is not null),
  constraint google_connect_attempts_failed_has_reason check ((result_code is not null) = (status = 'failed')),
  constraint google_connect_attempts_connected_has_connection
    check ((connection_id is not null) = (status = 'connected')),
  constraint google_connect_attempts_membership_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id),
  constraint google_connect_attempts_target_fk
    foreign key (tenant_id, target_membership_id) references northstar.memberships (tenant_id, id),
  constraint google_connect_attempts_action_fk
    foreign key (tenant_id, action_id) references northstar.actions (tenant_id, id),
  constraint google_connect_attempts_connection_fk
    foreign key (tenant_id, connection_id) references northstar.calendar_connections (tenant_id, id)
);

-- One open attempt per member and calendar: starting again replaces the member's own earlier one.
create unique index google_connect_attempts_one_open
  on northstar.google_connect_attempts (tenant_id, membership_id, target_membership_id) nulls not distinct
  where status in ('started', 'code_received');

create trigger google_connect_attempts_set_updated_at before update on northstar.google_connect_attempts
  for each row execute function northstar.set_updated_at();

-- Status only moves forward, and the database, not the app, sets both lifetimes: a state lasts 10 minutes from the
-- start, a code 10 minutes from when it is stored, and a code is refused once its state has expired. Messages name no
-- value.
create function northstar.google_connect_attempts_forward()
returns trigger
language plpgsql
set search_path = pg_catalog, pg_temp
as $$
begin
  if tg_op = 'INSERT' then
    if new.status <> 'started' then
      raise exception 'A Google connect attempt starts as started' using errcode = '23514';
    end if;
    new.state_expires_at := now() + interval '10 minutes';
    new.code_expires_at := null;
    return new;
  end if;
  if new.state_expires_at is distinct from old.state_expires_at
     or new.state_hash is distinct from old.state_hash then
    raise exception 'A Google connect attempt keeps its state' using errcode = '23514';
  end if;
  if new.status is distinct from old.status and not (
       (old.status = 'started' and new.status in ('code_received', 'replaced', 'expired'))
    or (old.status = 'code_received' and new.status in ('exchanging', 'failed', 'replaced'))
    or (old.status = 'exchanging' and new.status in ('connected', 'failed'))) then
    raise exception 'A Google connect attempt''s status only moves forward' using errcode = '23514';
  end if;
  if old.status = 'started' and new.status = 'code_received' then
    if old.state_expires_at <= now() then
      raise exception 'A Google connect attempt''s state has expired' using errcode = '23514';
    end if;
    new.code_expires_at := now() + interval '10 minutes';
  else
    new.code_expires_at := old.code_expires_at;
  end if;
  return new;
end
$$;

revoke all on function northstar.google_connect_attempts_forward() from public, anon, authenticated;

create trigger google_connect_attempts_forward before insert or update on northstar.google_connect_attempts
  for each row execute function northstar.google_connect_attempts_forward();

-- app_user writes only what the flow needs; who started it, for which calendar, and the state never change.
revoke insert, update on northstar.google_connect_attempts from app_user;
grant insert (id, tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status)
  on northstar.google_connect_attempts to app_user;
grant update (status, result_code, code_verifier, authorization_code, action_id, connection_id)
  on northstar.google_connect_attempts to app_user;
grant delete on northstar.google_connect_attempts to app_user;
-- The verifier and the code are nobody's to read across tenants, the platform admin's included.
revoke select on northstar.google_connect_attempts from app_admin;

alter table northstar.google_connect_attempts enable row level security;
alter table northstar.google_connect_attempts force row level security;
create policy tenant_isolation on northstar.google_connect_attempts for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- A member, admin or staff, sees and writes only the attempts they started (P11); only the system actor sees all.
create policy google_connect_attempts_starter_own on northstar.google_connect_attempts
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) = 'system'
    or (current_setting('app.role', true) in ('admin', 'staff')
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')))
  with check (
    current_setting('app.role', true) = 'system'
    or (current_setting('app.role', true) in ('admin', 'staff')
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));

-- The business's calendar is for admins: a member who is no longer one cannot complete an attempt they started.
create policy google_connect_attempts_business_admin on northstar.google_connect_attempts
  as restrictive for all to app_user
  using (target_membership_id is not null or current_setting('app.role', true) in ('admin', 'system'))
  with check (target_membership_id is not null or current_setting('app.role', true) in ('admin', 'system'));

-- Only the sweep deletes attempts, as the system actor.
create policy google_connect_attempts_system_delete on northstar.google_connect_attempts
  as restrictive for delete to app_user
  using (current_setting('app.role', true) = 'system');

-- The attempts' sweep starts without a tenant, and RLS shows app_user no attempt outside a tenant scope, so this
-- SECURITY DEFINER function, owned by migrator (BYPASSRLS, as RLS is forced), returns tenant IDs and nothing else, as
-- northstar.tenants_with_due_timers() does for timers: a state past its 10 minutes, a code past its 10 minutes the
-- worker never took, an exchange still running after 15 minutes, or an attempt more than 30 days old. The sweep then
-- reads each tenant's attempts inside that tenant's scope. search_path is pinned and every name is fully qualified;
-- only app_user may call it, and the RLS release gate allowlists it. The app calls it in the tenant guard's own scan
-- mode, which sets no context and allows only this one statement.
create function northstar.tenants_with_google_connect_attempts_to_sweep()
returns table (tenant_id uuid)
language sql
stable
security definer
set search_path = pg_catalog, pg_temp
as $$
  select distinct a.tenant_id
  from northstar.google_connect_attempts a
  where (a.status = 'started' and a.state_expires_at <= now())
     or (a.status = 'code_received' and a.code_expires_at <= now())
     or (a.status = 'exchanging' and a.updated_at <= now() - interval '15 minutes')
     or a.created_at <= now() - interval '30 days'
$$;

revoke all on function northstar.tenants_with_google_connect_attempts_to_sweep() from public, anon, authenticated;
grant execute on function northstar.tenants_with_google_connect_attempts_to_sweep() to app_user;
