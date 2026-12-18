-- Step 4.6b: every AI score of a lead, written with the lead's score, band and score_reasons by the score step's
-- score_lead action (workflow-spec.md section 11, How step 4.6b scores a lead; data-model.md sections 6, 12 and 13;
-- decided 18 Dec 2026, the 4.6 plan).

-- One row per score. The lead's own columns hold its latest; step 4.8 reads the history. Insert-only (data-model.md
-- section 12): runs as migrator, so app_user gets select, insert and update by default; update is revoked, delete is
-- never granted, created_at is the database's (clock_timestamp(), as lead_fields': rows are written under the lead's
-- lock, so their times follow the order they were written in).
create table northstar.lead_score_history (
  id             uuid primary key default gen_random_uuid(),
  tenant_id      uuid not null references northstar.tenants (id),
  lead_id        uuid not null,
  score          smallint not null check (score between 0 and 100),
  band           text not null check (band in ('hot', 'warm', 'cold')),
  -- 1 to 5 fixed codes, most important first: never the model's own text.
  reasons        jsonb not null
                   check (jsonb_typeof(reasons) = 'array'
                          and jsonb_array_length(reasons) between 1 and 5
                          and reasons <@ '["clear_needs", "vague_needs", "ready_to_book", "just_browsing", "engaged",
                                           "disengaged", "comparing_providers", "suspicious_content",
                                           "not_a_real_enquiry"]'::jsonb),
  model          text not null check (length(model) between 1 and 200),
  prompt_version text not null check (prompt_version ~ '^[a-z][a-z0-9_]{0,63}/[1-9][0-9]{0,5}$'),
  -- The entry into Scored the score was made in (no FK, like lead_fields').
  stage_entry_id uuid not null,
  action_id      uuid not null,
  created_at     timestamptz not null default clock_timestamp(),
  unique (tenant_id, id),
  constraint lead_score_history_one_per_action unique (tenant_id, action_id),
  constraint lead_score_history_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint lead_score_history_action_fk
    foreign key (tenant_id, action_id) references northstar.actions (tenant_id, id)
);

-- A lead's scores, the latest first.
create index lead_score_history_by_lead
  on northstar.lead_score_history (tenant_id, lead_id, created_at desc, id desc);

revoke insert, update on northstar.lead_score_history from app_user;
grant insert (tenant_id, lead_id, score, band, reasons, model, prompt_version, stage_entry_id, action_id)
  on northstar.lead_score_history to app_user;

alter table northstar.lead_score_history enable row level security;
alter table northstar.lead_score_history force row level security;
create policy tenant_isolation on northstar.lead_score_history for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see only the scores of leads assigned to their own active membership (P11), as with the lead itself; admins
-- and the system actor see the tenant's. Restrictive, so it only ever narrows tenant_isolation.
create policy lead_score_history_staff_assigned on northstar.lead_score_history
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = lead_score_history.tenant_id
            and l.id = lead_score_history.lead_id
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
          where l.tenant_id = lead_score_history.tenant_id
            and l.id = lead_score_history.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  );

-- Only the score_lead action scores a lead: a member never writes a score.
create policy lead_score_history_system_only on northstar.lead_score_history
  as restrictive for insert to app_user
  with check (current_setting('app.role', true) = 'system');
