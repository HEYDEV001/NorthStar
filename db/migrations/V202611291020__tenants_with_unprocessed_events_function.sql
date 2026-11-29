-- Step 3.4a: which tenants have engine events waiting to be processed (workflow-spec.md section 6, data-model.md
-- section 12). The engine's sweep starts without a tenant, and RLS shows app_user no event outside a tenant scope, so
-- this SECURITY DEFINER function, owned by migrator (BYPASSRLS, as RLS is forced on events), returns tenant IDs and
-- nothing else, as northstar.tenants_with_unprocessed_webhooks() does for webhook events. The sweep then reads each
-- tenant's events inside that tenant's scope.
--
-- A lead's events are processed oldest first, so only each lead's oldest unprocessed event (its head; the lead-less
-- events share one) can be due: never attempted and stored more than p_older_than ago (the grace period, so the job
-- queued with it has its turn first), or waiting for a retry that was due more than p_older_than ago (its job was
-- lost). A head waiting for a retry that is not due yet holds its lead's later events back, and nothing is listed for
-- them. The age is measured on the database's clock.
--
-- search_path is pinned and every name is fully qualified; only app_user may call it, and the RLS release gate
-- allowlists it. The app calls it in the tenant guard's unprocessed-event scan mode, which sets no context and allows
-- only this one statement.
create function northstar.tenants_with_unprocessed_events(p_older_than interval)
returns table (tenant_id uuid)
language sql
stable
security definer
set search_path = pg_catalog, pg_temp
as $$
  select distinct h.tenant_id
  from (
    select distinct on (e.tenant_id, e.lead_id) e.tenant_id, e.received_at, e.next_attempt_at
    from northstar.events e
    where e.processed_at is null
    order by e.tenant_id, e.lead_id, e.received_at, e.id
  ) h
  where (h.next_attempt_at is null and h.received_at < now() - p_older_than)
     or h.next_attempt_at < now() - p_older_than
$$;

revoke all on function northstar.tenants_with_unprocessed_events(interval) from public, anon, authenticated;
grant execute on function northstar.tenants_with_unprocessed_events(interval) to app_user;
