-- Step 4.4a: every value an AI turn extracted, or a member set, for a lead's field, with where it came from
-- (workflow-spec.md section 11, How step 4.4a stores the fields a turn extracts; data-model.md sections 6, 12 and 13;
-- decided 17 Dec 2026, the 4.4 plan).

-- One row per value. The lead's own columns hold its current values; the latest accepted row per field says who set it.
-- Insert-only (data-model.md section 12): runs as migrator, so app_user gets select, insert and update by default;
-- update is revoked, delete is never granted, created_at is the database's. It is clock_timestamp(), not the
-- transaction's start: rows are written under the lead's lock, so their times then follow the order they were written
-- in, whichever transaction began first.
create table northstar.lead_fields (
  id                uuid primary key default gen_random_uuid(),
  tenant_id         uuid not null references northstar.tenants (id),
  lead_id           uuid not null,
  field             text not null
                      check (field in ('service', 'date', 'time', 'location', 'budget')
                             or field ~ '^requirements\.[a-z][a-z0-9_]{0,49}$'),
  value             jsonb not null
                      check (jsonb_typeof(value) in ('string', 'number') and octet_length(value::text) <= 4096),
  confidence        numeric(3, 2) check (confidence between 0 and 1),
  source_message_id uuid,
  set_by            text not null check (set_by in ('ai', 'staff')),
  outcome           text not null check (outcome in ('accepted', 'unclear', 'staff_value_kept')),
  action_id         uuid,
  stage_entry_id    uuid,
  created_at        timestamptz not null default clock_timestamp(),
  unique (tenant_id, id),
  constraint lead_fields_one_per_turn unique (tenant_id, action_id, field),
  -- The AI's value names its confidence, its source message and its turn; a member's is used as it is, and names none.
  constraint lead_fields_provenance check (
    case set_by
      when 'ai' then confidence is not null and source_message_id is not null and action_id is not null
                     and stage_entry_id is not null
      else outcome = 'accepted' and confidence is null and source_message_id is null and action_id is null
           and stage_entry_id is null
    end),
  constraint lead_fields_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id),
  constraint lead_fields_source_message_fk
    foreign key (tenant_id, source_message_id) references northstar.messages (tenant_id, id),
  constraint lead_fields_action_fk foreign key (tenant_id, action_id) references northstar.actions (tenant_id, id)
);

-- A lead's field values, the latest of each first.
create index lead_fields_by_lead on northstar.lead_fields (tenant_id, lead_id, field, created_at desc, id desc);

revoke insert, update on northstar.lead_fields from app_user;
grant insert (tenant_id, lead_id, field, value, confidence, source_message_id, set_by, outcome, action_id,
              stage_entry_id)
  on northstar.lead_fields to app_user;

alter table northstar.lead_fields enable row level security;
alter table northstar.lead_fields force row level security;
create policy tenant_isolation on northstar.lead_fields for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see and write only the fields of leads assigned to their own active membership (P11), as with the lead itself;
-- admins and the system actor see the tenant's. Restrictive, so it only ever narrows tenant_isolation.
create policy lead_fields_staff_assigned on northstar.lead_fields
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.leads l
          where l.tenant_id = lead_fields.tenant_id
            and l.id = lead_fields.lead_id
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
          where l.tenant_id = lead_fields.tenant_id
            and l.id = lead_fields.lead_id
            and l.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  );

-- The AI's values are the system actor's to write, and a member's are a member's: neither passes for the other.
create policy lead_fields_set_by_own on northstar.lead_fields
  as restrictive for insert to app_user
  with check (
    (set_by = 'ai' and current_setting('app.role', true) = 'system')
    or (set_by = 'staff' and current_setting('app.role', true) in ('admin', 'staff')));
