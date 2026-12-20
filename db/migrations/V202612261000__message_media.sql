-- Step 4.5a: a stored voice note's or image's type and size (data-model.md section 4, messages; integration-specs.md
-- section 2, How step 4.5a downloads and stores media). The worker downloads an inbound voice note or image, stores it
-- in the private bucket media at <tenant_id>/media/<message ID>.<ext>, then sets media_path, media_mime_type and
-- media_bytes together, once. Step 5.6 serves the file with its type; usage counts read its size.
--
-- media_mime_type is a type's base in lower case (type/subtype, no parameters such as codecs=opus); media_bytes is from
-- 1 to 16 MiB, the largest file the download takes. Both are set or both are null, and a media_path needs both.
-- Retention (data-model.md section 14, step 8.6) clears media_path and deletes the file, and keeps these two for
-- reporting, so neither is tied to media_path being set.
--
-- Set once, like media_path (messages_set_once, NSM01, for every role): a message's file never changes.

alter table northstar.messages
  add column media_mime_type text,
  add column media_bytes integer;

alter table northstar.messages
  add constraint messages_media_type_and_size
    check ((media_mime_type is null) = (media_bytes is null)
           and (media_mime_type is null
                or (media_mime_type ~ '^[a-z0-9][a-z0-9.+-]{0,63}/[a-z0-9][a-z0-9.+-]{0,127}$'
                    and media_bytes between 1 and 16777216))),
  add constraint messages_media_path_described
    check (media_path is null or media_mime_type is not null);

create or replace function northstar.messages_set_once() returns trigger
language plpgsql
as $$
begin
  if old.provider_message_id is not null and new.provider_message_id is distinct from old.provider_message_id then
    raise exception 'A message''s provider ID is set once' using errcode = 'NSM01';
  end if;
  if old.media_path is not null and new.media_path is distinct from old.media_path then
    raise exception 'A message''s media path is set once' using errcode = 'NSM01';
  end if;
  if old.media_mime_type is not null and new.media_mime_type is distinct from old.media_mime_type then
    raise exception 'A message''s media type is set once' using errcode = 'NSM01';
  end if;
  if old.media_bytes is not null and new.media_bytes is distinct from old.media_bytes then
    raise exception 'A message''s media size is set once' using errcode = 'NSM01';
  end if;
  if old.delivered_at is not null and new.delivered_at is distinct from old.delivered_at then
    raise exception 'A message''s delivery time is set once' using errcode = 'NSM01';
  end if;
  if old.read_at is not null and new.read_at is distinct from old.read_at then
    raise exception 'A message''s read time is set once' using errcode = 'NSM01';
  end if;
  return new;
end
$$;

-- app_user writes them once, with media_path; app_admin (Phase 8) may read them, as it reads media_path.
grant insert (media_mime_type, media_bytes) on northstar.messages to app_user;
grant update (media_mime_type, media_bytes) on northstar.messages to app_user;
grant select (media_mime_type, media_bytes) on northstar.messages to app_admin;
