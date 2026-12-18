-- Step 4.6a: the Junk band (workflow-spec.md sections 3 and 5; data-model.md section 6; decided 18 Dec 2026, the 4.6
-- plan). A lead's band is 'junk' exactly while it is in the reserved stage junk: entering Junk, by a filter rule or any
-- other move, sets it, and leaving Junk clears it. Its score and score_reasons are kept.

-- Leads already in Junk (development and staging data only) get the band; a 'junk' band outside Junk is cleared. The
-- updated_at trigger is off, so the backfill does not look like a change to the lead.
alter table northstar.leads disable trigger leads_set_updated_at;
update northstar.leads set band = 'junk' where stage = 'junk' and band is distinct from 'junk';
update northstar.leads set band = null where band = 'junk' and stage <> 'junk';
alter table northstar.leads enable trigger leads_set_updated_at;

-- Set by the database on every insert and stage change, whoever writes the lead (the engine's moves, a member's, an
-- admin's forced move, an operator's correction), so no path can forget it. It changes only the new row's band.
create function northstar.lead_band_follows_stage() returns trigger
language plpgsql
set search_path = pg_catalog, pg_temp
as $$
begin
  if new.stage = 'junk' then
    new.band := 'junk';
  elsif new.band = 'junk' then
    new.band := null;
  end if;
  return new;
end
$$;

revoke all on function northstar.lead_band_follows_stage() from public, anon, authenticated;

create trigger leads_band_follows_stage before insert or update of stage on northstar.leads
  for each row execute function northstar.lead_band_follows_stage();

-- The backstop: a band written on its own (a score, step 4.6b) can never be 'junk' outside Junk, nor anything else in
-- it.
alter table northstar.leads
  add constraint leads_band_junk_in_junk check ((band is not distinct from 'junk') = (stage = 'junk'));
