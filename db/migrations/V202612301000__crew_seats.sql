-- Step 6.1c: crews (data-model.md sections 8, 12 and 13; workflow-spec.md section 5, Scheduling settings).
--
-- An appointment, and a slot hold, has one or more seats instead of one member. Each seat is a row with its own copy of
-- the time, so each person has their own protection against double-booking. The copy cannot drift: a composite foreign
-- key with on update cascade ties it to the appointment or the hold. Runs as migrator.

-- 6.1a's tables have no code that writes them yet. Rather than guess at a row found here, stop.
do $$
begin
  if exists (select from northstar.appointments)
     or exists (select from northstar.appointment_assignments)
     or exists (select from northstar.slot_holds) then
    raise exception 'appointments, appointment_assignments and slot_holds must be empty to add crews';
  end if;
end
$$;

-- The policies that read the columns dropped below; each is replaced at the end.
drop policy appointment_assignments_staff_assigned on northstar.appointment_assignments;
drop policy appointments_staff_assigned on northstar.appointments;
drop policy slot_holds_staff_own on northstar.slot_holds;


-- appointments: the time and state its seats copy. The member, and why one needs a person, move to the seat.
drop index northstar.appointments_by_member;
alter table northstar.appointments
  drop constraint appointments_no_overlap,
  drop constraint appointments_assigned_fk,
  drop constraint appointments_flag_complete,
  drop column assigned_membership_id,
  drop column flagged_at,
  drop column flag_reason,
  add column is_active boolean not null generated always as (status in ('scheduled', 'in_progress')) stored,
  add constraint appointments_time_key unique (tenant_id, id, starts_at, ends_at, is_active);


-- One seat of an appointment's crew. membership_id is null for a seat nobody is in, which is flagged for an admin and
-- blocks nobody. skill is what the seat needs, null for anyone. A seat taken off one booking is marked removed: it
-- frees its time and keeps its row, and its number is never used again.
create table northstar.appointment_members (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references northstar.tenants (id),
  appointment_id uuid not null,
  seat           int not null check (seat >= 1),
  skill          text check (char_length(skill) between 1 and 50),
  membership_id  uuid,
  starts_at      timestamptz not null,
  ends_at        timestamptz not null,
  is_active      boolean not null,
  flagged_at     timestamptz,
  flag_reason    text check (flag_reason in ('staff_on_leave', 'staff_deactivated', 'calendar_conflict',
                                             'seat_unfilled')),
  removed_at     timestamptz,
  created_at     timestamptz not null default now(),
  updated_at     timestamptz not null default now(),
  unique (tenant_id, id),
  constraint appointment_members_seat_key unique (tenant_id, appointment_id, seat),
  constraint appointment_members_flag_complete check ((flagged_at is null) = (flag_reason is null)),
  constraint appointment_members_unfilled_flagged
    check ((membership_id is null) = (flag_reason is not distinct from 'seat_unfilled')),
  -- The foreign key's action runs as the owner, so app_user needs no right to change the copied columns.
  constraint appointment_members_appointment_fk
    foreign key (tenant_id, appointment_id, starts_at, ends_at, is_active)
    references northstar.appointments (tenant_id, id, starts_at, ends_at, is_active) on update cascade,
  constraint appointment_members_membership_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id),
  -- Ranges include their start and not their end, so back-to-back jobs do not overlap. An empty seat never conflicts.
  constraint appointment_members_no_overlap exclude using gist (
    tenant_id with =, membership_id with =, tstzrange(starts_at, ends_at) with &&)
    where (is_active and removed_at is null)
);

create unique index appointment_members_member_key
  on northstar.appointment_members (tenant_id, appointment_id, membership_id) where removed_at is null;

-- A member's calendar.
create index appointment_members_by_member on northstar.appointment_members (tenant_id, membership_id, starts_at);

create trigger appointment_members_set_updated_at before update on northstar.appointment_members
  for each row execute function northstar.set_updated_at();

-- A seat's appointment and number never change, and its time only with the appointment's. Never deleted.
revoke insert, update on northstar.appointment_members from app_user;
grant insert (id, tenant_id, appointment_id, seat, skill, membership_id, starts_at, ends_at, is_active, flagged_at,
              flag_reason)
  on northstar.appointment_members to app_user;
grant update (skill, membership_id, flagged_at, flag_reason, removed_at) on northstar.appointment_members to app_user;


-- slot_holds: one hold, with one expiry and one payment, for the whole crew.
alter table northstar.slot_holds
  drop constraint slot_holds_no_overlap,
  drop constraint slot_holds_membership_fk,
  drop column membership_id,
  add column is_held boolean not null generated always as (status = 'held') stored,
  add constraint slot_holds_time_key unique (tenant_id, id, starts_at, ends_at, is_held);


-- One seat of a held crew, written once with the hold: another crew is another hold.
create table northstar.slot_hold_members (
  id            uuid primary key default gen_random_uuid(),
  tenant_id     uuid not null references northstar.tenants (id),
  slot_hold_id  uuid not null,
  seat          int not null check (seat >= 1),
  skill         text check (char_length(skill) between 1 and 50),
  membership_id uuid,
  starts_at     timestamptz not null,
  ends_at       timestamptz not null,
  is_held       boolean not null,
  created_at    timestamptz not null default now(),
  unique (tenant_id, id),
  constraint slot_hold_members_seat_key unique (tenant_id, slot_hold_id, seat),
  constraint slot_hold_members_member_key unique (tenant_id, slot_hold_id, membership_id),
  constraint slot_hold_members_hold_fk
    foreign key (tenant_id, slot_hold_id, starts_at, ends_at, is_held)
    references northstar.slot_holds (tenant_id, id, starts_at, ends_at, is_held) on update cascade,
  constraint slot_hold_members_membership_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id),
  constraint slot_hold_members_no_overlap exclude using gist (
    tenant_id with =, membership_id with =, tstzrange(starts_at, ends_at) with &&) where (is_held)
);

revoke insert, update on northstar.slot_hold_members from app_user;
grant insert (id, tenant_id, slot_hold_id, seat, skill, membership_id, starts_at, ends_at, is_held)
  on northstar.slot_hold_members to app_user;


-- appointment_assignments: which seat, and a seat may be left empty or removed (to_membership_id null). The existing
-- appointment_assignments_moves check already refuses a row from nobody to nobody.
alter table northstar.appointment_assignments
  add column seat int not null check (seat >= 1),
  alter column to_membership_id drop not null;
grant insert (seat) on northstar.appointment_assignments to app_user;


-- Row-level security for the two new tables.
alter table northstar.appointment_members enable row level security;
alter table northstar.appointment_members force row level security;
create policy tenant_isolation on northstar.appointment_members for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

alter table northstar.slot_hold_members enable row level security;
alter table northstar.slot_hold_members force row level security;
create policy tenant_isolation on northstar.slot_hold_members for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see only their own seats (P11), and not one they were removed from; admins and the system actor see the
-- tenant's. These read only memberships, so the policies below can read these tables without a loop.
create policy appointment_members_staff_own on northstar.appointment_members
  as restrictive for select to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and removed_at is null
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));
create policy slot_hold_members_staff_own on northstar.slot_hold_members
  as restrictive for select to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));

-- Staff see an appointment, its history and a hold only while they are in its crew.
create policy appointments_staff_crew on northstar.appointments
  as restrictive for select to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.appointment_members c
          where c.tenant_id = appointments.tenant_id
            and c.appointment_id = appointments.id
            and c.removed_at is null
            and c.membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active'))));
create policy appointment_assignments_staff_crew on northstar.appointment_assignments
  as restrictive for select to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.appointment_members c
          where c.tenant_id = appointment_assignments.tenant_id
            and c.appointment_id = appointment_assignments.appointment_id
            and c.removed_at is null
            and c.membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active'))));
create policy slot_holds_staff_crew on northstar.slot_holds
  as restrictive for select to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.slot_hold_members c
          where c.tenant_id = slot_holds.tenant_id
            and c.slot_hold_id = slot_holds.id
            and c.membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active'))));

-- Only admins and the system actor write a schedule: one of a crew could otherwise move or cancel everyone's job. The
-- history's own insert policy (appointment_assignments_changed_by_own, step 6.1a) already refuses staff.
create policy appointments_write_insert on northstar.appointments as restrictive for insert to app_user
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy appointments_write_update on northstar.appointments as restrictive for update to app_user
  using (current_setting('app.role', true) in ('admin', 'system'))
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy appointments_write_delete on northstar.appointments as restrictive for delete to app_user
  using (current_setting('app.role', true) in ('admin', 'system'));

create policy appointment_members_write_insert on northstar.appointment_members as restrictive for insert to app_user
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy appointment_members_write_update on northstar.appointment_members as restrictive for update to app_user
  using (current_setting('app.role', true) in ('admin', 'system'))
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy appointment_members_write_delete on northstar.appointment_members as restrictive for delete to app_user
  using (current_setting('app.role', true) in ('admin', 'system'));

create policy slot_holds_write_insert on northstar.slot_holds as restrictive for insert to app_user
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy slot_holds_write_update on northstar.slot_holds as restrictive for update to app_user
  using (current_setting('app.role', true) in ('admin', 'system'))
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy slot_holds_write_delete on northstar.slot_holds as restrictive for delete to app_user
  using (current_setting('app.role', true) in ('admin', 'system'));

create policy slot_hold_members_write_insert on northstar.slot_hold_members as restrictive for insert to app_user
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy slot_hold_members_write_update on northstar.slot_hold_members as restrictive for update to app_user
  using (current_setting('app.role', true) in ('admin', 'system'))
  with check (current_setting('app.role', true) in ('admin', 'system'));
create policy slot_hold_members_write_delete on northstar.slot_hold_members as restrictive for delete to app_user
  using (current_setting('app.role', true) in ('admin', 'system'));
