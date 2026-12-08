-- Step 3.9a: an admin reassigns a lead (P5) or soft deletes it (P6) (workflow-spec.md sections 3, 6 and 8;
-- data-model.md sections 3, 6 and 10).
--
-- Reassignment sets the lead's assignee (and its conversation's) and writes a 'reassigned' timeline row; a delete sets
-- deleted_at, once. The app checks both are an admin's; this trigger is the database's backstop for the app's login.

-- Through app_user, a lead's assignee changes only in an admin's transaction, and deleted_at is set only in one, once,
-- and never cleared. Inserts are not checked (manual entry and the inbound job assign a new lead), and an operator's
-- own login (migrator) may correct either.
create function northstar.refuse_lead_admin_only_change() returns trigger
language plpgsql
as $$
begin
  if current_user <> 'app_user' then
    return new;
  end if;
  if new.deleted_at is distinct from old.deleted_at
     and (old.deleted_at is not null or current_setting('app.role', true) is distinct from 'admin') then
    raise exception 'Only an admin deletes a lead, once' using errcode = 'NSL02';
  end if;
  if new.assigned_membership_id is distinct from old.assigned_membership_id
     and current_setting('app.role', true) is distinct from 'admin' then
    raise exception 'Only an admin reassigns a lead' using errcode = 'NSL02';
  end if;
  return new;
end
$$;

create trigger leads_admin_only_changes before update of assigned_membership_id, deleted_at on northstar.leads
  for each row
  when (new.assigned_membership_id is distinct from old.assigned_membership_id
        or new.deleted_at is distinct from old.deleted_at)
  execute function northstar.refuse_lead_admin_only_change();

-- An admin's reassignment of a lead (data: from, to, reason; the admin as actor; no ref).
alter table northstar.timeline_events drop constraint timeline_events_type_check;
alter table northstar.timeline_events
  add constraint timeline_events_type_check
  check (type in ('stage_changed', 'step', 'timer', 'approval', 'reassigned'));

alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip', 'automation.pause', 'automation.resume', 'lead.reassign', 'lead.delete'));
