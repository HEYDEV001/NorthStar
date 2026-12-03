-- Step 3.6b: a follow-up attempt's send names its timer (workflow-spec.md section 8; data-model.md sections 6 and 13).
--
-- The timer whose firing created the action: a follow-up attempt's send (key timer:<timer_id>), so a client's reply can
-- cancel the follow-up's sends not yet sent. Only on a lead's action, in the same tenant, written once (its insert
-- grant names its columns).
alter table northstar.actions
  add column timer_id uuid,
  add constraint actions_timer_lead check (timer_id is null or lead_id is not null),
  add constraint actions_timer_fk foreign key (tenant_id, timer_id) references northstar.timers (tenant_id, id);

grant insert (timer_id) on northstar.actions to app_user;

-- A follow-up's sends not yet sent, which a client's reply cancels.
create index actions_open_by_timer on northstar.actions (tenant_id, timer_id)
  where timer_id is not null and status in ('pending', 'needs_review', 'paused');
