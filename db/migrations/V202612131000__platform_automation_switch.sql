-- Step 3.8d: the platform's automation switch, the platform-wide kill switch (workflow-spec.md sections 6, 8, 10 and 13;
-- data-model.md sections 3 and 12; docs/staging-runbook.md, Pausing all automation).
--
-- While Northstar has paused it, every business is held exactly as its own paused switch holds it (step 3.8c): the
-- app reads both switches at the same claim and timer checks. Only northstar.set_platform_automation flips it, which
-- only app_admin may execute, and each change is recorded in the insert-only platform_automation_changes. Resuming
-- queues nothing: the action and timer sweeps release what was held once the platform runs.

-- The switch: exactly one row, inserted running.
create table northstar.platform_automation (
  id boolean primary key default true constraint platform_automation_one_row check (id),
  paused_at timestamptz,
  updated_at timestamptz not null default now()
);

insert into northstar.platform_automation (id) values (true);

-- Every claim and timer's job reads it as app_user; nothing but the function writes it.
alter table northstar.platform_automation enable row level security;
alter table northstar.platform_automation force row level security;
create policy platform_automation_read on northstar.platform_automation for select to app_user using (true);
revoke insert, update, delete, truncate, references, trigger on northstar.platform_automation from app_user;

-- Its history: one row per change, written only by the function in the transaction that makes the change.
create table northstar.platform_automation_changes (
  id uuid primary key default gen_random_uuid(),
  from_state text not null,
  to_state text not null,
  operator text not null,
  reason text not null,
  database_login text not null,
  changed_at timestamptz not null default now(),
  constraint platform_automation_changes_from_state_check check (from_state in ('running', 'paused')),
  constraint platform_automation_changes_to_state_check check (to_state in ('running', 'paused')),
  constraint platform_automation_changes_changes check (from_state <> to_state),
  constraint platform_automation_changes_operator_check
    check (operator = btrim(operator) and char_length(operator) between 1 and 100),
  constraint platform_automation_changes_reason_check
    check (reason = btrim(reason) and char_length(reason) between 1 and 500)
);

-- No policy: app_user has no privilege on it, and RLS would refuse it anyway. app_admin keeps its default select.
alter table northstar.platform_automation_changes enable row level security;
alter table northstar.platform_automation_changes force row level security;
revoke all on northstar.platform_automation_changes from app_user;

-- Pauses (p_paused true) or resumes every business's automation, naming who runs it and why. Checks its arguments
-- before reading anything, locks the one row, and changes and records nothing when the switch is already as asked.
create function northstar.set_platform_automation(p_paused boolean, p_operator text, p_reason text)
returns table (platform_paused boolean, platform_paused_at timestamptz, changed boolean)
language plpgsql
volatile
security definer
set search_path = pg_catalog, pg_temp
as $$
declare
  v_operator text := btrim(p_operator);
  v_reason text := btrim(p_reason);
  v_paused_at timestamptz;
begin
  if p_paused is null then
    raise exception 'p_paused must be true (pause) or false (resume)' using errcode = '22023';
  end if;
  if v_operator is null or char_length(v_operator) not between 1 and 100 then
    raise exception 'p_operator must name who runs this, 1 to 100 characters' using errcode = '22023';
  end if;
  if v_reason is null or char_length(v_reason) not between 1 and 500 then
    raise exception 'p_reason must say why, 1 to 500 characters' using errcode = '22023';
  end if;

  select s.paused_at into strict v_paused_at from northstar.platform_automation s where s.id for update;

  if (v_paused_at is not null) = p_paused then
    return query select p_paused, v_paused_at, false;
    return;
  end if;

  update northstar.platform_automation s
  set paused_at = case when p_paused then now() end, updated_at = now()
  where s.id
  returning s.paused_at into v_paused_at;

  insert into northstar.platform_automation_changes (from_state, to_state, operator, reason, database_login)
  values (case when p_paused then 'running' else 'paused' end,
          case when p_paused then 'paused' else 'running' end,
          v_operator, v_reason, session_user);

  return query select p_paused, v_paused_at, true;
end
$$;

revoke all on function northstar.set_platform_automation(boolean, text, text) from public, anon, authenticated;
grant execute on function northstar.set_platform_automation(boolean, text, text) to app_admin;

-- The action sweep's tenant scan (steps 1.10 and 3.8c) finds a business with held actions only while both it and the
-- platform run. Same signature, owner and grants: tenant IDs only.
create or replace function northstar.tenants_with_due_actions()
returns table (tenant_id uuid)
language sql
stable
security definer
set search_path = pg_catalog, pg_temp
as $$
  select a.tenant_id
  from northstar.actions a
  where (a.status = 'pending' and a.next_attempt_at <= now())
     or (a.status = 'processing' and a.lease_expires_at <= now())
  union
  select a.tenant_id
  from northstar.actions a
  join northstar.tenants t on t.id = a.tenant_id
  where a.status = 'paused' and a.last_error_class = 'blocked' and a.last_error_code = 'automation_held'
    and t.automation_paused_at is null
    and not exists (select from northstar.platform_automation p where p.paused_at is not null)
$$;
