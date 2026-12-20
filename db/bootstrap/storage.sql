-- Step 4.5a: the private bucket media (data-model.md section 12, Storage; integration-specs.md section 2, Media
-- storage), which holds inbound voice notes and images at <tenant_id>/media/<message ID>.<ext>. Run as postgres once
-- per environment, after Storage is up (Storage's own service creates storage.buckets), and again after any change to
-- this file (README.md in this folder). Safe to run again: it puts the bucket's settings back if they were changed by
-- hand. Then it prints one PASS or FAIL line per check and a summary line, as verify.sql does; every line must say
-- PASS. Prints the bucket's name and PASS/FAIL only.
--
-- The limits are a second guard behind the worker's own (the download refuses anything else before storing it): 16 MiB
-- (the largest type's cap, audio's 16 MB) and the types the download allows, as stored (a type's base, no parameters).
-- Never public: files are served only through short-lived signed URLs (step 5.6), and nothing is signed before then.

begin;

insert into storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
values ('media', 'media', false, 16777216,
        array['image/jpeg', 'image/png', 'audio/ogg', 'audio/mpeg', 'audio/mp4', 'audio/aac', 'audio/amr'])
on conflict (id) do update
  set name = excluded.name,
      public = excluded.public,
      file_size_limit = excluded.file_size_limit,
      allowed_mime_types = excluded.allowed_mime_types;

commit;

begin read only;

with checks (n, ok, description) as (
  values
    (1, (select count(*) = 1 from storage.buckets where id = 'media' and name = 'media'), 'bucket media exists'),
    (2, (select public is false from storage.buckets where id = 'media'), 'bucket media is private'),
    (3, (select file_size_limit = 16777216 from storage.buckets where id = 'media'),
        'bucket media takes files up to 16 MiB'),
    (4, (select allowed_mime_types is not null
                and allowed_mime_types::text[] @> array['image/jpeg', 'image/png', 'audio/ogg', 'audio/mpeg',
                                                         'audio/mp4', 'audio/aac', 'audio/amr']
                and array['image/jpeg', 'image/png', 'audio/ogg', 'audio/mpeg', 'audio/mp4', 'audio/aac',
                          'audio/amr'] @> allowed_mime_types::text[]
         from storage.buckets where id = 'media'),
        'bucket media takes exactly the types the download allows')
),
results as (
  select n, case when ok is true then 'PASS' else 'FAIL' end as result, description from checks
)
select result, description
from (
  select n, result, description from results
  union all
  select 1000,
         case when bool_and(result = 'PASS') then 'PASS' else 'FAIL' end,
         'all ' || count(*) || ' checks (' || count(*) filter (where result = 'FAIL') || ' failed)'
  from results
) summary
order by n;

rollback;
