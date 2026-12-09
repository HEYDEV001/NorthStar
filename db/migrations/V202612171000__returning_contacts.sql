-- Step 3.10: returning contacts (W2; workflow-spec.md section 3; data-model.md sections 6, 10 and 12; decided 9 Dec
-- 2026, the 3.10 plan).
--
-- A new lead is returning when its contact's earlier lead that closed most recently (deleted leads aside) is in Lost,
-- Junk or Cancelled. The engine moves such a lead from New to Qualifying on the client's message; a manual one is only
-- marked. The mark is the earlier lead's ID, which never leaves the database: the API shows only that the lead is
-- returning, and the earlier leads the caller may see.

alter table northstar.leads
  add column returning_from_lead_id uuid,
  -- Always the same contact's lead (leads_contact_lead_key is unique (tenant_id, contact_id, id)).
  add constraint leads_returning_from_fk foreign key (tenant_id, contact_id, returning_from_lead_id)
    references northstar.leads (tenant_id, contact_id, id);

-- Sets the mark on every insert, whoever inserts and whatever the insert gave. A staff member entering a lead by hand
-- sees only their own leads (leads_staff_assigned), so this SECURITY DEFINER function, owned by migrator (BYPASSRLS, as
-- RLS is forced on leads), reads the contact's leads for them:
--   - only the leads with the new row's tenant_id and contact_id, not deleted and closed;
--   - the one closed most recently (closed_at, then created_at, then ID), and only its ID and stage;
--   - it sets returning_from_lead_id to that lead when it is in 'lost', 'junk' or 'cancelled', else null.
-- It writes nothing else and returns nothing to the caller. A trigger function cannot be called directly, and no role
-- is granted to execute it: a trigger needs no grant to fire. search_path is pinned and every name is fully qualified;
-- the RLS release gate allowlists it.
create function northstar.mark_returning_lead() returns trigger
language plpgsql
security definer
set search_path = pg_catalog, pg_temp
as $$
begin
  new.returning_from_lead_id := (
    select case when earlier.stage in ('lost', 'junk', 'cancelled') then earlier.id end
    from northstar.leads earlier
    where earlier.tenant_id = new.tenant_id
      and earlier.contact_id = new.contact_id
      and earlier.deleted_at is null
      and earlier.closed_at is not null
    order by earlier.closed_at desc, earlier.created_at desc, earlier.id desc
    limit 1);
  return new;
end
$$;

revoke all on function northstar.mark_returning_lead() from public, anon, authenticated;

create trigger leads_mark_returning before insert on northstar.leads
  for each row execute function northstar.mark_returning_lead();

-- Through app_user the mark never changes after the insert; an operator's own login (migrator) may correct it.
create function northstar.refuse_lead_returning_change() returns trigger
language plpgsql
as $$
begin
  if current_user <> 'app_user' then
    return new;
  end if;
  raise exception 'A lead''s returning mark is set only when the lead is inserted' using errcode = 'NSL03';
end
$$;

create trigger leads_returning_from_set_once before update of returning_from_lead_id on northstar.leads
  for each row when (new.returning_from_lead_id is distinct from old.returning_from_lead_id)
  execute function northstar.refuse_lead_returning_change();

-- Step 1.13's column was never written or read: conditions compute is_repeat_customer from leads (step 3.4b,
-- northstar.lead_contact_is_repeat_customer), the one source of truth.
alter table northstar.contacts drop column is_repeat_customer;
