-- Step 3.8c: the business's automation switch, the per-business kill switch (workflow-spec.md sections 8, 10 and 13;
-- data-model.md sections 3, 6, 12 and 13).
--
-- While an admin has paused it, the engine goes on, and every automated action that messages a client is held when it
-- is claimed: paused as blocked 'automation_held', keeping its attempts and time. Timers that message the client are
-- held when they fall due (held_since). Resuming releases both in the transaction that clears the switch; the action
-- sweep releases what a resume could not lock, in a running business.

-- The switch: when it was paused and by which member, both or neither, the member one of this business's.
alter table northstar.tenants
  add column automation_paused_at timestamptz,
  add column automation_paused_by_membership_id uuid,
  add constraint tenants_automation_pause_complete
    check ((automation_paused_at is null) = (automation_paused_by_membership_id is null)),
  add constraint tenants_automation_paused_by_fk
    foreign key (id, automation_paused_by_membership_id) references northstar.memberships (tenant_id, id);

-- tenant_update already lets only an admin of the business update its row.
grant update (automation_paused_at, automation_paused_by_membership_id) on northstar.tenants to app_user;

-- A timer held while paused: the time it was due to fire when its job first held it. Only a timer that messages the
-- client (a follow-up, its final firing included, and a review request's) is ever held.
alter table northstar.timers
  add column held_since timestamptz,
  add constraint timers_held_client_facing
    check (held_since is null or type in ('follow_up', 'review_request'));

grant update (held_since) on northstar.timers to app_user;

-- A business's held actions: released by a resume and by the action sweep, and counted for the switch's answer.
create index actions_held on northstar.actions (tenant_id, id)
  where status = 'paused' and last_error_class = 'blocked' and last_error_code = 'automation_held';

alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip', 'automation.pause', 'automation.resume'));

-- The action sweep's tenant scan (step 1.10) also finds a running business that still has held actions (a claim that
-- read the switch just before a resume committed, or one a resume found locked), so its sweep releases them. Same
-- signature, owner and grants: tenant IDs only.
create or replace function northstar.tenants_with_due_actions()
returns table (tenant_id uuid)
language sql
stable
security definer
set search_path = pg_catalog, pg_temp
as $$
  select a.tenant_id
  from northstar.actions a
  where (a.status = 'pending' and a.next_attempt_at <= now())
     or (a.status = 'processing' and a.lease_expires_at <= now())
  union
  select a.tenant_id
  from northstar.actions a
  join northstar.tenants t on t.id = a.tenant_id
  where a.status = 'paused' and a.last_error_class = 'blocked' and a.last_error_code = 'automation_held'
    and t.automation_paused_at is null
$$;
