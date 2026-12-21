-- Step 6.1a: the free/busy cache (data-model.md sections 8, 12 and 13; integration-specs.md section 4).
--
-- When a member is busy in their own Google calendar: time ranges and nothing else. Google's free/busy query returns no
-- event ID, title or private flag, so there is no column for one. Each sync replaces a member's rows, so rows are
-- inserted and deleted, never updated.
create table northstar.busy_blocks (
  id            uuid primary key default gen_random_uuid(),
  tenant_id     uuid not null references northstar.tenants (id),
  membership_id uuid not null,
  starts_at     timestamptz not null,
  ends_at       timestamptz not null,
  source        text not null check (source in ('google')),
  synced_at     timestamptz not null default now(),
  unique (tenant_id, id),
  -- One busy time once, however many syncs run (P1); its index also finds a member's busy times.
  constraint busy_blocks_key unique (tenant_id, membership_id, starts_at, ends_at, source),
  constraint busy_blocks_ends_after_start check (ends_at > starts_at),
  constraint busy_blocks_membership_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id)
);

revoke update on northstar.busy_blocks from app_user;
grant delete on northstar.busy_blocks to app_user;

alter table northstar.busy_blocks enable row level security;
alter table northstar.busy_blocks force row level security;
create policy tenant_isolation on northstar.busy_blocks for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see only their own busy times (P11); admins and the system actor see the tenant's.
create policy busy_blocks_staff_own on northstar.busy_blocks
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

-- Only the system actor writes them, as only the worker's sync reads Google.
create policy busy_blocks_system_insert on northstar.busy_blocks
  as restrictive for insert to app_user
  with check (current_setting('app.role', true) = 'system');
create policy busy_blocks_system_delete on northstar.busy_blocks
  as restrictive for delete to app_user
  using (current_setting('app.role', true) = 'system');
