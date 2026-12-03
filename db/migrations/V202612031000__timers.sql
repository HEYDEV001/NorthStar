-- Step 3.6a: timers, quiet hours and the timer sweep (workflow-spec.md sections 6 and 8; data-model.md sections 3, 6, 10,
-- 12 and 13).
--
-- One row per scheduled timer, the mirror of the JobRunr job that fires it, so the engine can list and cancel it. The
-- engine schedules it inside its transaction for the lead, after the lead in the lock order; the job that fires it locks
-- only its own row. unique per timer_key, so a timer is scheduled once (P1). A lifecycle table (data-model.md section
-- 12): status moves on and a reason is set; fire_at and job_id move later when the job runs in quiet hours; nothing is
-- ever deleted.
create table northstar.timers (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references northstar.tenants (id),
  lead_id        uuid not null,
  stage_entry_id uuid not null,
  type           text not null check (type in ('follow_up')),
  timer_key      text not null check (char_length(timer_key) between 1 and 200),
  attempt        smallint not null check (attempt between 1 and 100),
  started_at     timestamptz not null,
  due_at         timestamptz not null,
  fire_at        timestamptz not null,
  job_id         uuid not null,
  status         text not null default 'scheduled' check (status in ('scheduled', 'fired', 'done', 'cancelled')),
  reason         text check (reason ~ '^[a-z][a-z0-9_]{0,63}$'),
  fired_at       timestamptz,
  created_at     timestamptz not null default now(),
  updated_at     timestamptz not null default now(),
  unique (tenant_id, id),
  constraint timers_key unique (tenant_id, timer_key),
  constraint timers_due_after_start check (due_at >= started_at),
  constraint timers_fire_after_due check (fire_at >= due_at),
  -- Cancelled always says why; done says why only when nothing was sent; scheduled and fired never.
  constraint timers_reason_complete check (
    (status <> 'cancelled' or reason is not null) and (status not in ('scheduled', 'fired') or reason is null)),
  -- Set when it fires: never on a scheduled timer, always on a fired or done one.
  constraint timers_fired_complete check (
    (status <> 'scheduled' or fired_at is null) and (status not in ('fired', 'done') or fired_at is not null)),
  constraint timers_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id)
);

create trigger timers_set_updated_at before update on northstar.timers
  for each row execute function northstar.set_updated_at();

-- A lead's open timers, for their cancellation; and the sweep's due timers, across tenants.
create index timers_open_by_lead on northstar.timers (tenant_id, lead_id) where status in ('scheduled', 'fired');
create index timers_scheduled_due on northstar.timers (fire_at) where status = 'scheduled';

revoke insert, update on northstar.timers from app_user;
grant insert (id, tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at, job_id,
              status)
  on northstar.timers to app_user;
grant update (status, reason, fire_at, job_id, fired_at) on northstar.timers to app_user;

alter table northstar.timers enable row level security;
alter table northstar.timers force row level security;
create policy tenant_isolation on northstar.timers for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only the timers of leads assigned to their own active membership (P11), as with the lead's
-- events and step runs; admins and the system actor (the engine) see the tenant's. Restrictive, so it only narrows
-- tenant_isolation.
create policy timers_staff_assigned on northstar.timers
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = timers.tenant_id
            and l.id = timers.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  )
  with check (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = timers.tenant_id
            and l.id = timers.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  );

-- timer_cancelled: timer.fired for a timer cancelled before the engine processed it (workflow-spec.md section 6).
alter table northstar.events drop constraint events_outcome_check;
alter table northstar.events
  add constraint events_outcome_check
    check (outcome in ('recorded_before_engine', 'no_lead', 'not_found', 'version_unsupported', 'opted_out',
                       'member_move', 'automation_paused', 'moved', 'unchanged', 'not_allowed', 'no_exit',
                       'condition_false', 'condition_unknown', 'stale_entry', 'timer_cancelled', 'failed'));

-- The timeline's timer rows: a timer fired and the engine acted on it (data-model.md section 10).
alter table northstar.timeline_events drop constraint timeline_events_type_check;
alter table northstar.timeline_events
  add constraint timeline_events_type_check check (type in ('stage_changed', 'step', 'timer'));

-- The business's one quiet-hours setting (workflow-spec.md section 8): null for the default 21:00-09:00, else a start
-- and an end in 24-hour HH:MM, different, and nothing else. Nothing writes it yet (step 8.2's settings will).
alter table northstar.tenants
  add constraint tenants_quiet_hours_shape check (
    quiet_hours is null
    -- coalesce: a missing member reads as null, which a check would let through.
    or coalesce(jsonb_typeof(quiet_hours) = 'object'
        and quiet_hours - 'start' - 'end' = '{}'::jsonb
        and jsonb_typeof(quiet_hours -> 'start') = 'string'
        and jsonb_typeof(quiet_hours -> 'end') = 'string'
        and quiet_hours ->> 'start' ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'
        and quiet_hours ->> 'end' ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'
        and quiet_hours ->> 'start' <> quiet_hours ->> 'end', false));

-- Which tenants have a timer whose job seems lost: still scheduled more than p_older_than after its fire time, on the
-- database's clock. The sweep starts without a tenant, and RLS shows app_user no timer outside a tenant scope, so this
-- SECURITY DEFINER function, owned by migrator (BYPASSRLS, as RLS is forced on timers), returns tenant IDs and nothing
-- else, as northstar.tenants_with_unprocessed_events() does for events. The sweep then reads each tenant's timers inside
-- that tenant's scope. search_path is pinned and every name is fully qualified; only app_user may call it, and the RLS
-- release gate allowlists it. The app calls it in the tenant guard's due-timer scan mode, which sets no context and
-- allows only this one statement.
create function northstar.tenants_with_due_timers(p_older_than interval)
returns table (tenant_id uuid)
language sql
stable
security definer
set search_path = pg_catalog, pg_temp
as $$
  select distinct t.tenant_id
  from northstar.timers t
  where t.status = 'scheduled' and t.fire_at < now() - p_older_than
$$;

revoke all on function northstar.tenants_with_due_timers(interval) from public, anon, authenticated;
grant execute on function northstar.tenants_with_due_timers(interval) to app_user;
