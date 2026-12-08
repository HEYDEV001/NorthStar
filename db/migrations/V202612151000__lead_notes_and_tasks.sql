-- Step 3.9b: a lead's notes and members' tasks (workflow-spec.md sections 3 and 6; data-model.md sections 3, 8, 10, 12
-- and 13).
--
-- A note is a member's free text on a lead, or a logged call; deleting it clears its text and keeps the row as a
-- tombstone. A task is work on a lead for one member: open, then done or cancelled, once. Both are lifecycle tables:
-- insert, and update of the listed columns only; never deleted. The timeline references them by ID, never their text.

create table northstar.notes (
  id                       uuid primary key default gen_random_uuid(),
  tenant_id                uuid not null references northstar.tenants (id),
  lead_id                  uuid not null,
  kind                     text not null check (kind in ('note', 'call')),
  body                     text check (char_length(body) between 1 and 4000),
  author_membership_id     uuid not null,
  created_at               timestamptz not null default now(),
  deleted_at               timestamptz,
  deleted_by_membership_id uuid,
  unique (tenant_id, id),
  -- A deletion names its member, and leaves the text cleared.
  constraint notes_deletion_complete check (
    (deleted_at is null) = (deleted_by_membership_id is null) and (deleted_at is null or body is null)),
  constraint notes_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint notes_author_fk
    foreign key (tenant_id, author_membership_id) references northstar.memberships (tenant_id, id),
  constraint notes_deleted_by_fk
    foreign key (tenant_id, deleted_by_membership_id) references northstar.memberships (tenant_id, id)
);

-- A lead's notes, newest first, paged by (created_at, id).
create index notes_by_lead on northstar.notes (tenant_id, lead_id, created_at desc, id desc);

revoke insert, update on northstar.notes from app_user;
grant insert (id, tenant_id, lead_id, kind, body, author_membership_id) on northstar.notes to app_user;
grant update (body, deleted_at, deleted_by_membership_id) on northstar.notes to app_user;

alter table northstar.notes enable row level security;
alter table northstar.notes force row level security;
create policy tenant_isolation on northstar.notes for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only the notes of leads assigned to their own active membership (P11), as with the lead's
-- timers; admins and the system actor see the tenant's.
create policy notes_staff_assigned on northstar.notes
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = notes.tenant_id
            and l.id = notes.lead_id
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
          where l.tenant_id = notes.tenant_id
            and l.id = notes.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  );

-- A note is written by an admin or a staff member, only as its author.
create policy notes_member_own on northstar.notes
  as restrictive for insert to app_user
  with check (
    current_setting('app.role', true) in ('admin', 'staff')
    and author_membership_id = (
      select m.id from northstar.memberships m
      where m.tenant_id = current_setting('app.tenant_id', true)::uuid
        and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
        and m.status = 'active'));

-- An admin deletes any note, a staff member only one they wrote; the deleter recorded is the caller.
create policy notes_author_or_admin_update on northstar.notes
  as restrictive for update to app_user
  using (
    current_setting('app.role', true) = 'admin'
    or (current_setting('app.role', true) = 'staff'
        and author_membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')))
  with check (
    deleted_by_membership_id = (
      select m.id from northstar.memberships m
      where m.tenant_id = current_setting('app.tenant_id', true)::uuid
        and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
        and m.status = 'active'));

-- Through app_user a note's text is never written again, only cleared, and a deletion is final. An operator's own
-- login may correct either.
create function northstar.refuse_note_rewrite() returns trigger
language plpgsql
as $$
begin
  if current_user <> 'app_user' then
    return new;
  end if;
  if new.body is not null and new.body is distinct from old.body then
    raise exception 'A note''s text is never rewritten' using errcode = 'NSN01';
  end if;
  if old.deleted_at is not null
     and (new.deleted_at is distinct from old.deleted_at
          or new.deleted_by_membership_id is distinct from old.deleted_by_membership_id) then
    raise exception 'A note''s deletion is final' using errcode = 'NSN01';
  end if;
  return new;
end
$$;

create trigger notes_tombstone_only before update on northstar.notes
  for each row execute function northstar.refuse_note_rewrite();

create table northstar.tasks (
  id                       uuid primary key default gen_random_uuid(),
  tenant_id                uuid not null references northstar.tenants (id),
  lead_id                  uuid not null,
  title                    text not null check (char_length(title) between 1 and 200),
  owner_membership_id      uuid not null,
  due_at                   timestamptz,
  status                   text not null default 'open' check (status in ('open', 'done', 'cancelled')),
  completed_at             timestamptz,
  cancel_reason            text check (cancel_reason ~ '^[a-z][a-z0-9_]{0,63}$'),
  created_by_membership_id uuid,
  created_at               timestamptz not null default now(),
  updated_at               timestamptz not null default now(),
  unique (tenant_id, id),
  constraint tasks_done_complete check ((status = 'done') = (completed_at is not null)),
  constraint tasks_cancel_complete check ((status = 'cancelled') = (cancel_reason is not null)),
  constraint tasks_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint tasks_owner_fk
    foreign key (tenant_id, owner_membership_id) references northstar.memberships (tenant_id, id),
  constraint tasks_created_by_fk
    foreign key (tenant_id, created_by_membership_id) references northstar.memberships (tenant_id, id)
);

create trigger tasks_set_updated_at before update on northstar.tasks
  for each row execute function northstar.set_updated_at();

-- A lead's open tasks: its page, their cancellation when it closes or is deleted, their move when it is reassigned.
create index tasks_open_by_lead on northstar.tasks (tenant_id, lead_id) where status = 'open';

revoke insert, update on northstar.tasks from app_user;
grant insert (id, tenant_id, lead_id, title, owner_membership_id, due_at, created_by_membership_id)
  on northstar.tasks to app_user;
grant update (owner_membership_id, status, completed_at, cancel_reason) on northstar.tasks to app_user;

alter table northstar.tasks enable row level security;
alter table northstar.tasks force row level security;
create policy tenant_isolation on northstar.tasks for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only the tasks of leads assigned to their own active membership (P11), as with notes.
create policy tasks_staff_assigned on northstar.tasks
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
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

-- Who opens a task: the system actor any (step 3.9c's job step); an admin only as its creator; a staff member only as
-- its creator and its owner.
create policy tasks_member_own on northstar.tasks
  as restrictive for insert to app_user
  with check (
    current_setting('app.role', true) = 'system'
    or (current_setting('app.role', true) = 'admin'
        and created_by_membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active'))
    or (current_setting('app.role', true) = 'staff'
        and created_by_membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')
        and owner_membership_id = created_by_membership_id));

-- Through app_user a task's status moves only from open, and its owner changes only while it is open, in an admin's
-- transaction (a reassignment). An operator's own login may correct either.
create function northstar.refuse_task_change() returns trigger
language plpgsql
as $$
begin
  if current_user <> 'app_user' then
    return new;
  end if;
  if new.status is distinct from old.status and old.status <> 'open' then
    raise exception 'A task is done or cancelled once' using errcode = 'NST01';
  end if;
  if new.owner_membership_id is distinct from old.owner_membership_id
     and (old.status <> 'open' or current_setting('app.role', true) is distinct from 'admin') then
    raise exception 'Only an admin moves an open task' using errcode = 'NST01';
  end if;
  return new;
end
$$;

create trigger tasks_status_forward before update on northstar.tasks
  for each row execute function northstar.refuse_task_change();

-- The timeline's note and task rows (data-model.md section 10).
alter table northstar.timeline_events drop constraint timeline_events_type_check;
alter table northstar.timeline_events
  add constraint timeline_events_type_check
  check (type in ('stage_changed', 'step', 'timer', 'approval', 'reassigned', 'note', 'task'));
alter table northstar.timeline_events drop constraint timeline_events_ref_table_check;
alter table northstar.timeline_events
  add constraint timeline_events_ref_table_check check (ref_table in ('events', 'messages', 'actions', 'notes', 'tasks'));

alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip', 'automation.pause', 'automation.resume', 'lead.reassign', 'lead.delete',
                       'note.create', 'note.delete', 'task.create', 'task.complete', 'task.cancel'));
