-- Step 3.4a: a lead a member enters by hand (step 2.10) records lead.created in the same transaction, so the engine
-- sees it (workflow-spec.md section 6). An inbound lead records none: its first message.received says it opened.
alter table northstar.events drop constraint events_type_check;
alter table northstar.events
  add constraint events_type_check
  check (type in ('message.received', 'message.status', 'button.clicked', 'optout.received', 'ai.fields_extracted',
                  'ai.escalation', 'payment.captured', 'payment.link_expired', 'payment.failed', 'refund.processed',
                  'timer.fired', 'staff.action', 'calendar.changed', 'sheet.edited', 'integration.disconnected',
                  'lead.created'));
