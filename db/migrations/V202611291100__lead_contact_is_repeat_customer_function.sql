-- Step 3.4b: a condition's is_repeat_customer (workflow-spec.md section 7; data-model.md section 12; decided 29 Nov 2026,
-- the 3.4 plan) is whether the lead's contact has another lead in Completed, computed from leads so there is one source
-- of truth (contacts.is_repeat_customer is never read; step 3.10 maintains or removes it).
--
-- The answer must be the same whoever asks: the engine (the system actor), an admin or the staff member the lead is
-- assigned to, whose move along an exit needs its condition to be true. RLS shows a staff member only their own leads
-- (leads_staff_assigned), so a query with their rights could not see the contact's Completed lead when it is another
-- member's. This SECURITY DEFINER function, owned by migrator (BYPASSRLS, as RLS is forced on leads), does only that:
--   - only in app.tenant_id: the tenant is never an argument;
--   - only for a lead the caller can see, by leads_staff_assigned's own rule: app.role 'admin' or 'system', or 'staff'
--     with the lead assigned to their active membership; it is not deleted;
--   - it returns whether another lead of that lead's contact (not the lead itself, not deleted) is in 'completed', and
--     null for a lead the caller cannot see, a deleted one or none.
-- So a staff member learns one fact about the contact of their own lead, the fact contacts.is_repeat_customer was meant
-- to tell them, and nothing about another member's lead: not its ID, stage, assignee or any field. It reads nothing else
-- and changes nothing. search_path is pinned and every name is fully qualified; only app_user may call it, and the RLS
-- release gate allowlists it.
create function northstar.lead_contact_is_repeat_customer(p_lead_id uuid)
returns boolean
language sql
stable
security definer
set search_path = pg_catalog, pg_temp
as $$
  select exists (
           select 1
           from northstar.leads other
           where other.tenant_id = lead.tenant_id
             and other.contact_id = lead.contact_id
             and other.id <> lead.id
             and other.stage = 'completed'
             and other.deleted_at is null)
  from northstar.leads lead
  where lead.tenant_id = nullif(pg_catalog.current_setting('app.tenant_id', true), '')::uuid
    and lead.id = p_lead_id
    and lead.deleted_at is null
    and (pg_catalog.current_setting('app.role', true) in ('admin', 'system')
         or (pg_catalog.current_setting('app.role', true) = 'staff'
             and lead.assigned_membership_id = (
               select m.id
               from northstar.memberships m
               where m.tenant_id = lead.tenant_id
                 and m.user_id = nullif(pg_catalog.current_setting('app.user_id', true), '')::uuid
                 and m.status = 'active')))
$$;

revoke all on function northstar.lead_contact_is_repeat_customer(uuid) from public, anon, authenticated;
grant execute on function northstar.lead_contact_is_repeat_customer(uuid) to app_user;
