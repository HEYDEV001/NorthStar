-- Step 6.1b: who reads and writes staff skills and leave (data-model.md sections 3, 12 and 13; workflow-spec.md
-- section 5, Skills, leave and working hours; decided 22 Dec 2026, the 6.1b plan).
--
-- Since step 1.3 both tables had only tenant_isolation, so any member could write them in the database. Now admins
-- write them, as themselves; admins and the system actor read every member's; staff read only their own, a leave's
-- reason included.

-- staff_skills: free text as an admin typed it, trimmed, compared ignoring case. Removing one is a hard delete.
alter table northstar.staff_skills
  add constraint staff_skills_skill_valid check (char_length(skill) between 1 and 50 and skill = btrim(skill));
create unique index staff_skills_one_per_name on northstar.staff_skills (tenant_id, membership_id, lower(skill));

-- A skill is added or removed, never edited.
revoke update on northstar.staff_skills from app_user;

create policy staff_skills_staff_own on northstar.staff_skills
  as restrictive for select to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));
create policy staff_skills_admin_insert on northstar.staff_skills as restrictive for insert to app_user
  with check (current_setting('app.role', true) = 'admin');
create policy staff_skills_admin_update on northstar.staff_skills as restrictive for update to app_user
  using (current_setting('app.role', true) = 'admin')
  with check (current_setting('app.role', true) = 'admin');
create policy staff_skills_admin_delete on northstar.staff_skills as restrictive for delete to app_user
  using (current_setting('app.role', true) = 'admin');


-- staff_leave: whole days in the business's timezone, at most 366 of them, and one member's leave never overlaps
-- another of theirs that is not cancelled. Whether it ends today or later depends on the clock, so the app checks it.
alter table northstar.staff_leave
  add constraint staff_leave_at_most_366_days check (ends_on - starts_on <= 365),
  add constraint staff_leave_reason_length check (char_length(reason) between 1 and 200),
  add constraint staff_leave_no_overlap exclude using gist (
    tenant_id with =, membership_id with =, daterange(starts_on, ends_on, '[]') with &&)
    where (cancelled_at is null);

-- A leave is written once and only ever cancelled; never deleted.
revoke insert, update on northstar.staff_leave from app_user;
grant insert (id, tenant_id, membership_id, starts_on, ends_on, reason, created_by)
  on northstar.staff_leave to app_user;
grant update (cancelled_at, cancelled_by) on northstar.staff_leave to app_user;

create policy staff_leave_staff_own on northstar.staff_leave
  as restrictive for select to app_user
  using (
    current_setting('app.role', true) in ('admin', 'system')
    or (current_setting('app.role', true) = 'staff'
        and membership_id = (
          select m.id from northstar.memberships m
          where m.tenant_id = current_setting('app.tenant_id', true)::uuid
            and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
            and m.status = 'active')));
create policy staff_leave_admin_insert on northstar.staff_leave as restrictive for insert to app_user
  with check (current_setting('app.role', true) = 'admin');
create policy staff_leave_admin_update on northstar.staff_leave as restrictive for update to app_user
  using (current_setting('app.role', true) = 'admin')
  with check (current_setting('app.role', true) = 'admin');
create policy staff_leave_admin_delete on northstar.staff_leave as restrictive for delete to app_user
  using (current_setting('app.role', true) = 'admin');

-- An admin adds leave as themselves, and cancels a leave not yet cancelled, as themselves.
create policy staff_leave_created_by_own on northstar.staff_leave
  as restrictive for insert to app_user
  with check (
    created_by = (
      select m.id from northstar.memberships m
      where m.tenant_id = current_setting('app.tenant_id', true)::uuid
        and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
        and m.status = 'active'));
create policy staff_leave_cancelled_by_own on northstar.staff_leave
  as restrictive for update to app_user
  using (cancelled_at is null)
  with check (
    cancelled_by = (
      select m.id from northstar.memberships m
      where m.tenant_id = current_setting('app.tenant_id', true)::uuid
        and m.user_id = nullif(current_setting('app.user_id', true), '')::uuid
        and m.status = 'active'));


-- The three writes on skills and leave take an Idempotency-Key (P21); so does the business's working hours, whose
-- column V202612311010 adds.
alter table northstar.request_keys drop constraint request_keys_operation_check;
alter table northstar.request_keys
  add constraint request_keys_operation_check
  check (operation in ('lead.create', 'workflow.create', 'workflow.draft_save', 'workflow.publish', 'lead.move_stage',
                       'action.approve', 'action.reject', 'action.edit', 'attention.acknowledge', 'step.retry',
                       'step.skip', 'automation.pause', 'automation.resume', 'lead.reassign', 'lead.delete',
                       'note.create', 'note.delete', 'task.create', 'task.complete', 'task.cancel',
                       'workflow.migrate', 'workflow.republish', 'faq.create', 'faq.update',
                       'business.reply_language', 'member.skills_set', 'leave.create', 'leave.cancel',
                       'business.working_hours'));
