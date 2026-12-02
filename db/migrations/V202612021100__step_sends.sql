-- Step 3.5b: sends for a lead, W33's template send and the template category flag (workflow-spec.md sections 5, 6, 12
-- and 15; data-model.md sections 4, 6 and 13; integration-specs.md section 2).
--
-- The lead an outbound message was queued for: every send the engine queues for a lead's step names it, so its
-- delivery statuses are recorded on that lead. Null on inbound messages (their lead is in message.received), on staff
-- replies (they belong to the conversation) and on sends queued before this step. Written once, at the insert, like the
-- rest of a message (its insert grant names its columns); app_admin, which reads every column of messages but the
-- text, reads it too.
alter table northstar.messages
  add column lead_id uuid,
  add constraint messages_lead_outbound check (lead_id is null or direction = 'out'),
  add constraint messages_lead_fk foreign key (tenant_id, lead_id) references northstar.leads (tenant_id, id);

grant insert (lead_id) on northstar.messages to app_user;
grant select (lead_id) on northstar.messages to app_admin;

-- The failed step action an action takes the place of in its step, so the step waits for it instead: W33's template
-- send after a text send the window refused (its key is that send's key with ':template'), and step 3.8's Retry later.
-- Only on a step's action, in the same tenant, written once; a failed action is replaced at most once.
alter table northstar.actions
  add column replaces_action_id uuid,
  add constraint actions_replaces_step check (replaces_action_id is null or step_index is not null),
  add constraint actions_replaces_fk
    foreign key (tenant_id, replaces_action_id) references northstar.actions (tenant_id, id),
  add constraint actions_replaces_key unique (tenant_id, replaces_action_id);

grant insert (replaces_action_id) on northstar.actions to app_user;

-- A category Meta changed, flagged for the admin (workflow-spec.md section 12): the category the template had and Meta's
-- time for the change, set together when a stored category is replaced by another (a first category is not a change),
-- by a category webhook or the sync. A later change replaces both. Sends are not affected. Never set at an insert.
alter table northstar.message_templates
  add column previous_category text,
  add column category_changed_at timestamptz,
  add constraint message_templates_category_change_complete
    check ((previous_category is null) = (category_changed_at is null));

grant update (previous_category, category_changed_at) on northstar.message_templates to app_user;
