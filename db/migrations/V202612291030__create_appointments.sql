-- Step 6.1a: appointments, the master schedule (data-model.md sections 8, 12 and 13).
--
-- One member per appointment. Two active appointments (scheduled or in progress) of one member never overlap; ranges
-- include their start and not their end, so back-to-back ones do not. A reschedule moves the same row, so the status
-- rescheduled is not used. An appointment that needs a person is flagged with why, and stays as it is until resolved
-- (W28, W29, P13). google_event_ids stays empty until step 6.6b creates the events.
create table northstar.appointments (
  id                     uuid primary key default gen_random_uuid(),
  tenant_id              uuid not null references northstar.tenants (id),
  lead_id                uuid not null,
  kind                   text not null check (kind in ('call', 'site_visit', 'job', 'meeting')),
  starts_at              timestamptz not null,
  ends_at                timestamptz not null,
  location               text,
  assigned_membership_id uuid not null,
  status                 text not null default 'scheduled'
                         check (status in ('scheduled', 'in_progress', 'done', 'cancelled', 'rescheduled')),
  google_event_ids       jsonb not null default '{}' check (jsonb_typeof(google_event_ids) = 'object'),
  flagged_at             timestamptz,
  flag_reason            text check (flag_reason in ('staff_on_leave', 'staff_deactivated', 'calendar_conflict')),
  version                int not null default 0,
  created_at             timestamptz not null default now(),
  updated_at             timestamptz not null default now(),
  cancelled_at           timestamptz,
  unique (tenant_id, id),
  constraint appointments_ends_after_start check (ends_at > starts_at),
  constraint appointments_cancel_complete check ((status = 'cancelled') = (cancelled_at is not null)),
  constraint appointments_flag_complete check ((flagged_at is null) = (flag_reason is null)),
  constraint appointments_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint appointments_assigned_fk
    foreign key (tenant_id, assigned_membership_id) references northstar.memberships (tenant_id, id),
  constraint appointments_no_overlap exclude using gist (
    tenant_id with =, assigned_membership_id with =, tstzrange(starts_at, ends_at) with &&)
    where (status in ('scheduled', 'in_progress'))
);

create trigger appointments_set_updated_at before update on northstar.appointments
  for each row execute function northstar.set_updated_at();

-- A member's calendar, and a lead's appointments.
create index appointments_by_member on northstar.appointments (tenant_id, assigned_membership_id, starts_at);
create index appointments_by_lead on northstar.appointments (tenant_id, lead_id);

-- The lead and kind never change. Never deleted: a cancelled one keeps its row.
revoke insert, update on northstar.appointments from app_user;
grant insert (id, tenant_id, lead_id, kind, starts_at, ends_at, location, assigned_membership_id)
  on northstar.appointments to app_user;
grant update (starts_at, ends_at, location, assigned_membership_id, status, google_event_ids, flagged_at, flag_reason,
              version, cancelled_at)
  on northstar.appointments to app_user;

alter table northstar.appointments enable row level security;
alter table northstar.appointments force row level security;
create policy tenant_isolation on northstar.appointments for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and change only the appointments assigned to their own active membership (P11), the leads policy exactly:
-- they cannot take a colleague's or hand over their own. Admins and the system actor see the tenant's.
create policy appointments_staff_assigned on northstar.appointments
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and assigned_membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')))
  with check (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and assigned_membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));
