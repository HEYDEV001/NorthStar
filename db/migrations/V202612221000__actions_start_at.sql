-- Step 4.4b: an action created to start later (workflow-spec.md section 10, A later start; data-model.md section 6).
--
-- The time it first runs, its first next_attempt_at. Kept because the retry window counts from it, and next_attempt_at
-- changes with every attempt. Null for an action that runs at once. Never on one that waits for review, which its
-- approval runs. Written once (its insert grant names its columns, and it has no update grant).
alter table northstar.actions
  add column start_at timestamptz,
  add constraint actions_start_without_review check (start_at is null or approval is null);

grant insert (start_at) on northstar.actions to app_user;
