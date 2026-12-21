-- Step 4.5c (W5): the business's reply language (workflow-spec.md section 11, How step 4.5c chooses the language;
-- data-model.md section 3).

-- Whether the AI replies in Hindi, or Hindi in English letters, when the client writes that way, and the holding
-- message follows the client's script. Off for every business until an admin turns it on.
alter table northstar.tenants
  add column reply_in_client_language boolean not null default false;

-- tenant_update already lets only an admin of the business update its row. No insert grant: a new business starts off.
grant update (reply_in_client_language) on northstar.tenants to app_user;

-- PUT /business/reply-language takes an Idempotency-Key (P21).
alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip', 'automation.pause', 'automation.resume', 'lead.reassign', 'lead.delete',
                       'note.create', 'note.delete', 'task.create', 'task.complete', 'task.cancel',
                       'workflow.migrate', 'workflow.republish', 'faq.create', 'faq.update',
                       'business.reply_language'));
