-- Step 3.7d: approval reminders (W35; workflow-spec.md sections 8 and 9; data-model.md sections 6 and 13).
--
-- An action of a lead that waits for review is reminded twice, both counted from when it started waiting: attempt 1
-- after 30 minutes (its approver), attempt 2 after 2 hours (the admins). Each is a timers row of type
-- approval_reminder that names the action and belongs to no stage entry: it ends with its action (decided or closed),
-- never with a stage change. Written once, at the insert (the insert grant names its columns).
alter table northstar.timers drop constraint timers_type_check;
alter table northstar.timers drop constraint timers_step_complete;

alter table northstar.timers
  alter column stage_entry_id drop not null,
  add column action_id uuid,
  add constraint timers_type_check check (type in ('follow_up', 'review_request', 'approval_reminder')),
  add constraint timers_action_fk foreign key (tenant_id, action_id) references northstar.actions (tenant_id, id),
  -- A step's timer (the review request's) names its step; a follow-up and a reminder never do.
  add constraint timers_step_complete check (
    (step_index is null) = (step_action is null)
    and (step_index is null) = (type in ('follow_up', 'approval_reminder'))
    and (step_index is null
         or (step_index between 0 and 9 and step_action ~ '^[a-z][a-z0-9_]{0,63}$' and attempt = 1))),
  -- A reminder, and only a reminder, names its action and no stage entry; it has two attempts.
  add constraint timers_reminder_complete check (
    (type = 'approval_reminder') = (action_id is not null)
    and (type = 'approval_reminder') = (stage_entry_id is null)
    and (type <> 'approval_reminder' or attempt in (1, 2)));

grant insert (action_id) on northstar.timers to app_user;

-- An action's reminders: cancelled with it, and listed with it while it waits.
create index timers_by_action on northstar.timers (tenant_id, action_id) where action_id is not null;
