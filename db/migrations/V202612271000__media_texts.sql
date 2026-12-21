-- Step 4.5b: what the AI reads in a client's voice note or image, and the event a finished download records
-- (workflow-spec.md sections 6 and 11, How step 4.5b answers voice notes, images and locations; data-model.md sections
-- 4, 6, 12 and 13; decided 20 Dec 2026, the 4.5 plan).

-- message.media: a client's voice note's or image's download has ended, its file stored or not.
alter table northstar.events drop constraint events_type_check;
alter table northstar.events
  add constraint events_type_check
  check (type in ('message.received', 'message.status', 'button.clicked', 'optout.received', 'ai.fields_extracted',
                  'ai.escalation', 'payment.captured', 'payment.link_expired', 'payment.failed', 'refund.processed',
                  'timer.fired', 'staff.action', 'calendar.changed', 'sheet.edited', 'integration.disconnected',
                  'lead.created', 'action.succeeded', 'action.failed', 'message.media'));

-- One row per voice note or image, written once by the AI's turn that read it: its transcript or description, or the
-- fixed code of why there is none. Insert-only (data-model.md section 12): runs as migrator, so app_user gets select,
-- insert and update by default; update is revoked, delete is never granted, created_at is the database's.
create table northstar.media_texts (
  id         uuid primary key default gen_random_uuid(),
  tenant_id  uuid not null references northstar.tenants (id),
  message_id uuid not null,
  kind       text not null check (kind in ('transcript', 'description')),
  -- The client's own words, or made from what they sent: never logged.
  text       text check (length(text) between 1 and 10000),
  reason     text check (reason ~ '^[a-z0-9_]{1,64}$'),
  model      text check (length(model) between 1 and 200),
  created_at timestamptz not null default clock_timestamp(),
  unique (tenant_id, id),
  constraint media_texts_one_per_message unique (tenant_id, message_id),
  constraint media_texts_text_or_reason check ((text is null) = (reason is not null)),
  constraint media_texts_model_with_text check ((model is null) = (text is null)),
  constraint media_texts_message_fk
    foreign key (tenant_id, message_id) references northstar.messages (tenant_id, id)
);

revoke insert, update on northstar.media_texts from app_user;
grant insert (tenant_id, message_id, kind, text, reason, model) on northstar.media_texts to app_user;

alter table northstar.media_texts enable row level security;
alter table northstar.media_texts force row level security;
create policy tenant_isolation on northstar.media_texts for all to app_user
  using (tenant_id = current_setting('app.tenant_id', true)::uuid)
  with check (tenant_id = current_setting('app.tenant_id', true)::uuid);

-- Staff see only the texts of messages in conversations assigned to their own active membership (P11), as with the
-- messages themselves; admins and the system actor see the tenant's. Restrictive, so it only ever narrows
-- tenant_isolation.
create policy media_texts_staff_assigned on northstar.media_texts
  as restrictive for all to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.messages msg
          join northstar.conversations c on c.tenant_id = msg.tenant_id and c.id = msg.conversation_id
          where msg.tenant_id = media_texts.tenant_id
            and msg.id = media_texts.message_id
            and c.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  )
  with check (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and exists (
          select from northstar.messages msg
          join northstar.conversations c on c.tenant_id = msg.tenant_id and c.id = msg.conversation_id
          where msg.tenant_id = media_texts.tenant_id
            and msg.id = media_texts.message_id
            and c.assigned_membership_id = (
              select m.id from northstar.memberships m
              where m.tenant_id = current_setting('app.tenant_id', true)::uuid
                and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
                and m.status = 'active')))
  );

-- Only the AI's turn reads media: a member never writes a transcript or a description.
create policy media_texts_system_only on northstar.media_texts
  as restrictive for insert to app_user
  with check (current_setting('app.role', true) = 'system');
