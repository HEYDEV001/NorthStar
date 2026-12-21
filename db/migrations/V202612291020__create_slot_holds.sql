-- Step 6.1a: slot holds (data-model.md sections 8, 12 and 13).
--
-- A slot kept for a lead with one member until expires_at. Two held rows of one member never overlap; ranges include
-- their start and not their end, so back-to-back slots do not. A held row past expires_at still excludes others until
-- it is released (an exclusion's predicate cannot read the clock), which step 6.5 does before it takes a slot. btree_gist
-- (db/bootstrap/roles.sql, step 2.8a) lets the exclusion compare the plain columns.
--
-- payment_id has no foreign key yet: payments arrives in step 5.4, which adds it.
create table northstar.slot_holds (
  id            uuid primary key default gen_random_uuid(),
  tenant_id     uuid not null references northstar.tenants (id),
  lead_id       uuid not null,
  membership_id uuid not null,
  starts_at     timestamptz not null,
  ends_at       timestamptz not null,
  payment_id    uuid,
  expires_at    timestamptz not null,
  status        text not null default 'held' check (status in ('held', 'converted', 'released')),
  created_at    timestamptz not null default now(),
  updated_at    timestamptz not null default now(),
  unique (tenant_id, id),
  constraint slot_holds_ends_after_start check (ends_at > starts_at),
  constraint slot_holds_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint slot_holds_membership_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id),
  constraint slot_holds_no_overlap exclude using gist (
    tenant_id with =, membership_id with =, tstzrange(starts_at, ends_at) with &&) where (status = 'held')
);

create trigger slot_holds_set_updated_at before update on northstar.slot_holds
  for each row execute function northstar.set_updated_at();

-- A lead's open holds, to extend, convert or release.
create index slot_holds_held_by_lead on northstar.slot_holds (tenant_id, lead_id) where status = 'held';

-- A hold starts held; its lead, member and time never change (another slot is another hold). Never deleted.
revoke insert, update on northstar.slot_holds from app_user;
grant insert (id, tenant_id, lead_id, membership_id, starts_at, ends_at, payment_id, expires_at)
  on northstar.slot_holds to app_user;
grant update (payment_id, expires_at, status) on northstar.slot_holds to app_user;

alter table northstar.slot_holds enable row level security;
alter table northstar.slot_holds force row level security;
create policy tenant_isolation on northstar.slot_holds for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only the holds on their own time (P11); admins and the system actor see the tenant's.
create policy slot_holds_staff_own on northstar.slot_holds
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
