-- Step 4.8: a member's messages by conversation (data-model.md section 13; workflow-spec.md section 11, The score
-- dashboard). The score dashboard's Hot leads not contacted asks, per lead, whether a member has written in its
-- conversation since the lead was created. A member's reply names no lead (step 3.5b: it belongs to the conversation),
-- so the conversation and the time are the lookup. Partial, so it holds only staff messages, a small share of a
-- conversation's, rather than the inbox index's every message.
create index messages_staff_by_conversation on northstar.messages (tenant_id, conversation_id, created_at desc)
  where sender_type = 'staff';
