-- Step 3.6c: a step's timer, the review request's (workflow-spec.md sections 5, 6 and 8; data-model.md sections 6 and 13).
--
-- A step whose send comes later schedules a timer of its own type for its stage entry and step: step_index and
-- step_action name the step and the action name its send takes, set together on a step's timer and never on a
-- follow-up, whose attempts and final firing are the only timers with more than one attempt. Written once, at the
-- insert (its insert grant names its columns).
alter table northstar.timers drop constraint timers_type_check;
alter table northstar.timers
  add constraint timers_type_check check (type in ('follow_up', 'review_request')),
  add column step_index smallint,
  add column step_action text,
  add constraint timers_step_complete check (
    (step_index is null) = (step_action is null)
    and (step_index is null) = (type = 'follow_up')
    and (step_index is null
         or (step_index between 0 and 9 and step_action ~ '^[a-z][a-z0-9_]{0,63}$' and attempt = 1)));

grant insert (step_index, step_action) on northstar.timers to app_user;

-- A stage entry's step timers, which the step runner reads to see whether a step's timer is still open.
create index timers_stage_entry_step on northstar.timers (tenant_id, stage_entry_id, step_index)
  where step_index is not null;
