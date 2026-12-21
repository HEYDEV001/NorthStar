-- Step 6.1b: the business's working hours (data-model.md section 3; workflow-spec.md section 5, Scheduling settings
-- and Skills, leave and working hours; decided 22 Dec 2026, the 6.1b plan).
--
-- One weekly schedule per business, in its timezone. Null is the starting value, 09:00 to 21:00 every day. Otherwise
-- an object with all seven days, monday to sunday, each a list of at most 10 ranges, {"start": "HH:MM", "end":
-- "HH:MM"}, the end after the start on the same day (24:00 for midnight), in order, neither overlapping nor touching
-- (two touching ranges are one); an empty list is a closed day, and at least one day is open.
--
-- A check constraint cannot hold a query, so the shape is checked by this function. Immutable and with search_path
-- pinned: it reads nothing but its argument. Times compare as text in the C collation, which orders HH:MM correctly.
create function northstar.working_hours_valid(p_hours jsonb)
returns boolean
language plpgsql
immutable
set search_path = ''
as $$
declare
  v_ranges   jsonb;
  v_range    jsonb;
  v_previous text;
  v_open     int := 0;
begin
  if jsonb_typeof(p_hours) is distinct from 'object' then
    return false;
  end if;
  if (select array_agg(k collate "C" order by k collate "C") from pg_catalog.jsonb_object_keys(p_hours) k)
     is distinct from array['friday', 'monday', 'saturday', 'sunday', 'thursday', 'tuesday', 'wednesday'] then
    return false;
  end if;
  for v_ranges in select value from pg_catalog.jsonb_each(p_hours) loop
    if jsonb_typeof(v_ranges) is distinct from 'array' or jsonb_array_length(v_ranges) > 10 then
      return false;
    end if;
    v_previous := null;
    for v_range in select value from pg_catalog.jsonb_array_elements(v_ranges) loop
      if jsonb_typeof(v_range) is distinct from 'object'
         or v_range - 'start' - 'end' <> '{}'::jsonb
         or jsonb_typeof(v_range -> 'start') is distinct from 'string'
         or jsonb_typeof(v_range -> 'end') is distinct from 'string'
         or (v_range ->> 'start') !~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'
         or (v_range ->> 'end') !~ '^(([01][0-9]|2[0-3]):[0-5][0-9]|24:00)$'
         or (v_range ->> 'start') collate "C" >= (v_range ->> 'end') collate "C"
         or (v_previous is not null and (v_range ->> 'start') collate "C" <= v_previous collate "C") then
        return false;
      end if;
      v_previous := v_range ->> 'end';
    end loop;
    if jsonb_array_length(v_ranges) > 0 then
      v_open := v_open + 1;
    end if;
  end loop;
  return v_open > 0;
end
$$;

revoke execute on function northstar.working_hours_valid(jsonb) from public;
grant execute on function northstar.working_hours_valid(jsonb) to app_user;

alter table northstar.tenants
  add column working_hours jsonb,
  add constraint tenants_working_hours_valid
    check (working_hours is null or northstar.working_hours_valid(working_hours));

-- tenant_update already lets only an admin of the business update its row. No insert grant: a new business starts on
-- the starting value.
grant update (working_hours) on northstar.tenants to app_user;
