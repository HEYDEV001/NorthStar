-- Step 3.4a: the engine processes events (workflow-spec.md section 6, data-model.md section 6). Each event is processed
-- once: the engine sets processed_at and a fixed outcome code together. A failed attempt records how many attempts
-- failed, the last one's fixed code and when the next attempt is due (workflow-spec.md section 10, the engine-event
-- row); a lead's later events wait behind it. After the last attempt the event is closed as 'failed', its code kept.
alter table northstar.events
  add column outcome text,
  add column attempts integer not null default 0,
  add column error_code text,
  add column next_attempt_at timestamptz;

-- Every event still unprocessed is closed, never replayed (decided 28 Nov 2026, step 3.3): the engine handles only what
-- arrives after it. These rows exist only in development and staging data. Events the previous version records while
-- this deploys are seconds old and are processed normally (its rows satisfy every check below: processed_at null, no
-- outcome, no attempts).
update northstar.events
set processed_at = now(), outcome = 'recorded_before_engine'
where processed_at is null;

alter table northstar.events
  add constraint events_outcome_check
    check (outcome in ('recorded_before_engine', 'no_lead', 'not_found', 'version_unsupported', 'opted_out',
                       'member_move', 'automation_paused', 'moved', 'unchanged', 'not_allowed', 'no_exit',
                       'condition_false', 'condition_unknown', 'failed')),
  add constraint events_outcome_when_processed check ((processed_at is null) = (outcome is null)),
  add constraint events_attempts_check check (attempts >= 0),
  add constraint events_error_code_check check (error_code ~ '^[a-z][a-z0-9_]{0,63}$'),
  -- next_attempt_at exactly while a failed event waits for its retry; error_code while it waits and on a failed one
  -- (cleared when a later attempt processes it); a failed event has at least one attempt.
  add constraint events_retry_state check (
    (next_attempt_at is not null) = (processed_at is null and attempts > 0)
    and (error_code is not null) = (attempts > 0 and (processed_at is null or outcome is not distinct from 'failed'))
    and (outcome is distinct from 'failed' or attempts > 0));

-- A lifecycle table (data-model.md section 12): the processing columns change, nothing else does, nothing is deleted.
grant update (outcome, attempts, error_code, next_attempt_at) on northstar.events to app_user;

-- The engine's queue for each lead, oldest first, and its sweep (data-model.md section 13). Only unprocessed rows, so
-- the index stays small however many are processed; lead-less events share the null lead.
create index events_unprocessed on northstar.events (tenant_id, lead_id, received_at, id)
  where processed_at is null;
