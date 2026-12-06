-- Step 3.8b: Retry and Skip of a stopped step (workflow-spec.md sections 6 and 10; data-model.md sections 3 and 10).
--
-- Both take an Idempotency-Key (P21): target_id names the staff.action event the Retry or Skip recorded. The engine
-- processes that event as member_step: already done, it moves nothing, then runs the lead's steps.
--
-- Nothing else changes in the schema: a stopped step_runs row may already start again (status and reason are
-- app_user's to update, and step_runs_reason_complete holds for a started run with its reason cleared), a skipped
-- action is already a status of actions, and the timeline's step rows already take a staff actor.
alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip'));

alter table northstar.events drop constraint events_outcome_check;
alter table northstar.events
  add constraint events_outcome_check
  check (outcome in ('recorded_before_engine', 'no_lead', 'not_found', 'version_unsupported', 'opted_out',
                     'member_move', 'automation_paused', 'moved', 'unchanged', 'not_allowed', 'no_exit',
                     'condition_false', 'condition_unknown', 'stale_entry', 'timer_cancelled', 'member_step',
                     'failed'));
