-- Step 3.5a: the step runner (workflow-spec.md sections 2, 3, 5 and 6; data-model.md sections 6 and 10).
--
-- Stage entries. Each time a lead enters a stage it gets a new stage entry: the ID of the stage_changed timeline row of
-- the creation or move that started it, written in the same insert or update. A hand back restores the entry the lead
-- left for Needs Human, kept in previous_stage_entry_id while it is there, so the stage's steps do not run again. Leads
-- that entered their stage before this step have none, and no steps run for that entry.
alter table northstar.leads
  add column stage_entry_id uuid,
  add column previous_stage_entry_id uuid,
  add constraint leads_previous_stage_entry_in_needs_human
    check (previous_stage_entry_id is null or stage = 'needs_human');

-- Step actions: which step of which stage entry created an action, by its index and its action name (workflow-spec.md
-- section 5). Written once, at the insert; the key is step:<stage entry>:<step index>:<action name>.
alter table northstar.actions
  add column step_index smallint,
  add column step_action text,
  add constraint actions_step_complete check (
    (step_index is null) = (step_action is null)
    and (step_index is null
         or (lead_id is not null and stage_entry_id is not null and step_index between 0 and 9
             and step_action ~ '^[a-z][a-z0-9_]{0,63}$')));

-- Written at the insert, like the rest of an action (its insert grant names its columns).
grant insert (step_index, step_action) on northstar.actions to app_user;

-- A stage entry's step actions, which the runner reads to see whether a step has finished.
create index actions_stage_entry
  on northstar.actions (tenant_id, stage_entry_id, step_index)
  where stage_entry_id is not null;

-- A closing lead's actions that would still message the client, which entering Junk, Lost or Cancelled cancels.
create index actions_open_by_lead
  on northstar.actions (tenant_id, lead_id)
  where status in ('pending', 'needs_review', 'paused') and recipient_contact_id is not null;

-- action.succeeded and action.failed: a step's action succeeded, or failed for good (workflow-spec.md section 6).
alter table northstar.events drop constraint events_type_check;
alter table northstar.events
  add constraint events_type_check
  check (type in ('message.received', 'message.status', 'button.clicked', 'optout.received', 'ai.fields_extracted',
                  'ai.escalation', 'payment.captured', 'payment.link_expired', 'payment.failed', 'refund.processed',
                  'timer.fired', 'staff.action', 'calendar.changed', 'sheet.edited', 'integration.disconnected',
                  'lead.created', 'action.succeeded', 'action.failed'));

-- stale_entry: an action's result for an earlier stage entry than the lead's current one, which moves nothing.
alter table northstar.events drop constraint events_outcome_check;
alter table northstar.events
  add constraint events_outcome_check
    check (outcome in ('recorded_before_engine', 'no_lead', 'not_found', 'version_unsupported', 'opted_out',
                       'member_move', 'automation_paused', 'moved', 'unchanged', 'not_allowed', 'no_exit',
                       'condition_false', 'condition_unknown', 'stale_entry', 'failed'));

-- The timeline's step rows: a step started, finished, was skipped or stopped (data-model.md section 10).
alter table northstar.timeline_events drop constraint timeline_events_type_check;
alter table northstar.timeline_events
  add constraint timeline_events_type_check check (type in ('stage_changed', 'step'));

-- One row per step of a lead's stage entry, written by the engine as the steps run; unique per entry and step, so a
-- step runs once per entry (P1). A lifecycle table (data-model.md section 12): only status and reason change, and
-- nothing is ever deleted.
create table northstar.step_runs (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references northstar.tenants (id),
  lead_id        uuid not null,
  stage_entry_id uuid not null,
  stage          text not null check (stage ~ '^[a-z][a-z0-9_]{0,49}$'),
  step_index     smallint not null check (step_index between 0 and 9),
  step_type      text not null
                   check (step_type in ('qualify', 'score', 'call', 'site_visit', 'quote', 'payment', 'invoice',
                                        'schedule', 'assign', 'job', 'batch_assign', 'delivery', 'review_request',
                                        'close')),
  status         text not null check (status in ('started', 'finished', 'skipped', 'stopped')),
  reason         text check (reason ~ '^[a-z][a-z0-9_]{0,63}$'),
  created_at     timestamptz not null default now(),
  updated_at     timestamptz not null default now(),
  unique (tenant_id, id),
  constraint step_runs_entry_step_key unique (tenant_id, stage_entry_id, step_index),
  constraint step_runs_reason_complete check ((reason is not null) = (status in ('skipped', 'stopped'))),
  constraint step_runs_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id)
);

create trigger step_runs_set_updated_at before update on northstar.step_runs
  for each row execute function northstar.set_updated_at();

revoke insert, update on northstar.step_runs from app_user;
grant insert (id, tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status, reason)
  on northstar.step_runs to app_user;
grant update (status, reason) on northstar.step_runs to app_user;

alter table northstar.step_runs enable row level security;
alter table northstar.step_runs force row level security;
create policy tenant_isolation on northstar.step_runs for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only the runs of leads assigned to their own active membership (P11), as with the lead's events;
-- admins and the system actor (the engine) see the tenant's. Restrictive, so it only narrows tenant_isolation.
create policy step_runs_staff_assigned on northstar.step_runs
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = step_runs.tenant_id
            and l.id = step_runs.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active'))))
  with check (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = step_runs.tenant_id
            and l.id = step_runs.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active'))));
