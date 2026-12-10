-- Step 3.11: migrating leads to the workflow's current version, and rollback by re-publishing (W36; workflow-spec.md
-- section 16; data-model.md sections 3, 6, 10 and 12; decided 10 Dec 2026, the 3.11 plan).

-- NSL01 since step 3.11: a lead's workflow version changes only by an admin's migration. Through app_user, in an
-- admin's transaction (app.role 'admin'), for a lead that is open and not deleted before and after, and only to the
-- current version of the lead's own workflow. Every other change is refused, through every role, the owner (migrator)
-- included, as step 3.1's rule refused every change. It reads the versions and the workflow with the caller's rights
-- (an admin sees the whole business's).
drop trigger leads_workflow_version_set_once on northstar.leads;
drop function northstar.refuse_lead_workflow_version_change();

create function northstar.refuse_lead_workflow_version_change() returns trigger
language plpgsql
as $$
begin
  if current_user = 'app_user'
     and current_setting('app.role', true) = 'admin'
     and old.closed_at is null and old.deleted_at is null
     and new.closed_at is null and new.deleted_at is null
     and exists (
       select 1
       from northstar.workflow_versions old_version
       join northstar.workflows w
         on w.tenant_id = old_version.tenant_id and w.id = old_version.workflow_id
       where old_version.tenant_id = old.tenant_id
         and old_version.id = old.workflow_version_id
         and w.current_version_id = new.workflow_version_id) then
    return new;
  end if;
  raise exception 'A lead''s workflow version changes only by an admin''s migration to its workflow''s current version'
    using errcode = 'NSL01';
end
$$;

create trigger leads_workflow_version_migrated_only before update of workflow_version_id on northstar.leads
  for each row when (new.workflow_version_id is distinct from old.workflow_version_id)
  execute function northstar.refuse_lead_workflow_version_change();

-- A migration's final answer, written once every lead is done: the record its Idempotency-Key names. IDs, version
-- numbers, fixed outcome codes and a count only. Insert-only (data-model.md section 12): runs as migrator, so app_user
-- gets select, insert and update by default; update is revoked, delete is never granted, created_at is the database's.
create table northstar.workflow_migrations (
  id                uuid primary key,
  tenant_id         uuid not null references northstar.tenants (id),
  workflow_id       uuid not null,
  target_version_id uuid not null,
  membership_id     uuid not null,
  answer            jsonb not null
                      check (jsonb_typeof(answer) = 'object' and octet_length(answer::text) <= 16384),
  created_at        timestamptz not null default now(),
  unique (tenant_id, id),
  constraint workflow_migrations_workflow_fk
    foreign key (tenant_id, workflow_id) references northstar.workflows (tenant_id, id),
  constraint workflow_migrations_version_fk
    foreign key (tenant_id, target_version_id) references northstar.workflow_versions (tenant_id, id),
  constraint workflow_migrations_member_fk
    foreign key (tenant_id, membership_id) references northstar.memberships (tenant_id, id)
);

revoke insert, update on northstar.workflow_migrations from app_user;
grant insert (id, tenant_id, workflow_id, target_version_id, membership_id, answer)
  on northstar.workflow_migrations to app_user;

alter table northstar.workflow_migrations enable row level security;
alter table northstar.workflow_migrations force row level security;
create policy tenant_isolation on northstar.workflow_migrations for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Admins and the system actor only: staff never see or write one. Restrictive, so it only narrows tenant_isolation.
create policy workflow_migrations_admin_only on northstar.workflow_migrations
  as restrictive for all to app_user
  using (current_setting('app.role', true) in ('admin', 'system'))
  with check (current_setting('app.role', true) in ('admin', 'system'));

alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip', 'automation.pause', 'automation.resume', 'lead.reassign', 'lead.delete',
                       'note.create', 'note.delete', 'task.create', 'task.complete', 'task.cancel',
                       'workflow.migrate', 'workflow.republish'));
