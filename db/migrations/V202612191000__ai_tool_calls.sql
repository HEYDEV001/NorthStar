-- Step 4.2: the record of every part of an AI turn's answer the check saw (workflow-spec.md section 11, How step 4.2
-- builds this; data-model.md sections 10, 12 and 13; decided 15 Dec 2026, the 4.2 plan).

-- One row per part: an extracted field, a tool call or the escalation, with its outcome and, unless accepted, a fixed
-- code. Names, stage keys, codes and IDs only: never the arguments or the values, which can hold the client's words.
-- Insert-only (data-model.md section 12): runs as migrator, so app_user gets select, insert and update by default;
-- update is revoked, delete is never granted, created_at is the database's.
create table northstar.ai_tool_calls (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references northstar.tenants (id),
  lead_id        uuid not null,
  action_id      uuid not null,
  attempt        smallint not null check (attempt >= 1),
  part_index     smallint not null check (part_index >= 0),
  kind           text not null check (kind in ('field', 'tool', 'escalation')),
  name           text not null check (name ~ '^[a-z][a-z0-9_]{0,63}$|^requirements\.[a-z][a-z0-9_]{0,49}$'),
  stage          text not null check (stage ~ '^[a-z][a-z0-9_]{0,49}$'),
  stage_entry_id uuid not null,
  outcome        text not null check (outcome in ('accepted', 'refused', 'discarded')),
  code           text check (code ~ '^[a-z0-9_]{1,64}$'),
  model          text not null check (char_length(model) between 1 and 200),
  prompt_version text not null check (char_length(prompt_version) between 1 and 100),
  created_at     timestamptz not null default now(),
  unique (tenant_id, id),
  constraint ai_tool_calls_one_per_part unique (tenant_id, action_id, attempt, part_index),
  constraint ai_tool_calls_code_when_not_accepted check ((outcome = 'accepted') = (code is null)),
  constraint ai_tool_calls_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint ai_tool_calls_action_fk foreign key (tenant_id, action_id) references northstar.actions (tenant_id, id)
);

revoke insert, update on northstar.ai_tool_calls from app_user;
grant insert (tenant_id, lead_id, action_id, attempt, part_index, kind, name, stage, stage_entry_id, outcome, code,
              model, prompt_version)
  on northstar.ai_tool_calls to app_user;

alter table northstar.ai_tool_calls enable row level security;
alter table northstar.ai_tool_calls force row level security;
create policy tenant_isolation on northstar.ai_tool_calls for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Admins and the system actor only: staff never see or write one. Restrictive, so it only narrows tenant_isolation.
create policy ai_tool_calls_admin_only on northstar.ai_tool_calls
  as restrictive for all to app_user
  using (current_setting('app.role', true) in ('admin', 'system'))
  with check (current_setting('app.role', true) in ('admin', 'system'));
