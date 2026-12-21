-- Step 6.1a: who an appointment was assigned to, and by whom (data-model.md sections 8, 12 and 13). Insert-only.
--
-- from_membership_id is null for the first assignment, changed_by for one the system made. reason is a fixed code.
create table northstar.appointment_assignments (
  id                 uuid primary key default gen_random_uuid(),
  tenant_id          uuid not null references northstar.tenants (id),
  appointment_id     uuid not null,
  from_membership_id uuid,
  to_membership_id   uuid not null,
  reason             text not null check (reason ~ '^[a-z][a-z0-9_]{0,63}$'),
  changed_by         uuid,
  changed_at         timestamptz not null default now(),
  unique (tenant_id, id),
  constraint appointment_assignments_moves check (from_membership_id is distinct from to_membership_id),
  constraint appointment_assignments_appointment_fk
    foreign key (tenant_id, appointment_id) references northstar.appointments (tenant_id, id),
  constraint appointment_assignments_from_fk
    foreign key (tenant_id, from_membership_id) references northstar.memberships (tenant_id, id),
  constraint appointment_assignments_to_fk
    foreign key (tenant_id, to_membership_id) references northstar.memberships (tenant_id, id),
  constraint appointment_assignments_changed_by_fk
    foreign key (tenant_id, changed_by) references northstar.memberships (tenant_id, id)
);

-- An appointment's history.
create index appointment_assignments_by_appointment
  on northstar.appointment_assignments (tenant_id, appointment_id, changed_at);

-- changed_at is the database's.
revoke insert, update on northstar.appointment_assignments from app_user;
grant insert (id, tenant_id, appointment_id, from_membership_id, to_membership_id, reason, changed_by)
  on northstar.appointment_assignments to app_user;

alter table northstar.appointment_assignments enable row level security;
alter table northstar.appointment_assignments force row level security;
create policy tenant_isolation on northstar.appointment_assignments for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see an appointment's history only while it is assigned to them (P11); admins and the system actor see the
-- tenant's. It reads appointments, whose policy reads only memberships.
create policy appointment_assignments_staff_assigned on northstar.appointment_assignments
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.appointments a
          where a.tenant_id = appointment_assignments.tenant_id
            and a.id = appointment_assignments.appointment_id
            and a.assigned_membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active'))))
  with check (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.appointments a
          where a.tenant_id = appointment_assignments.tenant_id
            and a.id = appointment_assignments.appointment_id
            and a.assigned_membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active'))));

-- Written by the system actor as nobody, or by an admin as themselves; staff reassign nothing.
create policy appointment_assignments_changed_by_own on northstar.appointment_assignments
  as restrictive for insert to app_user
  with check (
    (current_setting('app.role', true) = 'system' and changed_by is null)
    or (current_setting('app.role', true) = 'admin'
        and changed_by = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));
