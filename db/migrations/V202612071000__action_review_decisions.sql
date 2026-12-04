-- Step 3.7b: deciding an action that waits for review (workflow-spec.md section 9; data-model.md sections 3, 6, 10
-- and 13).
--
-- A decision records the member (approver_membership_id), the time (approved_at) and the decision (review_decision)
-- together, or none of them. 'edited' arrives with step 3.7c's Edit.
alter table northstar.actions
  add column review_decision text check (review_decision in ('approved', 'edited', 'rejected'));

-- Actions approved before this step were approved through step 1.10's Actions.approve.
update northstar.actions set review_decision = 'approved' where approver_membership_id is not null;

alter table northstar.actions
  add constraint actions_review_complete check ((review_decision is null) = (approver_membership_id is null));

grant update (review_decision) on northstar.actions to app_user;

-- The list of actions waiting for review, oldest first (GET /approvals).
create index actions_waiting_for_review on northstar.actions (tenant_id, created_at, id)
  where status = 'needs_review';

-- A lead's waiting actions, which the engine cancels as stage_changed when the lead leaves their stage entry.
create index actions_waiting_by_lead on northstar.actions (tenant_id, lead_id) where status = 'needs_review';

-- Approve, reject (and step 3.7c's edit) take an Idempotency-Key (P21); target_id names the action decided.
alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit'));

-- The timeline's approval rows: a member decided an action of the lead, referenced by its ID.
alter table northstar.timeline_events drop constraint timeline_events_type_check;
alter table northstar.timeline_events
  add constraint timeline_events_type_check check (type in ('stage_changed', 'step', 'timer', 'approval'));
alter table northstar.timeline_events drop constraint timeline_events_ref_table_check;
alter table northstar.timeline_events
  add constraint timeline_events_ref_table_check check (ref_table in ('events', 'messages', 'actions'));
