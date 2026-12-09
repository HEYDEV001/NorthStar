-- Step 3.9c: the job step's tasks, a follow-up's after_last task and the overdue escalation (W30)
-- (workflow-spec.md sections 3, 5, 8, 10 and 15; data-model.md sections 6, 8, 10, 12 and 13).
--
-- The engine opens tasks of its own: a job step's, and a follow-up's final firing's. Each is keyed by what opened it
-- (source_key), so it is opened once (P1). On a lead with no assignee such a task is unowned until the lead is
-- assigned; only a task the system opened may be. Every task with a due time gets one task_overdue timer, which names
-- the task and belongs to no stage entry, like an approval reminder. An unowned task found overdue is listed for the
-- admins (overdue_task).

alter table northstar.tasks
  alter column owner_membership_id drop not null,
  add column source_key text check (char_length(source_key) between 1 and 200),
  add constraint tasks_source_key unique (tenant_id, source_key),
  -- Only a task the system opens names what opened it.
  add constraint tasks_source_key_system check (source_key is null or created_by_membership_id is null),
  -- A task names its owner, unless the system opened it (on a lead with no assignee).
  add constraint tasks_owner_unless_system check (
    owner_membership_id is not null or (created_by_membership_id is null and source_key is not null));

grant insert (source_key) on northstar.tasks to app_user;

-- Staff see and write only the tasks of leads assigned to them (P11), and never a task with no owner, which is the
-- admins' alone.
drop policy tasks_staff_assigned on northstar.tasks;
create policy tasks_staff_assigned on northstar.tasks
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and tasks.owner_membership_id is not null
        and exists (
          select from northstar.leads l
          where l.tenant_id = tasks.tenant_id
            and l.id = tasks.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  )
  with check (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and tasks.owner_membership_id is not null
        and exists (
          select from northstar.leads l
          where l.tenant_id = tasks.tenant_id
            and l.id = tasks.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  );

-- Through app_user a task's status moves only from open, and its owner changes only while it is open, in an admin's
-- transaction (a reassignment): never to null, and from null only to the lead's own assignee, which the reassignment
-- has just set. An operator's own login may correct either.
create or replace function northstar.refuse_task_change() returns trigger
language plpgsql
as $$
begin
  if current_user <> 'app_user' then
    return new;
  end if;
  if new.status is distinct from old.status and old.status <> 'open' then
    raise exception 'A task is done or cancelled once' using errcode = 'NST01';
  end if;
  if new.owner_membership_id is distinct from old.owner_membership_id then
    if old.status <> 'open' or current_setting('app.role', true) is distinct from 'admin' then
      raise exception 'Only an admin moves an open task' using errcode = 'NST01';
    end if;
    if new.owner_membership_id is null then
      raise exception 'A task''s owner is never taken away' using errcode = 'NST01';
    end if;
    if old.owner_membership_id is null
       and new.owner_membership_id is distinct from (
         select l.assigned_membership_id from northstar.leads l
         where l.tenant_id = new.tenant_id and l.id = new.lead_id) then
      raise exception 'An unowned task goes only to its lead''s assignee' using errcode = 'NST01';
    end if;
  end if;
  return new;
end
$$;

-- A task's overdue timer: names the task, no stage entry, one attempt.
alter table northstar.timers drop constraint timers_type_check;
alter table northstar.timers drop constraint timers_step_complete;
alter table northstar.timers drop constraint timers_reminder_complete;

alter table northstar.timers
  add column task_id uuid,
  add constraint timers_type_check
    check (type in ('follow_up', 'review_request', 'approval_reminder', 'task_overdue')),
  add constraint timers_task_fk foreign key (tenant_id, task_id) references northstar.tasks (tenant_id, id),
  -- A step's timer (the review request's) names its step; a follow-up, a reminder and an overdue timer never do.
  add constraint timers_step_complete check (
    (step_index is null) = (step_action is null)
    and (step_index is null) = (type in ('follow_up', 'approval_reminder', 'task_overdue'))
    and (step_index is null
         or (step_index between 0 and 9 and step_action ~ '^[a-z][a-z0-9_]{0,63}$' and attempt = 1))),
  -- A reminder, and only a reminder, names its action; a reminder and an overdue timer, and only those, have no stage
  -- entry; a reminder has two attempts.
  add constraint timers_reminder_complete check (
    (type = 'approval_reminder') = (action_id is not null)
    and (type in ('approval_reminder', 'task_overdue')) = (stage_entry_id is null)
    and (type <> 'approval_reminder' or attempt in (1, 2))),
  -- An overdue timer, and only one, names its task; it has one attempt.
  add constraint timers_task_complete check (
    (type = 'task_overdue') = (task_id is not null)
    and (type <> 'task_overdue' or attempt = 1));

grant insert (task_id) on northstar.timers to app_user;

-- A task's overdue timer: cancelled with the task.
create index timers_by_task on northstar.timers (tenant_id, task_id) where task_id is not null;
-- The needs-attention list's overdue_task: overdue timers that found their task open, newest first.
create index timers_tasks_overdue on northstar.timers (tenant_id, updated_at, id)
  where type = 'task_overdue' and status = 'done';

alter table northstar.attention_acknowledgements drop constraint attention_acknowledgements_kind_check;
alter table northstar.attention_acknowledgements
  add constraint attention_acknowledgements_kind_check
  check (kind in ('failed_action', 'unsent_follow_up', 'delivery_failed', 'event_failed',
                  'template_category_changed', 'overdue_task'));
