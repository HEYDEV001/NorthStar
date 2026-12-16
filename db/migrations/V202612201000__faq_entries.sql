-- Step 4.3a: the business's FAQ, the only source the AI may answer from (workflow-spec.md section 11, How step 4.3a
-- builds the FAQ; data-model.md sections 3, 4 and 12; decided 16 Dec 2026, the 4.3 plan).

-- Active means approved: the AI is given every active entry and never an inactive one. Never deleted, only made
-- inactive. At most 50 active entries per business, which the app checks under a lock per business. Runs as migrator,
-- so app_user gets select, insert and update by default: narrowed to these columns; delete is never granted.
create table northstar.faq_entries (
  id                       uuid primary key default gen_random_uuid(),
  tenant_id                uuid not null references northstar.tenants (id),
  question                 text not null check (char_length(question) between 1 and 300),
  answer                   text not null check (char_length(answer) between 1 and 1000),
  is_active                boolean not null default true,
  updated_by_membership_id uuid,
  created_at               timestamptz not null default now(),
  updated_at               timestamptz not null default now(),
  unique (tenant_id, id),
  constraint faq_entries_updated_by_fk
    foreign key (tenant_id, updated_by_membership_id) references northstar.memberships (tenant_id, id)
);

create trigger faq_entries_set_updated_at before update on northstar.faq_entries
  for each row execute function northstar.set_updated_at();

revoke insert, update on northstar.faq_entries from app_user;
grant insert (id, tenant_id, question, answer, updated_by_membership_id) on northstar.faq_entries to app_user;
grant update (question, answer, is_active, updated_by_membership_id) on northstar.faq_entries to app_user;

alter table northstar.faq_entries enable row level security;
alter table northstar.faq_entries force row level security;
create policy tenant_isolation on northstar.faq_entries for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Admins and the system actor only: staff never see or write one. Restrictive, so it only narrows tenant_isolation.
create policy faq_entries_admin_only on northstar.faq_entries
  as restrictive for all to app_user
  using (current_setting('app.role', true) in ('admin', 'system'))
  with check (current_setting('app.role', true) in ('admin', 'system'));

-- The FAQ's two writes take an Idempotency-Key (P21).
alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip', 'automation.pause', 'automation.resume', 'lead.reassign', 'lead.delete',
                       'note.create', 'note.delete', 'task.create', 'task.complete', 'task.cancel',
                       'workflow.migrate', 'workflow.republish', 'faq.create', 'faq.update'));
