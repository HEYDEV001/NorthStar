-- Step 3.7a: who may approve an action that waits for review (workflow-spec.md section 9; data-model.md section 6).
--
-- The business's own approval_mode and section 9's table decide, when the action is created, whether it waits and who
-- may approve it: 'staff' (an admin, or the staff member its lead is assigned to) or 'admin' (admins only). Null on an
-- action that never waits. Written once (its insert grant names it; it has no update grant), so a decision never reads
-- the workflow again.
alter table northstar.actions
  add column approval text check (approval in ('staff', 'admin'));

-- Actions already waiting were created under step 1.10's rule, which only an admin could approve.
update northstar.actions set approval = 'admin' where status = 'needs_review';

-- Every action waiting for review says who may approve it. (The app also requires a lead on one that staff approve,
-- NewAction; the check leaves that out, as rows created before this step may have none.)
alter table northstar.actions
  add constraint actions_waiting_names_approver check (status <> 'needs_review' or approval is not null);

grant insert (approval) on northstar.actions to app_user;
