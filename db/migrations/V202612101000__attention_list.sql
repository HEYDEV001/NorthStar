-- Step 3.8a: the needs-attention list and Acknowledge (workflow-spec.md section 10; data-model.md sections 3, 10, 12
-- and 13).
--
-- A member acknowledges an item that is not retried (a failed action outside a stopped step of the lead's current
-- entry, a follow-up attempt that sent nothing, a send Meta later reported failed, an engine event that failed for
-- good, a template whose category Meta changed), and it leaves the list. One row per item: who and when. ref_id names
-- the item's row in the table its kind names, with no foreign key (like audit_log.target_id). A template is
-- acknowledged per change of category: changed_at is the category_changed_at acknowledged, so a later change is listed
-- again.
--
-- Insert-only (data-model.md section 12). Runs as migrator, so app_user gets select, insert and update by default:
-- update is revoked, delete is never granted, and created_at is stamped by the database.
create table northstar.attention_acknowledgements (
  id            uuid primary key default gen_random_uuid(),
  tenant_id     uuid not null references northstar.tenants (id),
  kind          text not null
                  check (kind in ('failed_action', 'unsent_follow_up', 'delivery_failed', 'event_failed',
                                  'template_category_changed')),
  ref_id        uuid not null,
  changed_at    timestamptz,
  lead_id       uuid,
  membership_id uuid not null,
  created_at    timestamptz not null default now(),
  unique (tenant_id, id),
  constraint attention_acknowledgements_one_per_item unique nulls not distinct (tenant_id, kind, ref_id, changed_at),
  -- A template's acknowledgement names the change it acknowledges, and no lead; nothing else names a change.
  constraint attention_acknowledgements_changed_complete check (
    (kind = 'template_category_changed') = (changed_at is not null)
    and (kind <> 'template_category_changed' or lead_id is null)),
  constraint attention_acknowledgements_lead_fk
    foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint attention_acknowledgements_member_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id)
);

revoke insert, update on northstar.attention_acknowledgements from app_user;
grant insert (id, tenant_id, kind, ref_id, changed_at, lead_id, membership_id)
  on northstar.attention_acknowledgements to app_user;

alter table northstar.attention_acknowledgements enable row level security;
alter table northstar.attention_acknowledgements force row level security;
create policy tenant_isolation on northstar.attention_acknowledgements for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only the acknowledgements of leads assigned to their own active membership (P11), as with the
-- lead's events; a lead-less one is for admins and the system actor only. Restrictive, so it only narrows
-- tenant_isolation.
create policy attention_acknowledgements_staff_assigned on northstar.attention_acknowledgements
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = attention_acknowledgements.tenant_id
            and l.id = attention_acknowledgements.lead_id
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
          where l.tenant_id = attention_acknowledgements.tenant_id
            and l.id = attention_acknowledgements.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active'))));

-- A person acknowledges, in their own name: an admin or a staff member records only their own active membership.
create policy attention_acknowledgements_member_own on northstar.attention_acknowledgements
  as restrictive for insert to app_user
  with check (
    current_setting('app.role', true) in ('admin', 'staff')
    and membership_id = (
      select m.id from northstar.memberships m
      where m.tenant_id = current_setting('app.tenant_id', true)::uuid
        and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
        and m.status = 'active'));

-- The list, newest first, one partial index per kind.
create index actions_failed on northstar.actions (tenant_id, updated_at, id) where status = 'failed';
create index step_runs_stopped on northstar.step_runs (tenant_id, updated_at, id) where status = 'stopped';
create index timers_follow_ups_unsent on northstar.timers (tenant_id, updated_at, id)
  where type = 'follow_up' and status = 'done' and reason is not null;
create index events_failed on northstar.events (tenant_id, processed_at, id) where outcome = 'failed';
create index events_delivery_failed on northstar.events (tenant_id, received_at, id)
  where type = 'message.status' and payload ->> 'status' = 'failed';
create index message_templates_category_changed on northstar.message_templates (tenant_id, category_changed_at, id)
  where category_changed_at is not null;

-- Acknowledge takes an Idempotency-Key (P21); target_id names the acknowledgement.
alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge'));
