# Northstar Integration Specs

Oct 22, 2026 · @Abhishek

## 1. Common adapter pattern

Every external service sits behind one Java interface in the `integrations` module, with a real adapter and a fake adapter for tests; nothing outside that module calls a provider directly. The one exception is the LLM: its interface, `AiService`, and its adapters live in the `ai` module, the only module allowed a provider SDK (section 6).

**Inbound (webhooks)**

1. Endpoint per provider: `POST /webhooks/{provider}`.
2. Verify signature first; invalid → 401, parked in `ingest.unrouted_webhooks` with `signature_valid = false` and metadata only (provider, provider event ID if parseable, body size, time); the payload is not kept (P15).
3. Resolve the tenant (from phone number ID, account ID or reference ID). Unknown → parked in `ingest.unrouted_webhooks` as `unknown_account` with its payload (bodies over 64 KB are kept without it), Northstar admin alerted, 200, nothing processed (P16).
4. In that tenant's scope, insert into `webhook_events` (unique on provider event ID); duplicate → 200 and stop, and the second copy is not stored (P1).
5. Queue a job and return 200 within a few hundred milliseconds.
6. The worker normalises the payload into an engine event (`events` table) and processes it.

Anyone can POST to a webhook URL, so the unrouted write path is rate-limited (step 2.2). Unrouted rows are never processed or copied into a tenant table, and are deleted after 30 days (`data-model.md` section 14).

How step 2.2 builds this (decided 19 Nov 2026):

- **Public, and only there.** The webhook paths live outside `/api/v1` and have their own security chain, which
  matches exactly the listed method and path pairs (`GET` and `POST /webhooks/whatsapp` so far) and needs no token; a
  bearer token sent there is ignored. Every other path keeps the Supabase login.
- **Body limit.** Bodies over `northstar.webhooks.max-body-bytes` (3 MiB, Meta's maximum) get 413 before they are read
  past the limit; nothing is stored or parked.
- **Status codes.** Bad or missing signature: 401. Unknown account: 200 (a non-200 would make the provider retry for
  days against an endpoint every tenant shares). A signed body that is unreadable, or carries nothing storable: 200,
  nothing stored, one ERROR line for an unreadable one. Any database failure: 500 or 503, so the provider retries;
  dedupe makes the retry safe. Not configured on this process: 503 (section 7).
- **Rate limits on the unrouted path, global rather than per IP** (the client address would come from an edge header
  the app must trust, and senders rotate addresses): a token bucket per reason in each API instance (30 invalid
  signatures and 120 unknown accounts a minute), then a cap inside the parking functions across every instance (60 and
  600 a minute). Over a limit nothing is stored, the answer is unchanged, and drops are logged once, then counted once
  a minute.
- **Alert for an unknown account:** for now a WARN line, `webhook.unknown_account ... unrouted_id=<id>`; the Northstar
  admin is notified from Phase 8.
- **Logs:** counts, status codes, webhook event IDs, unrouted row IDs and tenant IDs only; never a body, wamid, phone
  number ID, phone number, signature, secret or challenge.

How step 2.4a keeps stored webhooks from being stranded (decided 20 Nov 2026):

- **The sweep.** Every minute a platform job asks the allowlisted `northstar.tenants_with_unprocessed_webhooks()` which
  tenants have rows still unprocessed 2 minutes (the grace period) after they were received, on the database's clock,
  and queues one sweep per tenant. That sweep reads the tenant's oldest waiting rows (up to 2,000) in its own scope and
  queues each row's processing job again. It covers a job lost between the commit and its creation, a worker that died
  mid-job, a failure waiting for its retry, and rows stored before processing existed. WhatsApp message and status rows
  (status rows since step 2.7, which also works through those stored since step 2.2).
- **Retries by age, not by count.** `webhook_events` holds only `processed_at` and `error`, so a row's age decides its
  retry step: 2 min, 10 min, 1 h and 6 h. Each step is queued under its own job ID (JobRunr's retries are off and it
  skips an ID it already has), and only within 10 minutes of reaching it; a step missed while the worker was down for
  longer is skipped.
- **Giving up.** A row whose processing has failed (`error` set) is closed at 24 hours: `processed_at` set, its last
  error code kept, never retried again, and an ERROR line `webhook.failed ... final=true` (the alert, until Phase 8's
  admin view of webhook errors). A row with no failure recorded is never closed without an attempt.
- **Logs:** counts, webhook event IDs and fixed error codes only.

How step 2.4b processes a stored WhatsApp message (step 6; decided 20 Nov 2026):

- **One transaction per webhook event, as the system actor in its tenant.** The event row is locked first, so runs of
  one job wait for each other and a processed row is left alone (P1). Then: the message is read from the stored slice;
  the contact is created if new and locked, so one contact's messages are processed one at a time (P3); its source
  (`direct` until Phase 7); its open lead; its conversation (created on the receiving number with the open lead's
  assignee); `last_inbound_at`, moved forward only; the message; the lead; one `message.received` engine event; and
  `processed_at`. A failure anywhere rolls all of it back.
- **The lead.** A contact's open lead is joined, and linked to the conversation if it had none (W1). Otherwise a new
  lead opens in New on the tenant's one published workflow version, with the conversation's assignee (W2: a contact
  whose lead closed gets a new lead on the same contact and conversation; since step 3.10 one whose latest
  earlier lead is Lost, Junk or Cancelled is marked returning, and the engine moves it to Qualifying,
  `workflow-spec.md` section 3). Reactions and system messages never open a
  lead. With no single published workflow, everything else is stored, no lead opens, and the row is closed as
  `no_published_workflow` with a WARN line.
- **A message already stored** (a replay with `processed_at` cleared) closes the row and writes nothing else, so an old
  message never opens a lead. Status rows are processed by step 2.7 (section 2, How step 2.7 applies statuses).
- **Failures.** Retryable, with `processed_at` null and the sweep retrying: `database_unavailable`,
  `database_conflict`, `database_timeout`, `processing_failed`. Permanent, with `processed_at` set and an ERROR line:
  `payload_invalid` and `contact_phone_invalid` (a sender that is not an E.164 number, P4). A missing tenant context
  fails the job loudly and is never recorded (P10).
- **Logs:** webhook event, message and lead IDs, fixed codes and exception classes only; never message text, profile
  names, phone numbers, wamids or phone number IDs, and never an exception's message.

**Outbound (actions)**

- Every call is an `actions` row executed by the worker with an idempotency key; provider idempotency headers used where offered.
- Provider errors are classified: **retryable** (timeouts, 429, 5xx) → backoff; **permanent** (invalid input, a request the provider will never accept) → Failed + alert; **auth** (a business's token expired, invalid or revoked, or a permission it granted removed) → integration status error + pause dependent actions until the integration reconnects (decided 21 Nov 2026, step 2.6). Auth is for a business's own connection, which reconnecting fixes; a rejected Northstar platform key (Resend's, section 6) has no connection to reconnect and stays permanent. **blocked** (step 2.8c) → something the action depends on is unavailable for now (a WhatsApp template Meta paused, Meta's 132015): the action pauses without using an attempt or raising the auth alert, and resumes when that dependency is back (`workflow-spec.md` section 10); a reconnect never resumes it.
- Rate limits respected per tenant and per provider with a token bucket in the worker.

**Health**

- `integrations.status`, `last_success_at`, `last_error` updated on every call.
- Dashboard shows connected / error / reconnect per integration; Northstar admin sees all tenants.

**Logging:** request IDs and status codes only; never message bodies, tokens or card data.

## 2. WhatsApp Cloud API

Northstar operates as a Meta Tech Provider: each business connects its own WhatsApp number through Embedded Signup, and one Northstar app receives every tenant's webhooks.

**Onboarding (per business)**

1. Business runs Embedded Signup from the onboarding wizard; Northstar receives the WABA ID, phone number ID and a business token.
2. Store in `whatsapp_accounts` and `integration_credentials`; subscribe the WABA to Northstar's app webhooks.
3. Create the starter message templates in the business's WABA; track approval status in `message_templates`.
4. Send a test message; readiness check passes when inbound and outbound both work.

Until Embedded Signup is built (Phase 8), a number is connected only for the Phase 2 gate, on a developer's machine, by `scripts/local/gate connect` (step 2.11, `docs/phase2-gate-runbook.md`): test-source code that works with the local database only and is never in the app. As the system actor it stores the number (refusing one, or a WABA, that another business holds, without naming it, P9), the token encrypted by the worker's credential store as `secrets_user` (section 7), read from standard input or an environment variable and never an argument, and the `integrations` row (`connected`), each audited: `whatsapp_account.added`, then `integration.connected` or, running it again, `integration.token_replaced`. Running it again replaces the same credential. It subscribes nothing, calls nothing, and resumes no paused send (step 7.5).

**App permissions to request:** `whatsapp_business_management`, `whatsapp_business_messaging`, and `whatsapp_business_manage_events` (needed for the Conversions API, section 5).

**Webhooks**

| Item | Rule |
| --- | --- |
| Endpoint | `GET` and `POST /webhooks/whatsapp`, outside `/api/v1` (step 2.2) |
| Verification | `GET` with `hub.mode`, `hub.verify_token`, `hub.challenge`; echo the challenge when the token matches. Built: `hub.mode` must be `subscribe` (Meta: "always set to subscribe"), the token is compared in constant time, and the challenge (Meta: "an int you must pass back") is echoed as plain text only if it is 1 to 64 digits; anything else is 403 `verification_failed` |
| Signature | `X-Hub-Signature-256`: HMAC-SHA256 of the raw body with the app secret; reject on mismatch. Built: exactly `sha256=` and 64 lowercase hex digits, checked on the exact bytes received before any JSON parsing, in constant time; mismatch, missing or malformed → 401 `invalid_signature`, parked as metadata only (P15). The provider event ID of a bad-signature row stays null: an unverified body is never parsed |
| Routing | `metadata.phone_number_id` → `whatsapp_accounts` → tenant, through the allowlisted `northstar.whatsapp_tenants()` (`data-model.md` section 12). A change that names only its business account (`business_capability_update` since step 2.8a; `message_template_status_update` and `template_category_update` since 2.8b) is routed by the WABA ID in `entry.id` instead, through `northstar.whatsapp_waba_tenants()`, in its own guard mode. A WABA belongs to one tenant (exclusion constraint `whatsapp_accounts_one_tenant_per_waba`); an unknown WABA ID is parked as `unknown_account` with the WABA ID as its routing key (P16) |
| Splitting | One delivery can carry several entries and changes, for several numbers and so several tenants, and Meta batches up to 1000 updates without guaranteeing the grouping. Each element of a change's `messages` or `statuses` is one item, stored as its own `webhook_events` row in its number's tenant (one transaction per tenant), with a Meta-shaped slice as payload: the envelope, the entry ID, one change with its `value` fields (metadata, contacts, messaging_product) and only that item. Items for unknown numbers are parked one by one with only their own slice. An account-level change (step 2.8a) is one item too, its slice the envelope, the entry's `id` and `time`, and that one change. U+0000 and unpaired surrogates in the slice become U+FFFD (jsonb cannot hold them) |
| Dedupe | Message ID for messages; message ID + status for status updates. Built as `provider_event_id` = `message:<wamid>` (`messages[].id`) and `status:<wamid>:<status>` (`statuses[].id`, the sent message's wamid, and `statuses[].status`); per item, so a retry batched differently still dedupes (P1). An account-level change has no event ID from Meta, so it is keyed `<field>:<entry.id>:<entry.time>:<digest>`, the digest the first 32 hex digits of the SHA-256 of its `value` as stored: the same change has the same key however it is batched, and another value in the same second, or the same value at another time, is another change (step 2.8a). A change without a usable WABA ID or an integer `time` is not stored. A duplicate is not stored and queues nothing |
| Not stored | 200, counted as `ignored` in the log: `phone_number_quality_update` (its events are now only `ONBOARDING` and `THROUGHPUT_UPGRADE`, and its `max_daily_conversations_per_business` can then be a throughput level, so limits come from `business_capability_update` and the sync instead, decided 22 Nov 2026); `account_update` and `message_template_quality_update` (Phase 8 alerts); any other field; value-level `errors` (no item ID); items without a usable ID; changes without a phone number ID. Subscribed in Meta's dashboard: `messages`, `business_capability_update` from step 2.8a, and `message_template_status_update` and `template_category_update` from step 2.8b (`docs/staging-runbook.md`) |
| Queueing | One `ProcessWhatsAppWebhook` job (IDs only) per stored row, created after the tenant's transaction commits; it processes the row (step 2.4b, section 1). Since step 2.4a the webhook sweep queues it again for a row still unprocessed past the grace period (section 1): message rows, status rows since 2.7, and every WhatsApp row since 2.8a. A row of a kind the job does not process is closed as `event_unsupported`, never retried |
| Inbound types handled | Stored as (step 2.4b): text → `text`; interactive `button_reply` and `list_reply`, and a template's quick-reply `button` → `interactive`, body the reply's title or text (the button ID stays in the webhook payload for Phase 5); image and document → their type, body the caption; audio → its type, no body (its media ID stays in the webhook payload, kept 30 days); location → its type, body the pin's place as text since step 4.5b (below; older rows have none); video, sticker, contacts, order, reaction, system and any other type → `unsupported`, no body. Since step 4.5a a voice note (`audio`) or an image gets one media download (below); nothing else is downloaded. Reactions and system messages never open a lead on their own |
| Status updates | sent, delivered, read, failed → `messages.status`, forward only; a failure sets `messages.error_code` and the send action stays succeeded (step 2.7, below) |
| Click-to-WhatsApp referral | `referral` object on the first message: `source_id`, `source_type`, `source_url`, `headline`, `ctwa_clid` → `ad_referrals`; `ctwa_clid` stored for Conversions API matching |

**Sending**

- `POST /{phone-number-id}/messages` on the Graph API with the business token.
- Free-form text and media only inside the 24-hour customer-service window (`conversations.window_expires_at`); outside it, an approved template.
- Quote and invoice PDFs sent as `document` messages with a signed URL or uploaded media ID.
- Accept / Request Changes as interactive reply buttons (button IDs carry the quote version ID).
- Opt-out keywords (STOP and tenant-configured words) checked on every inbound message before the AI sees it. Built in step 2.5 (`workflow-spec.md` section 13, Opt-out): a text or interactive reply whose whole normalised text is a keyword opts the contact out, in the inbound job's transaction; every outbound action to an opted-out contact is then refused, and every send action names the contact as its recipient (step 2.6a), except a staff member's free-text reply inside the window the client opens by writing again (step 2.9b, below).

How step 2.6a sends (decided 21 Nov 2026):

- **Queueing.** `integrations.WhatsAppMessages` queues a text or a template message for a conversation, as the system
  actor (the sender is the system or the AI; staff replies are step 2.9b, below). One transaction stores the message as
  `queued` and creates a `whatsapp.send` action whose recipient is the conversation's contact and whose payload is the
  message ID only, never the text, so retention clears the text in one place. The message ID is derived from the tenant
  and the idempotency key, so queueing the same send twice stores one message and one action (P1). Another tenant's
  conversation or template is not found (P9). Queueing share-locks the conversation's contact before it writes
  anything, so it takes its locks in the inbound job's order (contact, conversation, actions, messages) and cannot
  deadlock with an opt-out being processed. A conversation a staff member has taken over (step 2.9c,
  `workflow-spec.md` section 13) takes no system or AI message: queueing refuses it, under the conversation's lock,
  and stores nothing (a repeat of a send queued before the take over still returns it). Text is 1 to 4,096
  characters, Meta's limit for a text message. A
  template's parameter values are stored on the message (`messages.template_params`), positional or named; named
  parameters are lowercase letters and underscores, as Meta requires ("unique, single strings, composed of lowercase
  characters and underscores"; no digits, re-checked 22 Nov 2026), and at most 64 characters, Northstar's own cap (Meta
  lists none). The template reader (step 2.8b) uses the same rule, so a placeholder with a digit in its name is not a
  variable.
- **The text of a template message** (step 2.9a). Queueing renders it from the template's stored body and variables
  and stores it as the message's body, for system, AI and staff sends alike, so the inbox shows what was sent: each
  `{{1}}` ... `{{n}}`, or each `{{name}}`, replaced by its value as given, and any other placeholder left as written. The
  values must match the variables exactly (one for each number 1 to n, or one for each name, and no others), or the
  queueing is refused, as Meta would refuse the send. A template Meta has not given a body and variables for yet has no
  text (body null), and its values are not checked against variables. A repeat of a queued send returns the stored
  message without rendering again. The send itself still fills the template from `template_params`; the stored text is
  for people, and retention clears it with every other body. Queueing also moves the conversation's
  `last_message_at` forward (`data-model.md` section 4), locking the conversation after the contact's shared lock, so
  the order above is unchanged.
- **The window, when the send runs.** The handler reads the conversation when the action runs, not when it was queued,
  so a send that waited for approval, a retry or a reconnect sees the window as it is then. The window counts as open
  only while `window_expires_at` is more than 2 minutes away on the database's clock (a margin for clock differences
  and the time a send takes); a conversation with no inbound message has none. Inside it, free text is sent. Outside
  it, a text message fails permanently as `window_closed_no_template` and its message is `failed` with that code (W33).
  A template message is sent inside or outside the window.
- **No automatic switch to a template.** A text send never turns into a template send. The switch in `workflow-spec.md`
  section 12 is a new template send from the Phase 3 engine, so every message row records exactly what was sent
  (step 3.5b, below).
- **Sends for a lead** (step 3.5b, decided 2 Dec 2026, the 3.5 plan; `workflow-spec.md` section 5). The engine queues a
  step's message through workflow's `ClientMessages` port, which this module implements over `WhatsAppMessages`
  (`queueForLead`), inside the engine's transaction for the lead and under its locks (the contact shared, then the
  conversation, as every send). The message names its lead (`messages.lead_id`); the send action carries the step's
  key, lead, stage entry, step and action name, and its approval (`workflow-spec.md` section 9: by the action's name
  and the business's mode, since step 3.7a). The choice
  between the step's text and its template is made then, with the sender's 2-minute margin on the database's clock:
  inside the window the text (the template only if there is no text), outside it the template (the text only if there
  is no template, which fails as above). The template is the business's template of that name and language that Meta
  has not deleted, with the step's values, checked against its variables then; its status is read when the send runs.
  Nothing is queued for a paused conversation, a lead with no conversation, a template the business does not have, or
  values that do not match, and the step stops with that code. Sends with no lead stay as they were: `queueText` and
  `queueTemplate` (the Phase 2 gate's tool) and staff replies name none. Since step 4.4b a send names its sender:
  `system` (every step's, the default) or `ai` (an AI turn's reply, `workflow-spec.md` section 11), stored as the
  message's sender_type. An `ai` send takes no approval: asking for one is refused before anything is queued.
- **A retried send** (step 3.8b; `workflow-spec.md` section 10). A member's Retry of a stopped step queues its send in
  the member's own transaction, through the same port: the step's message chosen by the window as above, an automated
  message (sender `system`) naming the lead, through `WhatsAppMessages.queueRetryForLead`, which an admin or a staff
  member calls where `queueForLead` is the system actor's, under the same locks taken first (the conversation of the
  send retried, or the lead's; a staff member's is one assigned to them, else 404, P11). A send that was an edit is
  resent as that edit (`queueResendForLead`): a staff message from the editor's membership with the edited text or
  template values, the window and consent decided as for the edit, never the step's draft. A paused conversation
  queues neither.
- **A held send** (step 3.8c; `workflow-spec.md` sections 10 and 13). While the business's automation is paused, a send
  of a message the system or the AI wrote is held when the worker claims it (paused as blocked `automation_held`), and
  Meta is not called; its message stays `queued`. A staff member's message (a reply, an edited send, a resend) is not
  held. Resuming releases the held sends at the later of their time and now, and each is then read and sent as above.
- **Delivery statuses of a lead's send** (step 3.5b). `message.status` is recorded on the message's lead, so the engine
  processes it with the lead's other events; one for a message with no lead has none and closes as `no_lead`.
- **Template status,** read when the send runs (W34; step 2.6a, by status since step 2.8c). Approved sends. Paused
  blocks the send as `template_paused` without calling Meta (its message stays `queued`) until the template is
  approved again. Rejected, disabled, deleted and archived fail it permanently as `template_rejected`,
  `template_disabled`, `template_deleted` or `template_archived`, and draft and submitted as `template_not_approved`,
  message `failed` with that code. A template's status change also reaches its sends already queued (Template status
  from Meta, Dependent sends, below).
- **The connection.** The business's WhatsApp integration must be `connected` with a credential, or the send pauses
  as auth `integration_not_connected` without calling Meta. The business token is decrypted only in the worker,
  through the credential store (section 7), when the call is made, and is never logged. A credential that cannot be
  decrypted pauses the send as auth `credential_unreadable` and sets the integration to `error`.
- **Accepted.** Meta's message ID is stored once (`messages_set_once`) with status `sent` and `sent_at` (the database's
  time), in one transaction with the integration's `last_success_at`. A re-run finds the ID and succeeds without
  calling Meta again (P1). Delivery status webhooks move the message on from there (step 2.7).
- **Failures,** classified as section 1 says. A retryable failure follows the WhatsApp send schedule
  (`workflow-spec.md` section 10) and leaves the message `queued`; a permanent one fails the send at once. Meta refusing
  the template itself (132001, 132015, 132016) requests a sync (step 2.8c), so the template's status here and its other
  sends catch up; 132015 blocks the send as `template_paused` rather than failing it. An auth
  failure sets the integration's status to `error` with its code and pauses the send; every other send of the business
  then pauses when it is claimed, without calling Meta, until the integration reconnects (resuming is the reconnect
  step's). Every call to Meta updates the integration's health: `last_success_at`, or `last_error_code` and
  `last_error_at`. A send that ends without success (failed, or cancelled because its contact opted out, at creation,
  at claim or by the opt-out itself) marks its message `failed` with the action's code in the same transaction
  (`contact_opted_out` for an opt-out). A message Meta has accepted is never marked failed.
- **Duplicates, a known and accepted risk.** Meta's send API takes no idempotency key. A send whose answer is lost after
  Meta accepted it (a client timeout, a dropped connection, or a failure storing the returned ID) is retried and can
  reach the client twice. Permanent errors are never retried, the HTTP client gives up well before the handler's
  timeout so an answer that arrives is always stored, and once the ID is stored no re-run sends again.
- **Not yet:** documents, media and interactive buttons are Phase 5 (the Cloud API adapter, Meta's error codes and the
  pinned Graph API version are step 2.6b, below). No opt-out confirmation is sent, and every send to an
  opted-out contact stays refused, replies included, but for step 2.9b's staff reply (below).
- **Logs:** action and message IDs, attempt numbers, outcome classes and fixed codes only; never text, template
  parameters, phone numbers, wamids, phone number IDs or tokens.

How step 2.9b queues a staff member's reply (decided 22 Nov 2026):

- **Endpoint.** `POST /api/v1/conversations/{id}/messages` with `{"type": "text", "text"}`, or `{"type": "template",
  "templateId", "values": [...]}` (positional) or `"namedValues": {...}` (named), and an `Idempotency-Key` header
  (1 to 100 letters, digits, `_`, `.`, `:` or `-`). Admins reply in any conversation of the business, staff in their
  assigned ones; another member's, an unassigned one (for staff) and another tenant's are the same 404 as a missing one.
  The sender is the caller's own active membership (`sender_type` `staff`, `sender_membership_id`), never a value in
  the request. 201 with the queued message; the send runs on the worker as every send does.
- **What may be sent,** decided under the conversation's contact's shared lock and the conversation's lock, with the
  sender's 2-minute margin on the database's clock: inside the 24-hour window free text only (a template is 409
  `window_open_use_text`, as Meta charges per template sent inside an open window since 1 October 2026); outside it an
  approved template only (text is 409 `window_closed`, any other status 409 `template_not_approved`), its values
  matching its variables (400 `template_values_mismatch`). To an opted-out contact only free text, inside the window
  the client opened by writing after their latest opt-out (`workflow-spec.md` section 13), else 409
  `contact_opted_out`; each such reply is audited as `message.sent_after_opt_out`. A refused reply stores nothing.
  The send checks the window again when it runs (W33).
- **The same request twice (P21).** The key is scoped to the caller's membership; the message ID derives from it as for
  every send, and the action's key is `whatsapp-send:staff:<membership>:<key>`. A repeat with the same reply in the
  same conversation is 200 with the same message, and stores and sends nothing more, however the two arrive (the
  conversation's lock serialises them); the same key with another reply, or in another conversation, is 422
  `idempotency_key_reused`. Other members' keys never collide.
- **A closed conversation** is reopened by the reply, under the same lock, and the conversation's latest activity moves.
- **Lock order,** as every path that touches a message: the contact (shared), the conversation, then the message and
  the action, whose `actions_refuse_opted_out` check reads the contact again under the same shared lock.
- **Logs:** INFO `whatsapp.send.staff_reply_queued` with the message and action IDs, whether it was created, its
  status, `after_opt_out` and `reopened`; never the text, values, key or numbers.

How step 3.7c queues an edited send (decided 4 Dec 2026, the 3.7 plan; `workflow-spec.md` section 9, Edit):

- **What it is.** A member's Edit of a lead's step send that waits for review is a new staff message that replaces the
  draft: workflow's `ClientMessages` port (`queueEdited`), implemented over `WhatsAppMessages.queueEditForLead`, in the
  decision's transaction, as the editing admin or staff member. The message is in the draft's conversation and names
  the draft's lead, with `sender_type` `staff` and the editor's own active membership. Its action has the draft's key
  with `:edited`, its lead, stage entry, step and mode, names the draft as the action it replaces, and needs no review;
  its message ID derives from its key, as every lead's send's.
- **What may be sent,** decided under the draft's contact's shared lock and its conversation's lock, taken before the
  lead's (`workflow-spec.md` section 6's order), with the sender's 2-minute margin, as a staff reply: the draft's own
  kind only (422 `edit_shape_invalid` otherwise). New text: inside the window only (409 `window_closed`), and to an
  opted-out contact only inside the window the client opened by writing after their latest opt-out (409
  `contact_opted_out` otherwise; audited as `message.sent_after_opt_out`). New values: the draft's template and
  language, inside or outside the window (the draft chose the template), never to an opted-out contact (409
  `contact_opted_out`), matching the template's variables (400 `template_values_mismatch`, `template_values_too_large`);
  the template's status is read when the send runs (W34). Unlike an engine's send, a paused conversation does not
  refuse it, and unlike a staff reply it never reopens a closed conversation (a lead's conversation): it moves the
  conversation's latest activity only. A staff member edits only in a conversation assigned to them (P11); another
  one is 404. A refused edit stores nothing.
- **Logs:** INFO `whatsapp.send.edit_queued` with the message, action, lead and replaced action IDs, its status and
  `after_opt_out`; never the text, values or numbers.

How step 2.6b calls Meta (decided 21 Nov 2026):

- **Request.** `POST {base URL}/{version}/{phone-number-id}/messages` with `Authorization: Bearer <business token>` and
  a JSON body: `messaging_product` `whatsapp`, `recipient_type` `individual`, `to` the contact's E.164 number (Meta's
  example keeps the leading `+`), then `type` `text` with `text.body`, or `type` `template` with `template.name`,
  `template.language.code` and, when the template takes values, one `body` component whose `parameters` are
  `{"type": "text", "text": ...}` in order, each with `parameter_name` for named values. A template without values
  sends no components. The phone number ID must be digits, as Meta's are, or the send fails as permanent
  `phone_number_id_invalid` without a request. Java's `HttpClient`, no SDK; redirects are never followed, so the token
  goes to the configured host only.
- **Version, pinned.** `northstar.whatsapp.graph.version=v26.0` in `application.properties` (released 29 Jul 2026; its
  changelog changes nothing for messaging, and the legacy protocol features it removes are not used; v27.0, released 4
  Nov 2026, had no changelog page to review when checked). The base URL is `northstar.whatsapp.graph.base-url`
  (`https://graph.facebook.com`). Neither is set per environment: no component's app spec has a variable for either
  (`StagingAppSpecTests`), so every environment calls the version the repo names. A version not shaped like `v26.0`,
  or a base URL that is not bare HTTPS (plain HTTP only to a loopback test stand-in), refuses startup, naming the
  setting.
- **Bumping the version,** well before the pinned version's expiry date in Meta's Graph API changelog
  (`deploy-checklist.md`): (1) read Meta's Graph API changelog for the new version and the WhatsApp Business Platform
  changelog for changes to `/messages`, templates and error codes; (2) change `northstar.whatsapp.graph.version` alone,
  in its own pull request that says what the changelogs say, with the tests green (`CloudApiWhatsAppSenderTests` and
  `WhatsAppCloudApiConfigurationTests` check the request path carries the configured version); (3) once a business can
  connect WhatsApp (onboarding, Phase 8), send a test message to staging's test number after the deploy; (4) update the
  version, date and Sources entry here.
- **Timeouts.** Connect 5 s, request 15 s: 20 s at most, well under the handler's 30 s, so an answer that arrives is
  stored before the attempt could be cut off and retried as a duplicate.
- **Answers.** A 2xx with `messages[0].id` is accepted, whatever `messages[0].message_status` says; delivery comes from
  status webhooks (step 2.7). A 2xx without an ID fails permanently as `response_unreadable` and is never retried, as
  Meta may have sent the message. Anything else is classified by Meta's `error.code`, as Meta advises ("Build your app's
  error handling around error codes instead of subcodes or HTTP response status codes"), with the table below. The HTTP
  status decides only when the code is missing or not in the table: 5xx, 408 and 429 are retryable (`http_<status>`),
  401 is auth (`http_401`), and anything else is permanent: `meta_<code>` for an unlisted code, so it can be looked up
  and added, or `http_<status>` without one. A client timeout is retryable `timeout`, a failed connection retryable
  `connection_error`. A `Retry-After` header, if Meta sends one, is honoured on a retryable answer.
- **Not documented by Meta** on the pages checked: the HTTP status of each error code (Meta says not to rely on it); a
  `Retry-After` header; what each `message_status` value (`accepted`, `held_for_quality_assessment`, `paused`, listed for
  paced templates) means; an idempotency key for sends; and whether a template with no values needs a `components`
  array.
- **Account-level failures** (131042, 368, 131031, 131045, 133010, 33, 131048, 131064) fail each send on its own, each
  with its own alert, and leave the integration `connected` with the code as `last_error_code`; grouping alerts per
  integration is Phase 8.
- **Logs:** Northstar's message ID, the HTTP status, Meta's numeric code, the class, our code and Meta's `fbtrace_id`
  (its support trace ID); never the request, the token, the numbers, Meta's message ID, or Meta's error `message` and
  `details`, which can echo the request.

**Meta's error codes** ([Meta: WhatsApp Cloud API error codes](https://developers.facebook.com/docs/whatsapp/cloud-api/support/error-codes),
checked 21 Nov 2026; `MetaErrors`, and `MetaErrorsTests` fails if this table and the code differ). Codes Meta lists
for other endpoints (template creation, registration, migration, Flows, media, insights and the Marketing Messages API)
are not mapped and fall to the status rule above, except 80008, which the message templates reference lists for the
management endpoints the sync calls (step 2.8a). "Judgement" marks a class Meta's text does not state outright.

| Meta code | Class | Our code | Meta's description |
| --- | --- | --- | --- |
| 0 | auth | `token_invalid` | Unable to authenticate the app user: the token expired or was invalidated, or the user changed a setting |
| 190 | auth | `token_expired` | The access token has expired |
| 3 | auth | `permission_missing` | Capability or permissions issue |
| 10 | auth | `permission_missing` | Permission not granted or removed |
| 200–299 | auth | `permission_missing` | Permission not granted or removed |
| 131005 | auth | `permission_missing` | Permission not granted or removed |
| 1 | retryable | `meta_request_or_server_error` | Invalid request or possible server error (judgement: retried; a request that really is invalid fails once its attempts are used) |
| 2 | retryable | `meta_unavailable` | Temporary downtime or overload |
| 131016 | retryable | `meta_unavailable` | A service is temporarily unavailable |
| 131000 | retryable | `meta_unknown_error` | Unknown error; "Try again" |
| 4 | retryable | `rate_limited_app` | The app reached its API call rate limit |
| 80007 | retryable | `rate_limited_waba` | The WhatsApp Business Account reached its rate limit |
| 80008 | retryable | `rate_limited_waba_management` | Too many calls to this WhatsApp Business account; wait and try again (listed for the management endpoints the sync calls, step 2.8a) |
| 130429 | retryable | `rate_limited_throughput` | Cloud API message throughput reached |
| 131056 | retryable | `rate_limited_pair` | Too many messages to the same recipient in a short time; "Wait and retry" |
| 131057 | retryable | `account_maintenance` | The Business Account is in maintenance mode, for example a throughput upgrade (judgement: temporary) |
| 100 | permanent | `invalid_parameter` | Unsupported or misspelled parameters |
| 131008 | permanent | `missing_parameter` | A required parameter is missing |
| 131009 | permanent | `invalid_parameter_value` | A parameter value is not valid |
| 135000 | permanent | `invalid_request` | Unknown error with the request parameters |
| 131051 | permanent | `unsupported_message_type` | Unsupported message type |
| 131021 | permanent | `recipient_is_sender` | Sender and recipient are the same number |
| 131026 | permanent | `recipient_unreachable` | Unable to deliver the message |
| 130403 | permanent | `recipient_blocked_by_business` | The business has blocked the user; "Do not retry" |
| 131050 | permanent | `recipient_stopped_marketing` | The user stopped receiving marketing messages; "Do not retry" |
| 131047 | permanent | `window_closed` | More than 24 hours since the user last replied; send a template |
| 131049 | permanent | `held_for_ecosystem` | Marketing message held for ecosystem health; "Retrying does not guarantee delivery" (judgement: our retries end within 81.5 minutes) |
| 130472 | permanent | `held_for_experiment` | Not sent, as part of an experiment |
| 132000 | permanent | `template_param_count` | The number of values does not match the template |
| 132001 | permanent | `template_not_found` | The template does not exist in that language, or is not approved (step 2.8c: also requests a sync) |
| 132005 | permanent | `template_text_too_long` | Translated text is too long |
| 132007 | permanent | `template_policy_violation` | Template content violates a WhatsApp policy |
| 132012 | permanent | `template_param_format` | Values formatted incorrectly |
| 132015 | blocked | `template_paused` | Template paused for low quality (step 2.8c: the send waits until the template is approved again, and a sync is requested) |
| 132016 | permanent | `template_disabled` | Template paused too many times and now permanently disabled (step 2.8c: also requests a sync) |
| 131063 | permanent | `marketing_disabled_on_cloud_api` | Marketing templates are disabled for the business's Cloud API |
| 131042 | permanent | `payment_method_error` | An error with the payment method |
| 368 | permanent | `account_restricted` | The account is restricted or disabled for a policy violation |
| 131031 | permanent | `account_restricted` | The account is restricted, disabled or locked |
| 130497 | permanent | `country_restricted` | The account may not message users in some countries |
| 131048 | permanent | `sending_restricted` | Sending from this number is restricted; "Check your quality status" (judgement: not lifted within our retries) |
| 131064 | permanent | `messaging_limit_restricted` | Messaging limit for template misclassification, lifted after the enforcement period (judgement: as 131048) |
| 131045 | permanent | `number_not_registered` | Phone number registration error |
| 133010 | permanent | `number_not_registered` | The phone number is not registered on the platform |
| 33 | permanent | `number_deleted` | The business phone number was deleted |
| 131037 | permanent | `display_name_not_approved` | The 555 number has no approved display name |

How step 2.7 applies statuses (decided 21 Nov 2026):

- **One transaction per status row,** as the system actor in its tenant: the webhook row is locked (one already
  processed is left alone, P1), the slice read (its `statuses[0]` `id` and `status` must match the row's key, or the
  row closes as `payload_invalid`; `timestamp` is Unix seconds; only `errors[0].code` is read), the outbound message
  with that wamid locked, the status applied, `message.status` recorded and `processed_at` set. Meta's statuses are
  `sent`, `delivered`, `read`, `failed` and `played`; `played` (voice messages, which Northstar does not send) and
  anything else close the row as `status_unsupported`.
- **Forward only:** `queued` < `sent` < `delivered` < `read`, any jump forward allowed. `failed` replaces `queued` or
  `sent` only (a status always finds its message `sent`: 2.6a stores Meta's ID with that status), and nothing leaves
  `failed`. The guarded update decides, and the trigger `messages_status_forward` (SQLSTATE NSM02, every role) refuses
  any other move as the backstop. Meta's timestamp fills `delivered_at` or `read_at` once (`messages_set_once`);
  `sent_at` stays the database's time from step 2.6a.
- **What each status does.** Forward: applied, recorded, closed. The same status again (Meta's `sent` after our own,
  or a replay): nothing changes, recorded under its dedupe key (a no-op if already there), closed. Backward (`sent`
  after `delivered`, say), or `failed` after `delivered` or `read`: ignored, nothing recorded, an INFO line with IDs,
  closed. A late `delivered` after `read` (Meta may skip `delivered` when a message is read at once, as read implies
  delivered): the status stays `read`, `delivered_at` is filled if it was empty, `message.status` is recorded under
  `delivered`'s own key, an INFO line, closed.
- **A failure after sending** sets `error_code` from Meta's code through the error table (section 2, Meta's error
  codes): the table's code, `meta_<code>` for an unlisted one, `delivery_failed` when Meta sends none; the class does
  not apply, as nothing is retried. The send action stays `succeeded`, as finished actions are never reopened; the
  failure shows on the message (inbox, step 2.9) and as `message.status` `failed` with its code (listed as needing
  attention, step 3.8a), and a WARN line `webhook.status_failed` with IDs and the code.
- **A status before its message** (Meta's webhook beating 2.6a's commit of the ID, or a send we never stored) is not
  dropped: the row stays unprocessed with the retryable code `message_not_found_yet` and the sweep retries it on its
  ladder (section 1); still unmatched at 24 hours, it is closed with that code and the ERROR line
  `webhook.failed ... final=true`, as an unmatched status can mean a send Meta accepted whose ID was not stored.
- **Locks:** the webhook row, then the message; never the contact, conversation or action. Two statuses of one message
  wait for each other at the message.
- **Not stored:** the `pricing` and `conversation` objects (usage metering, Phase 8), nor `recipient_id`.
- **Logs:** webhook event and message IDs, statuses and fixed codes only; never wamids, phone numbers, text, or Meta's
  error title, message or details.

**Quality and limits:** store the number's quality rating and messaging limit; alert the admin when quality drops.

How step 2.8a does it (decided 22 Nov 2026; Meta's pages checked 21 and 22 Nov 2026, Sources):

- **What Meta reports now.** Messaging limits are set per business portfolio and shared by all its numbers
  ([Meta: messaging limits](https://developers.facebook.com/documentation/business-messaging/whatsapp/messaging-limits)):
  new portfolios start at 250, then 2,000, 10,000, 100,000 and unlimited. A number's limit is read from its
  `whatsapp_business_manager_messaging_limit` field (Meta's example: `TIER_250`, on v27.0); `messaging_limit_tier` is
  deprecated. Webhooks report the limit in `max_daily_conversations_per_business` (`business_capability_update`;
  `phone_number_quality_update` too, but see Not stored above); the older `max_daily_conversation_per_phone`,
  `current_limit` and `old_limit` were deprecated for removal in February 2026, so none of them is read. No webhook
  carries a number's messaging quality any more (`account_update` carries calling quality only), so the quality rating
  comes only from the sync.
- **Values** (`data-model.md` section 9). `quality_rating`: `green`, `yellow`, `red`, `unknown`, from Meta's `GREEN`,
  `YELLOW`, `RED`, and `NA` or `UNKNOWN` (Meta's pages show these and publish no full list; matched in any case).
  `messaging_limit`: `tier_50`, `tier_250`, `tier_2k`, `tier_10k`, `tier_100k`, `tier_unlimited`, `tier_not_set`, from
  Meta's `TIER_` names exactly. Null: never read from Meta. A value Meta does not document is never stored: the stored
  value is kept, with a WARN and a fixed code, and never the value itself. Meta's `business_capability_update` example
  shows the number `2000` where its field table lists only `TIER_` names; a number is treated as unrecognised.
- **The limit webhook.** A `business_capability_update` is routed by WABA ID, stored per change (above) and processed by
  the job in the account's tenant: a documented limit is set on every number of that WABA in the tenant (their rows
  locked in ID order), in arrival order with no ordering check, since the limit drives nothing yet and every sync reads
  it again. No limit field: nothing changes, the row is closed. An unrecognised limit: the row is closed as
  `messaging_limit_unrecognised`, WARN. A WABA with no number in the row's tenant: closed as `account_not_found`, ERROR
  (routing never produces it; P9). An unusable slice, or one that does not match its key: `payload_invalid`.
- **The sync** is a `whatsapp.sync` action (every external call is an action), with no recipient, run by the worker as
  the system actor with the business's decrypted token. It reads each of the business's numbers with
  `GET /{version}/{phone-number-id}?fields=quality_rating,whatsapp_business_manager_messaging_limit` (then, since step
  2.8b, the templates: Template status from Meta, below), one after another, and records each number in its own transaction. Retries: 3 attempts, waiting 30 s and
  5 min (`workflow-spec.md` section 10); its timeout is 4 minutes, under the 5-minute lease.
- **The pinned v26.0 and the limit field.** Meta does not say when `whatsapp_business_manager_messaging_limit` was
  added, and the Graph API answers a field a version does not have with error 100 rather than leaving it out. So a 100
  on the full read is followed by one read of `quality_rating` alone; if that succeeds, the number's stored limit is
  kept. A limit missing from the answer, or refused this way, is INFO `whatsapp.sync.value_kept ... code=
  messaging_limit_absent reason=not_in_answer|field_refused`, and the sync succeeds. Staging cannot show which happens
  until a business is onboarded (Phase 8).
- **When.** A recurring platform job every hour asks the allowlisted `northstar.tenants_with_whatsapp()` (tenant IDs of
  businesses whose WhatsApp is connected with a credential and who have a number) and queues one tenant job per tenant
  for the current 6-hour block of UTC (00, 06, 12, 18); that job creates the action keyed
  `whatsapp-sync:scheduled:<block>`, so each business syncs once per block and a restart neither skips nor repeats one.
  On demand, `integrations.WhatsAppSync.request()` (system actor only) creates `whatsapp-sync:requested:<block>` per
  10-minute block, so a burst of requests syncs once (P1); since step 2.8b the template webhooks call it.
- **Failures** are classified by the error table above, as for sends; 80008 ("Too many calls to this WhatsApp Business
  account") is retryable. A failed read stops the sync, and the integration's health is recorded after every call: an
  auth failure sets it to `error` and pauses the sync, which raises its auth alert; later syncs pause before calling
  Meta. WhatsApp not connected pauses the sync as auth `integration_not_connected` without calling Meta.
- **Quality drops** (green to yellow or red, yellow to red) are a WARN `whatsapp.account.quality_dropped` with the
  account ID and the two values: the admin's alert until Phase 8. A rating appearing, a rise, or `unknown` is no drop.
  Since only the sync reads quality, a drop shows up as much as 6 hours late.
- **Logs:** action, account and webhook event IDs, attempts, Northstar's values (`green`, `tier_2k`), classes and fixed
  codes; never the token, phone number IDs, WABA IDs, Meta's raw values or Meta's error text.

**Template status from Meta** (step 2.8b, decided 22 Nov 2026; Meta's pages checked 21 and 22 Nov 2026, Sources).
Read-only: Northstar pulls each business's templates from Meta and applies Meta's template webhooks; creating and
submitting templates is onboarding's (Phase 8), with their wording approved first. Templates are written only through
`contacts.MessageTemplates`, as the system actor.

| Meta's status or event | Ours | Note |
| --- | --- | --- |
| `PENDING` | `submitted` | Waiting for Meta's review |
| `IN_APPEAL` | `submitted` | A rejection under appeal |
| `APPROVED` | `approved` | The only status a send goes out on |
| `REINSTATED` | `approved` | "No longer flagged or disabled and can be sent in template messages again" |
| `PAUSED` | `paused` | For low quality: 3 hours the first time, 6 the second; Meta unpauses it |
| `REJECTED` | `rejected` | Meta's reason is logged as a fixed code |
| `LIMIT_EXCEEDED` | `rejected` | Judgement: refused for the account's template limit, so it will not send as it stands |
| `DISABLED` | `disabled` | After a third pause |
| `PENDING_DELETION` | `deleted` | Deleted at Meta; Meta keeps delivering it for up to 30 days |
| `DELETED` | `deleted` | Also any template missing from a complete listing |
| `ARCHIVED` | `archived` | A year without sends; deleted after 28 days unless unarchived |
| `FLAGGED` | unchanged | Low quality, not paused yet: WARN `webhook.template_flagged` |
| `LOCKED` | unchanged | Cannot be edited: INFO `webhook.template_noted ... event=locked` |
| `UNARCHIVED` | unchanged | Meta restores a status the event does not name: a sync is requested |

Any other event (Meta documents no unpause event, for one) changes nothing, closes the row as
`template_event_unsupported` and requests a sync, which reads the template's real status. `TemplateStatusesTests` fails
if this table and the code differ.

- **Order.** Meta retries webhooks for up to 7 days and does not keep them in order, so a late PAUSED could undo a newer
  APPROVED. Every write from Meta carries Meta's time for it: a webhook's `entry.time`, or when a sync's listing started
  (on the worker's clock). It applies only if that time is not older than the template's `meta_updated_at`; otherwise
  nothing changes (INFO `..._stale`). A write that changes nothing else still moves `meta_updated_at` forward. Webhooks
  and the sync use the same rule, so each sync corrects anything a webhook got wrong; a skew between Meta's clock and
  ours can delay a correction to the next sync. One time covers status and category together.
- **The sync** (the `whatsapp.sync` action of step 2.8a, after the numbers) lists each WABA of the business's numbers
  with `GET /{version}/{waba-id}/message_templates?fields=id,name,language,status,category,parameter_format,components
  &limit=100`, then `&after=<cursor>` from `paging.cursors.after` while the page has `paging.next`. The URL is always
  built from the configured base; Meta's `next` URL is never followed. At most 100 pages per WABA, and no page is
  requested more than 150 seconds after the sync started (its timeout is 4 minutes). A template listed twice counts
  once, as first listed. Each template is then written in its own transaction:
  - matched by Meta's ID; else by name and language when that row has no Meta ID yet (a draft, or onboarding's), which
    takes the ID; else by name and language when that row's Meta ID is no longer listed (Meta deleted it and the name
    was used again), which then follows the new template (`replaced=true`); else inserted. Two listed templates with
    one name and language (two WABAs of one business) keep the first: WARN `whatsapp.sync.template_name_taken`;
  - its body is the BODY component's text and its variables `{"format": "positional"|"named", "names": [...]}`, from
    `parameter_format` (POSITIONAL when absent) and the body's own placeholders: numbers in order, or names in the
    order they first appear, each name 1 to 64 lowercase letters and underscores (step 2.9a: the rule a send's named
    values follow; a placeholder with a digit in its name is not a variable). Headers and buttons are not stored (Phase 5). Nothing is invented: a value Meta did not
    send keeps what is stored;
  - a status or category Northstar does not recognise, or a missing name or language, skips the template (WARN
    `whatsapp.sync.template_skipped` with a fixed code), and it is never deleted for being unread.
  After a complete listing (every WABA to its last page, every entry with an ID), the tenant's templates with a Meta ID
  the listing does not have are marked `deleted`. A partial listing applies what it read and deletes nothing (WARN
  `whatsapp.sync.templates_partial` with the reason). A listing failure fails the sync like a number read.
- **Status webhooks.** `message_template_status_update` (`message_template_id` an integer, `event`, `reason`) is applied
  to the template with that Meta ID, by the table above. A template the tenant does not have is never created from a
  webhook (it has no body): the row closes as `template_unknown` and a sync is requested, which inserts it. Locks: the
  webhook row, then the template's row. `approved_at` is set at the first approval, from Meta's time, and kept.
- **Category webhooks.** `template_category_update` with `previous_category` is a change Meta made: the template's
  `category` becomes `new_category`, and the change is flagged for the admin (step 3.5b, decided 2 Dec 2026): the
  category it had and Meta's time for the change (`previous_category`, `category_changed_at`), with a WARN
  `whatsapp.template.category_changed`. Its sends go on as before; step 3.8a lists the flag as needing attention, for admins, until acknowledged, and
  pricing by category is 8.4. A sync that reads another category than the one stored flags it the same way; a first
  category (a template that had none) is not a change. With `correct_category` and `category_update_timestamp` it is a notice that Meta will move the template from
  `new_category` (its current one, despite the name) to `correct_category` in 24 hours: logged only. A category not of
  Meta's shape (uppercase letters and underscores) closes the row as `template_category_unrecognised`. The category in
  a status webhook is not read.
- **Requesting a sync** from a webhook uses `integrations.WhatsAppSync` (step 2.8a), shared per 10 minutes, so a burst
  of unknown templates syncs once.
- **Alerts and logs.** A template newly unable to send (rejected, paused, disabled, deleted or archived) is a WARN
  `whatsapp.template.status_changed ... from=<status> to=<status> source=webhook|sync reason=<code>`, the admin's
  alert until Phase 8, and so is a category change (step 3.5b); other changes are INFO. Logs carry Northstar's template, action and webhook event IDs,
  statuses, Meta's categories, counts and fixed codes; never a template's name or text, Meta's template IDs, WABA IDs
  or cursors.
- **Dependent sends** (step 2.8c, W34, decided 22 Nov 2026). After every template the sync or a status webhook writes
  from Meta, in the same transaction, the template's sends still queued follow the status it then has, whether or not
  this write changed it (an unchanged sync or an older webhook included):
  - approved: sends blocked as `template_paused` resume, at the later of the time they were due and now;
  - paused: pending sends (due now, scheduled for later, or waiting for a retry) are blocked as `template_paused`,
    keeping their time and attempts; a send waiting for review keeps waiting, and is blocked if it runs while paused;
  - rejected, disabled, deleted or archived: pending, waiting-for-review and paused sends (auth pauses included) fail
    permanently with the template's code (`template_rejected`, `template_disabled`, `template_deleted`,
    `template_archived`), each message `failed` with it through the send's closing hook, each alerted and listed as
    needing attention (step 3.8a);
  - draft or submitted: nothing; a send fails as `template_not_approved` when it runs.
  The sends are found by their queued messages (`messages_queued_by_template`). A send processing an attempt is left
  to it: it reads the status when it runs. Lock order: the template, its queued messages' contacts (shared, in ID
  order), their actions, their messages; an opt-out locks the contact, then its actions and messages, so the two
  never deadlock, and a status change during an opt-out waits for it and then finds its sends cancelled. A reconnect
  resumes auth pauses only, and approval resumes template blocks only. One gap, accepted: a send that read `paused`
  in the moment its template was approved again stays blocked until the template's next write from Meta (any of its
  webhooks, or the next sync, at most 6 hours). Logs: INFO `whatsapp.template.sends template_id=<id> status=<status>
  blocked=<n> resumed=<n> failed=<n> source=webhook|sync` when any send changed, and `action.blocked`,
  `action.unblocked` per action with IDs and codes.

How step 4.5a downloads and stores media (decided 20 Dec 2026, the 4.5 plan; [Meta's media page](https://developers.facebook.com/documentation/business-messaging/whatsapp/business-phone-numbers/media)
checked 20 Dec 2026):

- **What is downloaded.** Each inbound voice note (`audio`) or image gets one `whatsapp.media_download` action, created
  by the inbound job in the message's own transaction, whether or not the message has a lead (W4: stored). Key
  `media:<message ID>`, so a replayed webhook creates nothing new (P1); payload the message ID only; no recipient (it
  messages no one, so an opt-out and a pause leave it alone); automatic, never reviewed. Documents wait for step 5.6's
  upload checks; video, stickers and other types are `unsupported` and never downloaded.
- **Allowed types and caps** (Meta's own limits). Images: `image/jpeg` and `image/png`, up to 5 MB. Audio:
  `audio/ogg` (Opus), `audio/mpeg`, `audio/mp4`, `audio/aac` and `audio/amr`, up to 16 MB. A type is compared by its
  base, case ignored, parameters such as `codecs=opus` dropped, and stored that way.
- **One attempt, in order:**
  1. The message: an inbound `audio` or `image` message of the current tenant, else permanent `media_not_downloadable`.
     One whose file is already stored succeeds at once and calls nothing (P1).
  2. The media ID and the number it was sent to, from the stored webhook slice (`message:<wamid>`). A slice whose
     payload retention has removed is permanent `media_expired`; one without a usable media ID (digits) is permanent
     `payload_invalid`.
  3. WhatsApp not connected, no credential, or one that cannot be decrypted: an auth pause, as for sends.
  4. `GET /{version}/{media-id}?phone_number_id=<the number>` with the business token: Meta processes it only if the
     media belongs to that number. A 404, or Meta's code 100 here (an unknown or expired ID), is permanent
     `media_expired`: Meta keeps a received file for 7 days only, so a download paused longer than that ends this way.
     Other failures are classified by Meta's code and the status, as sends are. An answer without a URL is retryable
     `response_unreadable`.
  5. The type and size Meta reports: a type not on the list for the message's kind is permanent `media_type_not_allowed`;
     a `file_size` (a string or a number) over the cap is permanent `media_too_large`, before anything is downloaded.
  6. The URL gets the token only if it is `https` to `lookaside.fbsbx.com` on the default port, with no credentials in
     it: Meta's page names no host, and the token never goes to any other. Anything else is permanent
     `media_url_refused`. The URL expires 5 minutes after Meta gave it, so it is never stored and each attempt asks
     again.
  7. `GET` the URL with the token, no redirects, 60 seconds at most. A `Content-Length` over the cap stops at once, and
     reading stops one byte past it: permanent `media_too_large`. A 404 is retryable `media_url_expired` (Meta: ask for a
     new URL and try again, which the next attempt does); a 401 is auth; 408, 429 and 5xx are retryable; any other
     status is permanent `http_<status>`. An empty body is retryable `media_empty`.
  8. The bytes: their SHA-256 must equal Meta's `sha256` when Meta sent one (64 hex digits, or the base64 of 32 bytes),
     else retryable `media_checksum_mismatch`; and their first bytes must be the type's (JPEG `FF D8 FF`, PNG
     `89 50 4E 47 0D 0A 1A 0A`, Ogg `OggS`, MP3 `ID3` or an MPEG frame, MP4 `ftyp` at byte 4, AMR `#!AMR`, AAC an ADTS
     header), else permanent `media_content_mismatch`.
  9. Stored through `MediaStore` (below) at `<tenant_id>/media/<message ID>.<ext>` (`jpg`, `png`, `ogg`, `mp3`, `m4a`,
     `aac`, `amr`), the type as its content type. The path is fixed, so a second attempt writes the same object again.
  10. The message's `media_path`, `media_mime_type` and `media_bytes`, set together and only once (`messages_set_once`,
      NSM01): a message that has them already keeps them (P1).
- **Retries:** the AI call's policy, 3 attempts waiting 10 s then 60 s (`workflow-spec.md` section 10), as a turn waits
  on the file (step 4.5b); each attempt has 3 minutes. A final failure is a `failed_action` in needs-attention, which
  is acknowledged; the message stays without a file.
- **Then the engine** (step 4.5b). The transaction that records the file also records `message.media` with the outcome
  `stored`, and the one that closes the action after a final failure records it with `failed` (`workflow-spec.md`
  section 6), so the AI's turn waits for the file but never for ever. An attempt that finds the file stored already
  records it too, which changes nothing when it is there.
- **Never logged:** the token, Meta's media ID, the URL, the stored path, the bytes, the caption or the type Meta sent.
  Logs carry the action and message IDs, the kind (`audio` or `image`), the size, the class and the fixed code:
  INFO `whatsapp.media.stored`, WARN `whatsapp.media.failed`, INFO `whatsapp.media.already_stored`.

**A location pin's body** (step 4.5b, decided 20 Dec 2026, the 4.5 plan). A `location` message is stored with a body
made from the pin: its name, then its address, when it has them, separated by a comma, then its coordinates to 5
decimals in brackets, for example `Taj Lands End, Bandra West, Mumbai (19.04294, 72.81924)`. Runs of white space and
control characters in the name and address become one space; an address that begins with the name is not repeated after
it. At most 500 characters: a longer name and address are cut, never the coordinates. Coordinates that are missing or
not a place on Earth are left out; a pin with nothing usable is stored with no body, and one with coordinates only is
`(19.04294, 72.81924)`. The place is the client's text, so it is never logged, and a pin is never an opt-out keyword
(only text and button replies are). Rows stored before step 4.5b keep no body.

**Media storage** (step 4.5a; `data-model.md` section 12, Storage). `com.northstar.storage.MediaStore` is the one way
to the files, shared infrastructure like `jobs`: it owns no tables and depends on `tenancy` only.

- **Paths.** A file is put under a folder and a name (`media`, `<message ID>.ogg`); the store adds the current tenant
  from the tenant scope, never from the caller. Reading takes a stored path, which must be exactly
  `<the current tenant>/<folder>/<name>`; any other path, another tenant's above all, is refused with
  `MediaPathRefusedException` before any call, and the refusal is never caught to hide it. Only the system actor puts or
  reads (the worker); outside a tenant scope it throws `MissingTenantContextException`.
- **The adapter**, chosen by `NORTHSTAR_MEDIA_STORE`: `none` (the default, blank included), with which every put and
  read fails permanently as `media_store_not_configured`, so downloads fail visibly rather than pretend; or `supabase`,
  Supabase Storage's S3 endpoint (path-style `PUT` and `GET /<bucket>/<path>`, AWS Signature Version 4 with the payload's
  SHA-256, the JDK's own HTTP client, no redirects, 60 seconds). With `supabase`, the worker needs
  `NORTHSTAR_MEDIA_STORE_ENDPOINT` (`https://<project-ref>.storage.supabase.co/storage/v1/s3`; plain HTTP to a loopback
  address literal only, for local Supabase; no credentials, query or fragment, and plain path segments with no `.` or
  `..`), `NORTHSTAR_MEDIA_STORE_REGION` (the project's region, e.g. `ap-south-1`),
  `NORTHSTAR_MEDIA_STORE_ACCESS_KEY_ID` and `NORTHSTAR_MEDIA_STORE_SECRET_ACCESS_KEY`, and stops at startup naming a
  missing or malformed one, never its value. A process with the worker off never builds it, and uses `none`. Any other
  value stops every process. The bucket is `media`.
- **Failures:** a timeout, a lost connection, 408, 429 and 5xx are retryable; a 401 or 403 is permanent
  `media_store_rejected`, with ERROR `media_store.key_rejected` (a platform key, as Resend's); a 404 on a read is
  permanent `media_not_found`; any other status is permanent `media_store_http_<status>`. Logs carry the status and the
  code only, never the path, the keys or the signature.

## 3. Razorpay

Each business collects into its own Razorpay account; Northstar creates payment links on its behalf and marks payments paid only from Razorpay's signed webhooks, backed by a reconciliation job.

**Connection:** the business connects its account in onboarding (API key pair or Razorpay partner authorisation, open decision); Northstar registers a webhook on that account with a per-tenant webhook secret.

**Creating a payment link**

- Payment Links API with: amount in paise, currency INR, customer name and phone, description (quote number + kind), `reference_id` = Northstar payment ID, `expire_by` = link expiry, notifications off (Northstar sends the link on WhatsApp).
- Store `razorpay_link_id`, link URL and expiry on the `payments` row.

**Webhook events to subscribe**

| Event | Northstar action |
| --- | --- |
| `payment_link.paid` | Payment → paid; engine event `payment.captured`; lead moves on |
| `payment_link.partially_paid` | Payment → partial; remainder link flow (Edge case W19) |
| `payment_link.expired` | Payment → expired; slot released; fresh-link flow |
| `payment_link.cancelled` | Payment → expired (cancelled by staff) |
| `payment.failed` | Record failure reason; fresh link after 1 failure, alert after 2 |
| `refund.processed` | Refund → processed; ledger + credit note finalised |
| `refund.failed` | Refund → failed; owner alerted |

**Validation:** verify the signature header (`X-Razorpay-Signature`, HMAC-SHA256 of the raw body with the tenant's webhook secret) before anything else; dedupe on the Razorpay event ID header and on `razorpay_payment_id`. Confirm header names against Razorpay's webhook validation docs during build.

**Refunds:** created through the Refunds API only after owner approval; amount from the cancellation policy; refund ID stored on `refunds`.

**Reconciliation:** every 15 minutes, a job fetches the status of payment links still pending past their expected time and of refunds still processing, so a delayed or missed webhook never leaves a booking stuck.

**Never:** store card or UPI details, mark paid from a client's screenshot or message, or let the AI change payment status.

## 4. Google: OAuth, Calendar and Sheets

One Google Cloud project serves all tenants; asking for the narrowest scopes keeps Google's app verification simpler and protects staff privacy.

**OAuth**

- Authorization-code flow with offline access; refresh tokens encrypted in `integration_credentials`.
- Business admin connects the business Google account (business calendar + Sheets); each staff member connects their own calendar.
- Scopes, narrowest that works (Calendar's decided 21 Dec 2026, the Phase 6 plan): `calendar.freebusy` (when someone is busy, never what with) and `calendar.app.created` (make a calendar, and write events only on calendars Northstar made); `drive.file` for Sheets, so Northstar can only touch spreadsheets it created or the user picked. Google's documentation does not say how each Calendar scope is classed, so confirm it in the Cloud Console (section 8).
- Connecting (built in step 6.2a). The signed-in member posts the code Google returned to Northstar's API, with a one-time state tied to them; no public endpoint takes it. A worker action exchanges it, as the client secret is set only on the worker, and stores the refresh token through the credential store (section 7). Access tokens stay in the worker's memory. The API cannot encrypt with the credential keys, so the code waits for the worker in a row of its own that expires 10 minutes after it is stored, is cleared when it is used, and is never logged; without the client secret it is of no use to anyone who reads it.
- Disconnecting (step 6.2b) revokes the token at Google, then deletes the stored credential.

How step 6.2a connects a calendar (decided 22 Dec 2026, the 6.2a plan):

- **Two calendars, two starts.** Every member connects their own calendar (`POST /api/v1/calendar-connections/me/connect`);
  only an admin connects the business's (`POST /api/v1/calendar-connections/business/connect`, 403 `admin_only` for
  staff). A start makes an attempt (`google_connect_attempts`, `data-model.md` section 9) tied to the member and the
  business, and answers 201 with the attempt's ID, Google's URL and when the attempt expires. A calendar that already
  has a connection is a 409 `calendar_already_connected`; reconnecting is step 6.2b. Starting again replaces the
  member's own open attempt for that calendar.
- **The request to Google.** Exactly `calendar.freebusy` and `calendar.app.created`, never more; `access_type=offline`
  and `prompt=consent`, so Google always returns a refresh token; `include_granted_scopes=false`, so no earlier grant is
  merged in; PKCE with S256 (a 32-byte random verifier) as well as the client secret; and a one-time state of 32 random
  bytes. The redirect URL is `NORTHSTAR_GOOGLE_REDIRECT_URI` (section 7), the frontend page that receives the code;
  nothing in a request changes it. The state and the verifier expire 10 minutes after the start. Only the state's
  SHA-256 is stored, and the verifier never leaves Northstar.
- **Completing.** The frontend posts `{"state", "code"}` to `POST /api/v1/calendar-connections/connect/complete` with
  the member's own login. The state must be this member's, in this business, still open and not expired, and a business
  attempt needs the member to be an admin still. Anything else (a state used before, expired, replaced, another
  member's or another business's) is one and the same 404, so nothing tells them apart. The state is then used up, the
  code is stored on the attempt (the database sets it to expire 10 minutes later), and a `google.calendar_connect`
  action is created with only the attempt's ID in its payload, all in one transaction: 202 with the attempt's ID.
- **The exchange, in the worker only.** The action locks the attempt, reads the code and the verifier, and clears both
  in the same transaction before calling Google, so a code is sent at most once and a second run finds nothing to do
  (P1). It then exchanges the code (with the verifier, the client secret and the configured redirect URL) and checks the
  scopes Google says it granted in the token answer, never the redirect. The refresh token is stored through the
  credential store under an ID derived from the action, and the connection is created in `calendar_connections`
  (status `connected`, no Google calendar yet). The access token Google returned is dropped: nothing here needs it.
- **The "Northstar" calendar** is not created here, so `google_calendar_id` stays null: step 6.6a creates it the first
  time it writes an event, after looking for one it made already, since Google's create call takes no idempotency key.
- **Refused grants.** Google granting fewer or more scopes than the two (`scopes_missing`, `scopes_unexpected`), no
  refresh token (`refresh_token_missing`), a calendar connected meanwhile (`already_connected`), or a member no longer
  active, or no longer an admin for the business's calendar (`membership_inactive`): the token is revoked at Google at
  once and nothing is stored. These are the member's outcomes, not failures, so the action succeeds and the attempt says
  why; a revoke that fails makes the action fail as `google_revoke_failed`, as a live grant is then left at Google.
- **Failures.** One attempt only, as the code is gone once used (`workflow-spec.md` section 10): Google rejecting the
  code (`authorization_code_rejected`), a code past its 10 minutes (`authorization_code_expired`), Google unavailable
  (`google_unavailable`: a timeout, a network error, 429 or 5xx), Google refusing Northstar's own client
  (`google_client_rejected`), any other refused request (`google_request_rejected`), and `google_not_configured`. Each
  fails the action, which alerts; the member connects again.
- **Outcome.** `GET /api/v1/calendar-connections/connect-attempts/{attemptId}` gives the attempt's status (`started`,
  `code_received`, `exchanging`, `connected`, `failed`, `replaced`, `expired`), its fixed result code and its
  connection; `GET /api/v1/calendar-connections/me` and `/business` (admins only) give the connection's status. No
  answer, log line or audit entry ever holds a code, state, verifier, token or the client secret.
- **The sweep.** Every minute, a platform job asks the allowlisted `northstar.tenants_with_google_connect_attempts_to_sweep()`
  which tenants have attempts to tidy, and each tenant's sweep: expires a state past its 10 minutes; fails a code past
  its 10 minutes that the worker never took (`authorization_code_expired`, an ERROR line); fails an exchange still
  running after 15 minutes (`exchange_interrupted`, an ERROR line: the worker stopped mid-exchange); and deletes
  attempts more than 30 days old.
- **A stored credential with no connection** (the worker stopped after storing it) is a live Google grant: step 6.2b's
  clean-up revokes it at Google before deleting it.
- **No account label.** Without an `email` or `openid` scope Google does not say which account was
  connected, so a connection has no account label.
- Revoked or expired refresh token → integration error, dependent actions pause, reconnect prompt.

**Calendar**

| Need | How |
| --- | --- |
| Availability | Free/busy query for the candidate staff members' main calendars over the requested window; returns busy times only, with no event IDs, so private event details are never read. The business calendar is not queried: it blocks nobody (decided 21 Dec 2026) |
| Cache | `busy_blocks`, read again every 15 minutes and before a hold or a booking. No push notifications: with these two scopes Google lets Northstar watch only the calendars it made, not a member's own ([Google: watch events](https://developers.google.com/workspace/calendar/api/v3/reference/events/watch), checked 21 Dec 2026). If 15 minutes proves too slow, adding `calendar.events.freebusy` would allow it |
| Northstar's calendar | Northstar creates a "Northstar" calendar in each connected account and writes jobs only there, so its own jobs never appear in the busy times it reads |
| Event content | The service, the client's name, the time and the place; never a phone number, price or notes |
| Create | On Scheduled: event in the business's Northstar calendar and in each crew member's; IDs saved in `appointments.google_event_ids` |
| Update | A reschedule patches the event in every calendar; replacing one of the crew deletes it from their calendar and creates it in the new member's, leaving the others |
| Cancel | Delete events; platform appointment kept as Cancelled |
| Conflicts | A busy time overlapping a job → conflict flag to admin (Edge case W29), up to 15 minutes after the event is made |

**Sheets**

- Northstar creates the spreadsheet (two tabs: Leads, Payments) in the business's Drive during onboarding, or the admin picks one through the Google Picker.
- Header row written by Northstar; first column `platform_record_id`, last columns `updated_at` and `sync_status`.
- Writes come from `sync_outbox` in batches per tenant (values batch update / append); rows located by `platform_record_id`, never by row number.
- Quotas are per project and shared by all tenants: batch writes, back off on 429, and request a quota increase before about 100 tenants.
- Inbound edits: only columns listed in `sheet_mappings.inbound_fields`, read on a schedule; compared against `updated_at`; protected-field edits are reverted and logged to `sheet_conflicts`.
- Never written to sheets: message transcripts, tokens, card or bank data.

## 5. Meta Conversions API and Marketing API

Lead stages go back to Meta through the Conversions API for business messaging, matched on the click ID from each click-to-WhatsApp chat; Meta does not deduplicate these events, so Northstar must send each one exactly once.

**Setup (per business)**

- Requires app permissions `whatsapp_business_management` and `whatsapp_business_manage_events`, Marketing API access, and the business connected through Embedded Signup ([Meta guide](https://developers.facebook.com/docs/marketing-api/conversions-api/business-messaging)).
- Create or fetch the dataset for the business's WABA (`POST/GET /{WABA_ID}/dataset`); store the dataset ID. Only one dataset can be linked to a page.

**Sending an event:** `POST /{DATASET_ID}/events` on the Graph API with `data[]` and `partner_agent` = "northstar".

| Field | Value |
| --- | --- |
| `event_name` | From the mapping below |
| `event_time` | Unix time of the stage change |
| `action_source` | `business_messaging` |
| `messaging_channel` | `whatsapp` |
| `user_data` | `whatsapp_business_account_id` + `ctwa_clid` (preferred); without a click ID: `page_id` + WABA ID + SHA-256 hashed phone |
| `custom_data` | `currency` = INR, `value` in rupees (Purchase and InitiateCheckout) |

**Stage → event mapping (configurable per business)**

| Northstar stage | Meta event | Role |
| --- | --- | --- |
| New lead from an ad | `LeadSubmitted` | Volume signal |
| Scored Warm or Hot | `QualifiedLead` | Quality signal |
| Payment pending (pre-final, default) | `InitiateCheckout` | Main optimisation event |
| Completed | `Purchase` with value | Value signal for ROAS |

**Rules**

- One event per lead per event name: `meta_events` unique on (tenant, lead, event\_name); Northstar never resends a succeeded event.
- Leads without a click ID (chat links, direct) are not sent by default; matching on hashed phone is limited and not guaranteed.
- Only events that happened in the WhatsApp thread go through this API.
- Each business can check events in its Events Manager; the onboarding guide shows them where.

**Marketing API (inbound):** with `ads_read` on the business's ad account, a daily job pulls campaign, ad set and ad names plus daily spend into `ad_spend_daily`, enabling cost per lead, per qualified lead and per booking.

## 6. Chat links, email, LLM and PDF services

These four are smaller integrations, but each follows the same adapter, retry and logging rules as section 1.

**Tracked chat links**

1. `GET northstar.com/c/{code}` → look up `chat_links`; unknown or inactive → friendly error page.
2. Create a `link_clicks` row with a short unique `ref_code`, UTM parameters and page referrer.
3. Redirect (302) to `https://wa.me/{business_number}?text=<prefill text + ref_code>`.
4. When the inbound message contains a known `ref_code`, attach the click and link to the lead; tag source.
5. QR codes generated with ZXing as PNG and SVG, stored in Supabase Storage.

**Email (Resend)**

- Sending domain verified (SPF, DKIM) before launch; separate sub-domain for transactional mail.
- Used for: staff invites, email verification, approval and failure notifications, Northstar's own subscription invoices.
- Bounces and complaints recorded; repeated bounces mark the address invalid (Resend webhooks, after the webhook pipeline in step 2.2).
- Sent as an `actions` row through `POST /emails` with the action's idempotency key in `Idempotency-Key`. Resend keeps a key 24 hours: the same key and body is not sent again (the first response comes back); the same key with a different body is refused (409 `invalid_idempotent_request`); the same key while the first request runs is a 409 `concurrent_idempotent_requests`.
- Classification: 429 rate limit (with `retry-after`), 5xx, timeouts, lost connections and a concurrent idempotent request are retryable; a rejected or suspended platform key, an unverified sender, daily or monthly quota exhaustion, 400/422 and an idempotency conflict are permanent. A rejected key also logs the platform event `resend_key_rejected` at ERROR.
- Invite emails derive their token from the action (HMAC of a platform key), so a retry is byte-identical and Resend's idempotency gives the invitee one email whose link works.
- Local development can use the Mailpit that the Supabase CLI runs (`NORTHSTAR_EMAIL_PROVIDER=mailpit`, localhost only).

**LLM provider**

- Accessed through Spring AI behind Northstar's own `AiService` interface, so the provider can change without touching the engine.
- Each call sends: system prompt (versioned), the business's name, tone, language, whether to reply in the client's (step 4.5c) and questions, its approved FAQ and catalogue excerpt, today's date in its timezone, the lead's current fields, the required fields and the fields the AI may fill in with their formats, the last 20 messages with their times, and only the tools allowed for the lead's stage (`workflow-spec.md` section 11, How step 4.3b builds the prompt).
- Structured output validated against a schema; invalid output → one retry, then Needs Human.
- Per-tenant token budgets and rate limits; usage written to `usage_daily`.
- Provider data-retention and training settings configured to the most restrictive option offered.

How step 4.1a builds this (decided 15 Dec 2026; the Spring AI adapter is step 4.1b, waiting for section 8's answers):

- **One operation.** `AiService.turn(TurnRequest)` makes one call to the model and returns its result. It has no side
  effect in Northstar: it sends nothing, writes nothing and changes no lead. It runs only in the worker, inside the
  action that makes the call (from step 4.4), as the system actor in the lead's tenant; never inline in a request or
  webhook handler. A lead's score is a separate operation, `AiService.score` (step 4.6b, decided 18 Dec 2026,
  `workflow-spec.md` section 11, How step 4.6b scores a lead): one call with the `scoring` prompt and the lead's data,
  answering a score from 0 to 100 and 1 to 5 fixed reason codes, or unusable or failed as a turn is.
- **The request** carries what each call sends: the action's idempotency key, the lead and its stage, the prompt version
  and its instructions, the tools allowed in the stage and, since step 4.3b, the turn's data as one record: today's date,
  the business's name, tone, language, whether to reply in the client's (step 4.5c) and questions, its FAQ entries, the lead's current fields (each value as JSON, as
  `lead_fields` stores it), the required fields, the allowed fields with their formats, and the recent messages (each
  with its message ID, whether the client or the business wrote it, and its time). Instructions and data are separate, so
  a client's message is never part of the instructions (W7).
- **What an adapter sends** (decided 16 Dec 2026, the 4.3 plan): the instructions, exactly as given, as the system
  message; the data, written by `TurnDocument` as a single JSON object, as the one user message; the tools through the
  provider's own tool parameter. A client's message is never a chat message of its own, and an adapter adds no text to
  either. The lead's ID, the stage and the idempotency key are not sent.
- **The turn** is `workflow-spec.md` section 11's structured output: the reply (none, or 1 to 4,096 characters, the
  most a WhatsApp text holds), extracted fields (a lead field's name, `snake_case` or since step 4.2 `requirements.<key>`, a JSON value, a confidence from 0.00 to 1.00 with
  at most two decimals, as `lead_fields.confidence` stores it, and the message it came from), tool calls (a name and a
  JSON object of arguments), and an escalation reason or none. The records check shape only; checking a call against
  the stage's tools, the tenant and permissions is step 4.2's (`workflow-spec.md` section 11, How step 4.2 builds this):
  one refused part makes the whole turn unusable, as output that fails the schema does.
- **Escalation reasons are fixed codes**, never the model's own text (which could repeat a client's details), taken from
  section 11's hand-off column: `low_confidence`, `complaint`, `asked_for_person`, `not_in_faq`, `out_of_catalogue`,
  `no_open_slot`, `negotiation`, `payment_problem`, `refund_question`, `reschedule_or_cancel`, `money_question`,
  `other`.
- **Results.** Answered (the turn, the model's name and the tokens used); unusable (the model answered, but its output
  failed the schema: a fixed code, the model and the tokens; one retry, then Needs Human); or failed, classified as in
  section 1, retryable or permanent only. The LLM key is Northstar's own platform key, so a rejected key is permanent,
  as Resend's is (section 1); a turn never fails as auth or blocked. Usage is counted in input and output tokens, the
  units of `usage_daily`.
- **The AI's messages name the lead.** The caller queues a turn's reply through `WhatsAppMessages.queueForLead`, or
  workflow's `ClientMessages` port from inside the engine, so the message names the lead (`messages.lead_id`, step
  3.5b); never the lead-less `queueText` or `queueTemplate`. `ModuleDependencyTests` fails if `ai`'s main code names
  either, or if a module other than `ai` imports an LLM SDK, or if `tenancy`, `contacts`, `workflow` or `integrations`
  depends on `ai`.
- **Never logged.** The records' `toString` shows no instructions, FAQ, field values, message text, reply or tool
  arguments; only IDs, names, codes and counts.
- **Choosing the provider** (step 4.4b, decided 17 Dec 2026, the 4.4 plan). `NORTHSTAR_AI_PROVIDER` names the adapter
  behind `AiService`, as `NORTHSTAR_EMAIL_PROVIDER` does for email. `none`, the default (unset or blank), is the only
  value until step 4.1b adds a provider: it calls nothing, and answers every turn as a permanent failure,
  `ai_not_configured`, so the lead goes to Needs Human rather than wait for an answer that cannot come; since step 4.6b
  it answers every score the same way, so the `score` step stops for Retry or Skip. Any other value
  stops the app at startup, in every process, naming the setting and not the value. It is not a secret.
- **The caller** (step 4.4c, `workflow-spec.md` section 11, How step 4.4c runs the conversation) is the `ai.turn` action,
  one per client message: it puts the request together and commits, calls `turn` outside any transaction, and uses the
  answer under the engine's locks. A retryable failure is tried again (3 attempts in all, 10 s then 60 s, or the
  provider's Retry-After); an unusable answer only once; a permanent one, `ai_not_configured` included, not at all. A
  turn that fails for good hands the lead to Needs Human with its last error code as the reason.
- **The score** (step 4.6b, `workflow-spec.md` section 11, How step 4.6b scores a lead). `AiService.score(ScoreRequest)`
  sends the `scoring` prompt's instructions as the system message and the score's data, written by `ScoreDocument` as
  one JSON object (`today`, `business` with its `name` only, `known_fields` and `conversation`, each as a turn's), as the
  one user message; no tools. Its caller is the `score_lead` action (`ai.score`), in three parts as a turn's. The
  answer is `Scored` (the score, 0 to 100, and 1 to 5 distinct reason codes from the fixed list, most important first;
  the model and the tokens), unusable or failed, as a turn's. An adapter treats any other score or reason as output that
  fails the schema. A score that fails for good stops the step; nothing hands the lead to Needs Human.
- **Voice notes and images** (step 4.5b, decided 20 Dec 2026, the 4.5 plan; `workflow-spec.md` section 11, How step
  4.5b answers voice notes, images and locations). `com.northstar.ai.MediaUnderstanding` is the interface for both,
  apart from `AiService` as their providers may differ: `transcribe(Audio)` and `describe(Image)`, each with the
  message's ID, the idempotency key `ai.media:<message ID>`, the file's bytes and its type. The answer is `Understood`
  (the text and the model's name) or `Failed`, retryable or permanent, as a turn's. Its only caller is the turn's action,
  outside any transaction. A text is stored at most 10,000 characters long (Unicode code points), a backstop until step
  4.1b sets the caps; a blank one is stored as the reason `no_text`.
- **Until step 4.1b** its only adapter is `none`: it calls nothing and answers every file as the permanent failure
  `media_understanding_not_configured`, so the AI asks the client to type. There is no setting to choose it by yet: step
  4.1b adds one with the first provider. An adapter's own time limit must leave room inside the turn's action, which has
  4 minutes for the files, their texts and the model's answer. `FakeMediaUnderstanding` (test sources, the primary bean
  in every test context) is scripted per message and answers an unscripted file as the `none` adapter does.
- **The fake** (`FakeAiService`, test sources, the primary `AiService` bean in every test context) is deterministic:
  tests script each lead's turns, or an unusable output, in order; failures are scripted per idempotency key with the
  fake-provider kit (5xx, 429 with Retry-After, a client timeout, a hang, a delay, a lost response, a rejected key). An
  unscripted call gets a neutral turn (no reply, nothing extracted, no tool calls, no escalation) and is recorded as
  unscripted, so a test can assert whether, and how, the AI was called. Since step 4.6b tests script each lead's scores
  the same way, apart from its turns; an unscripted score is 60 with the reason `engaged` (Warm by the template's
  thresholds), recorded as unscripted too. It refuses a call outside a tenant scope
  (`MissingTenantContextException`) or not as the system actor.

**PDF service (Gotenberg)**

- Internal-only container; reachable from the worker, never from the internet.
- Flow: fill the tenant's Word template with poi-tl → send the .docx to Gotenberg → receive PDF → store in Supabase Storage under `tenant_id/invoices/` → send on WhatsApp.
- Timeout 30 seconds per document; failure → action retry (Edge case W22).

## 7. Secrets, environments and test accounts

Staging and production never share credentials, and staging uses only provider test modes and test numbers.

| Integration | Staging | Production |
| --- | --- | --- |
| WhatsApp | Meta test number on a separate test app | Northstar's live app; each business's own number |
| Razorpay | Test mode keys; test card and UPI flows | Each business's live account |
| Google | Separate OAuth client; test users only | Verified OAuth client |
| Meta CAPI | Test events code in Events Manager | Live dataset per business |
| LLM | None until step 4.1b (`NORTHSTAR_AI_PROVIDER=none`); then a separate API key with a low budget | Production key with per-tenant budgets |
| Email | Sandbox or test domain | Verified sending domain |

**Platform secrets** (Northstar's own app secrets, signing keys, database roles) live in DigitalOcean App Platform encrypted environment variables, never in the repo, each set only on the component that reads it. The one exception is the deploy token (`DIGITALOCEAN_ACCESS_TOKEN`: custom scopes app read/update and registry read/update/delete, 90-day expiry), a GitHub environment secret per environment that only `main` may use. Staging email uses Resend's shared test sender until a staging sub-domain is verified; it delivers only to the Resend account owner (`docs/staging-runbook.md`). **Tenant secrets** (business tokens, refresh tokens, Razorpay keys) live encrypted in `secrets.integration_credentials`, decrypted only inside the worker at call time. Rotation: platform secrets every 90 days or on staff change; tenant tokens refreshed per provider rules.

**WhatsApp webhook secrets** (step 2.2): `NORTHSTAR_WHATSAPP_APP_SECRET` (the Meta app's App Secret, which signs every delivery) and `NORTHSTAR_WHATSAPP_VERIFY_TOKEN` (32+ random characters, for the subscription handshake), each 32 to 512 printable characters, encrypted variables on the api component only. The endpoints are active whenever both are set, whatever `NORTHSTAR_WORKER_ENABLED` says (local development runs one process with the worker on that also serves the API). A process with the worker off (an API container) refuses to start if either is missing, naming the setting, never the value; a process with the worker on and either missing starts and answers 503 `webhooks_not_configured` on the webhook paths. A malformed value refuses startup everywhere.

**Media storage keys** (step 4.5a): `NORTHSTAR_MEDIA_STORE_ACCESS_KEY_ID` and `NORTHSTAR_MEDIA_STORE_SECRET_ACCESS_KEY`, an S3 access key pair made in the Supabase dashboard (Storage → S3 Configuration), encrypted variables on the worker only, with `NORTHSTAR_MEDIA_STORE`, `NORTHSTAR_MEDIA_STORE_ENDPOINT` and `NORTHSTAR_MEDIA_STORE_REGION` as plain ones. The pair reaches every bucket of the project and bypasses Storage's own policies, so it is a platform secret like the database roles' passwords: never on the API or the migrate job, never logged, rotated every 90 days (make a new pair, set it, deploy, then revoke the old one). It is not the `service_role` key, the secret key or the JWT secret, none of which the backend holds. Section 2, Media storage, says how it is used.

**Google OAuth settings** (step 6.2a; section 4): `NORTHSTAR_GOOGLE_PROVIDER` is `none` (the default, blank included:
connecting answers 503 `google_not_configured`) or `google`. With `google`, every process needs
`NORTHSTAR_GOOGLE_CLIENT_ID` (not secret) and `NORTHSTAR_GOOGLE_REDIRECT_URI` (https, or http to `localhost` or a
loopback address for local development; a path and no query, fragment or credentials, exactly as registered in the
Cloud Console), and the worker needs `NORTHSTAR_GOOGLE_CLIENT_SECRET`, an encrypted variable on the worker alone: a
process with the worker off refuses to start when the secret is set, and a worker with `google` refuses to start
without it, each naming the setting, never the value. Google's own addresses are pinned in `application.properties`.

**Tenant credential storage** (decided 19 Nov 2026, step 2.1; built in 2.1b):

- **Who can read them:** only `secrets_user`, a database login whose password is set only on the worker component. Its private pool is created only when `NORTHSTAR_WORKER_ENABLED=true` and is not a Spring bean. No other role can use the `secrets` schema, so the API process can read neither the plaintext nor the ciphertext. The credential store also refuses any tenant context that is not the system actor.
- **Encryption:** AES-256-GCM from the JDK (no new dependency), a fresh random 96-bit nonce from `SecureRandom` per value and a 128-bit tag. `encrypted_secret` is a format byte (`0x01`), the nonce, then ciphertext and tag; `key_id` names the key. The associated data is `credential:v1|tenant_id|credential_id|provider|key_id`, so a value copied to another row, tenant or provider fails authentication.
- **The key:** only in the worker's environment, as DigitalOcean encrypted variables: `NORTHSTAR_CREDENTIAL_KEYS` (comma-separated `keyId:base64` entries, each exactly 32 random bytes) and `NORTHSTAR_CREDENTIAL_ACTIVE_KEY` (the key ID new values use). A missing or malformed key stops the worker at startup with an error naming the setting or key ID, never the value. Keep an offline copy of every key: losing all of them means every business reconnects its integrations.
- **Rotation:** add a new key and make it active; new values and refreshed tokens use it, and older values still decrypt by their `key_id`. Re-encrypt every tenant's rows under the active key, then remove the old key once no row names it.
- **Never in logs, errors or the database:** plaintext is held in a type whose `toString()` is redacted and wiped after use; decryption failures name the credential and key IDs only; the keys are never logged; only ciphertext is ever sent to the database.

## 8. Open questions

- [ ] Razorpay connection model: business API keys, or Razorpay partner authorisation?
- [ ] Who pays WhatsApp message charges: business's own Meta payment method (default assumption) or Northstar?
- [ ] Should leads without a click ID be sent to Meta using hashed phone, given matching is limited?
- [ ] Google Picker for existing sheets, or always create a new Northstar sheet?
- [ ] **Before launch, Google** (listed 21 Dec 2026, the Phase 6 plan; nothing here is needed to build or test):
  - [ ] Who owns the Cloud projects? Staging and production need separate OAuth clients (section 7), each with the
    Calendar API enabled.
  - [ ] The consent screen: app name, support email, homepage and privacy policy, on a domain verified in Google Search
    Console.
  - [ ] Are `calendar.freebusy` and `calendar.app.created` classed as sensitive? The Cloud Console shows it. If so,
    verification also needs a demo video and a written reason for each scope
    ([Google: verification requirements](https://support.google.com/cloud/answer/13464321), checked 21 Dec 2026).
  - [ ] How long verification takes: Google's pages give no time, so submit it early.
  - [ ] How the pilot runs before verification. While the app is in Testing, a refresh token expires after 7 days, so
    everyone reconnects weekly ([Google: OAuth 2.0](https://developers.google.com/identity/protocols/oauth2)), and at
    most 100 test users may connect ([Google: app audience](https://support.google.com/cloud/answer/15549945)); both
    checked 21 Dec 2026.
  - [ ] Whether Sheets' `drive.file` scope goes into the same submission, or is verified again in Phase 7.
  - [ ] A real test account, to confirm what Google answers for an event ID used twice and for a member who grants only
    some of the scopes.
- [ ] **Before any live tenant traffic:** make job reminders reach staff. From step 6.6e a staff reminder is only a
  timeline row until Phase 8's notifications, whose wording needs approving, so a member may miss a job (noted 21 Dec
  2026).
- [ ] Transcription and image understanding (steps 4.5b and 4.1b, decided 20 Dec 2026 to wait for them): the provider
  and model of each and how well transcription handles Hindi and Hinglish, the cost per minute and per image, their
  data-retention and training settings, whether a client's audio and images may leave India (DPDP), the caps on a
  transcript's and a description's length, and the instructions each is sent (approved first, as prompts are)
- [ ] First LLM provider and model, and per-tenant monthly token budget (step 4.1b): also the budget's unit, what a call
  does when the budget is spent, per-tenant rate limits, the provider's data-retention and training settings, the
  timeout for one call, and a Spring AI version that supports Spring Boot 4.1
- [ ] **Before any live tenant traffic:** build `ad_referrals` capture (the first message's `referral` object with its
  `ctwa_clid`, Phase 7). Until then step 2.4b tags every lead `direct`, and the webhook payload holding the referral is
  kept only 30 days (`data-model.md` section 14), so ad attribution missed in that time cannot be recovered (noted 20 Nov
  2026).
- [ ] **Before any live tenant traffic:** a send resumed after a long pause must not fail on its first retryable error.
  The retry window (`workflow-spec.md` section 10, 81.5 minutes for a WhatsApp send) counts from when the action first
  became runnable (created, or approved), so a send that waited longer than that, paused for auth (step 2.6a), for a
  paused template (step 2.8c) or held by the business's kill switch (step 3.8c, `workflow-spec.md` section 13) or the
  platform's (step 3.8d), fails for good at its first retryable error after it resumes. Fix before launch, which
  needs a column for when the action last became runnable and a section 10 change (noted 22 Nov 2026).
- [ ] **Before any live tenant traffic:** tell staff when a lead enters Needs Human. From step 3.5a a lead entering
  Needs Human pauses automation for its conversation and sets the inbox flag (`conversations.needs_human`), but nobody
  is notified: the notification (`workflow-spec.md` section 4, Needs Human's entry actions) waits for Phase 8, as its
  wording needs approving. An escalated lead nobody is told about is a lost customer (noted 2 Dec 2026).
- [ ] **Before any live tenant traffic:** make approval reminders reach staff. From step 3.7d an action waiting for
  review is reminded at 30 minutes (its approver) and 2 hours (the admins) (W35, `workflow-spec.md` sections 8 and 9),
  but a reminder is only an `approval` timeline row and an entry in the list of waiting actions: nobody is notified
  until Phase 8's notifications (WhatsApp to staff, or email), whose wording needs approving. In approval mode a quote
  or payment link nobody approves never goes out (noted 5 Dec 2026).
- [ ] **Before any live tenant traffic:** tell both members when a lead is reassigned (P5). From step 3.9a an admin's
  reassignment moves the lead and its conversation and writes a `reassigned` timeline row (`workflow-spec.md` section
  3), but neither the previous nor the new assignee is notified until Phase 8's notifications, whose wording needs
  approving: a new assignee who is not told may leave the lead unanswered (noted 8 Dec 2026).
- [ ] **Before any live tenant traffic:** make final-failure alerts reach an admin. From step 3.8a an action or an
  engine event that fails for good, and a step that stops without a failed action, is an ERROR log line
  (`action.failed`, `engine.event_failed`, `step.stopped`) and an item on the needs-attention list (`workflow-spec.md`
  section 10), but nobody is notified until Phase 8's notifications, whose wording needs approving. A failed quote
  send or payment link nobody looks for leaves the lead waiting (noted 6 Dec 2026).
- [ ] **Launch blocker to check:** inbound messages without a phone number in `from`. We understand Meta has announced
  WhatsApp usernames, which may mean a message whose sender is not identified by a phone number. Step 2.4b fails such a
  message permanently as `contact_phone_invalid` (P4 assumes every WhatsApp lead has a phone); confirm against Meta's
  current webhook reference before launch and decide how such a contact is stored (noted 20 Nov 2026). Meta's
  business-scoped user ID page says a user who adopts a username may arrive without `wa_id` or `from`, identified by
  a business-scoped user ID (BSUID) in `user_id`, and that sends to a BSUID (`recipient` instead of `to`) have been
  supported since July 2026 ([Meta: business-scoped user IDs](https://developers.facebook.com/documentation/business-messaging/whatsapp/business-scoped-user-ids.md),
  checked 21 Nov 2026). Step 2.6a sends only to a contact's E.164 number in `to`. Still a launch blocker to decide
  (noted 21 Nov 2026).

## Sources

- [Meta: Conversions API for Business Messaging onboarding guide](https://developers.facebook.com/docs/marketing-api/conversions-api/business-messaging)
- [Razorpay: Payment Links webhooks](https://razorpay.com/docs/payments/payment-links/subscribe-to-webhooks.md)
- [Razorpay: all webhook events](https://razorpay.com/docs/webhooks/all)

- [Meta: Graph API webhooks, getting started](https://developers.facebook.com/docs/graph-api/webhooks/getting-started) (verification request, `X-Hub-Signature-256`, batching of up to 1000 updates, deduplication; checked 19 Nov 2026 for step 2.2)
- [Meta: WhatsApp Cloud API, set up webhooks](https://developers.facebook.com/docs/whatsapp/cloud-api/guides/set-up-webhooks) (retries of non-200 deliveries for up to 7 days, payloads up to 3 MB, mTLS rather than IP allowlists)
- [Meta: WhatsApp webhook components](https://developers.facebook.com/docs/whatsapp/cloud-api/webhooks/components) (`entry`, `changes`, `value.metadata.phone_number_id`, `messages[].id`, `statuses[]`, `errors`)

Checked 21 Nov 2026 for steps 2.6a and 2.6b (sending):

- [Meta: WhatsApp Cloud API error codes](https://developers.facebook.com/docs/whatsapp/cloud-api/support/error-codes) (every code, its details and solution; build on `code` and `details`, not subcodes, titles or HTTP status; HTTP statuses given only for the Marketing Messages API)
- [Meta: Graph API changelog](https://developers.facebook.com/docs/graph-api/changelog) (v26.0 released 29 Jul 2026 and v27.0 4 Nov 2026, both "TBD" to expire; v25.0 until 29 Jul 2028) and [Graph API v26.0 changelog](https://developers.facebook.com/docs/graph-api/changelog/version26.0) (no change to messaging; legacy protocol features removed: `pretty`, `debug`, `date_format`, `GET /?ids=`, `If-None-Match`)
- [Meta: send text messages](https://developers.facebook.com/docs/whatsapp/cloud-api/messages/text-messages) (the request body, `to` as `+16505551234`, at most 4,096 characters, the response with `messages[0].id`)
- [Meta: Messages API reference](https://developers.facebook.com/docs/whatsapp/cloud-api/reference/messages) (`Authorization: Bearer`, the response fields, `message_status` values for paced templates)
- [Meta: send messages](https://developers.facebook.com/documentation/business-messaging/whatsapp/messages/send-messages.md) (a success does not mean delivery; outside the 24-hour window only templates)
- [Meta: template fundamentals](https://developers.facebook.com/documentation/business-messaging/whatsapp/templates/overview.md) (send-time body parameters, positional or named with `parameter_name`; named parameters are "unique, single strings, composed of lowercase characters and underscores", with no length limit given, re-checked 22 Nov 2026 for step 2.9a; positional parameters "ordered array index numbers, starting from 1"; only APPROVED templates can be sent)
- [Meta: template pausing](https://developers.facebook.com/documentation/business-messaging/whatsapp/templates/template-pausing.md) (pauses of 3 and 6 hours, then disabled)
- [Meta: throughput](https://developers.facebook.com/docs/whatsapp/throughput) (80 messages a second per number by default, up to 1,000; 130429 when exceeded)
- [Meta: pricing](https://developers.facebook.com/documentation/business-messaging/whatsapp/pricing.md) (templates sent inside an open customer-service window charged per message since 1 Oct 2026)
- [Meta: business-scoped user IDs](https://developers.facebook.com/documentation/business-messaging/whatsapp/business-scoped-user-ids.md) (users with usernames may arrive without a phone number; sends to a BSUID since July 2026)
- No page checked offers an idempotency key for sends.
- [Meta: status webhook reference](https://developers.facebook.com/documentation/business-messaging/whatsapp/webhooks/reference/messages/status) (step 2.7: statuses `sent`, `delivered`, `read`, `failed` and `played`; `timestamp` in Unix time; `errors[]` with `code`, `title`, `message`, `error_data.details` and `href`; "A status is considered read only if it has been delivered", and `delivered` may be skipped when a message is read at once; `pricing` in the sent or the delivered / read webhook; `conversation` omitted from v24.0 outside free entry points) and [WhatsApp webhook components](https://developers.facebook.com/docs/whatsapp/cloud-api/webhooks/components) (up to three status webhooks per message; "Use `statuses.id` to correlate")

Checked 21 and 22 Nov 2026 for step 2.8a (routing by WABA, quality and limits):

- [Meta: messaging limits](https://developers.facebook.com/documentation/business-messaging/whatsapp/messaging-limits) (limits per business portfolio, shared by its numbers; 250, 2,000, 10,000, 100,000 and unlimited; `GET /{phone-number-id}?fields=whatsapp_business_manager_messaging_limit` answering `TIER_250`, shown on v27.0; `messaging_limit_tier` deprecated; `business_capability_update` reports increases)
- [Meta: `business_capability_update` webhook](https://developers.facebook.com/documentation/business-messaging/whatsapp/webhooks/reference/business_capability_update) (`entry.id` the account, `entry.time` when it fired; `max_daily_conversations_per_business` `TIER_250`, `TIER_2K`, `TIER_10K`, `TIER_100K`, `TIER_UNLIMITED`, though its example shows `2000`; `max_daily_conversation_per_phone` deprecated, removal scheduled for February 2026; the phone-number caps)
- [Meta: `phone_number_quality_update` webhook](https://developers.facebook.com/documentation/business-messaging/whatsapp/webhooks/reference/phone_number_quality_update) (events `ONBOARDING` and `THROUGHPUT_UPGRADE` only; `max_daily_conversations_per_business` "the owning business portfolio's messaging limit or throughput level", with `TIER_50`, `TIER_NOT_SET` and `TIER_UNLIMITED` ("the number has higher throughput"); `current_limit` and `old_limit` deprecated February 2026; no quality rating)
- [Meta: `account_update` webhook](https://developers.facebook.com/documentation/business-messaging/whatsapp/webhooks/reference/account_update) (account events and calling quality; no messaging quality or limit)
- [Meta: business phone numbers](https://developers.facebook.com/documentation/business-messaging/whatsapp/business-phone-numbers/phone-numbers) (`quality_rating` examples `GREEN`, `NA`, `UNKNOWN`; `GET /{WABA_ID}/phone_numbers`)
- [Meta: `message_template_status_update` webhook](https://developers.facebook.com/documentation/business-messaging/whatsapp/webhooks/reference/message_template_status_update) and [message templates reference](https://developers.facebook.com/docs/graph-api/reference/whats-app-business-account/message_templates/) (for step 2.8b: `entry.id` the account; the events and statuses; errors 80008, 100, 200 and 190 for the template list)

Checked 20 Dec 2026 for step 4.5a (media):

- [Meta: media](https://developers.facebook.com/documentation/business-messaging/whatsapp/business-phone-numbers/media) (`GET /<API_VERSION>/<MEDIA_ID>`, the optional `phone_number_id` that must match the number the media came to; the answer's `url`, `mime_type`, `sha256`, `file_size` and `id`; URLs expire after 5 minutes; a download needs the token, and a failed one is a 404, after which a new URL is asked for; a media ID received by webhook can be downloaded for 7 days; the supported types and sizes: audio 16 MB, images 5 MB, documents 100 MB; Opus only for `audio/ogg`. The page names no download host)
- [Supabase: S3 authentication](https://supabase.com/docs/guides/storage/s3/authentication) (S3 access keys give full access to every bucket and bypass Storage's policies; keep them on the server)
- [Supabase: pricing](https://supabase.com/pricing) (Pro: 100 GB of file storage, then $0.021 per GB a month; 250 GB of egress, then $0.09 per GB)

Checked 22 Nov 2026 for step 2.8b (template status from Meta):

- [Meta: `message_template_status_update` webhook](https://developers.facebook.com/documentation/business-messaging/whatsapp/webhooks/reference/message_template_status_update) (`entry.id` the account, `entry.time` when it fired; `message_template_id` an integer; the 14 events; the 8 reasons, `null` when scheduled for deletion; `REINSTATED` "no longer flagged or disabled and can be sent in template messages again"; `other_info.title` `UNPAUSE` but no unpause event; its triggers list only some of the events)
- [Meta: `template_category_update` webhook](https://developers.facebook.com/documentation/business-messaging/whatsapp/webhooks/reference/template_category_update) (a notice with `correct_category`, `new_category` as the current category, and `category_update_timestamp` 24 hours ahead; an applied change with `previous_category` and `new_category`)
- [Meta: template management](https://developers.facebook.com/documentation/business-messaging/whatsapp/templates/template-management) (`GET /{WABA_ID}/message_templates` with `fields` and `limit`; `paging.cursors.before` and `after`, and `next`; components `HEADER`, `BODY` with `text`, `FOOTER`, `BUTTONS`; `parameter_format` `NAMED` or `POSITIONAL`; IDs shown as strings; `PENDING_DELETION` kept for 30 days)
- [Meta: message templates reference](https://developers.facebook.com/docs/graph-api/reference/whats-app-business-account/message_templates/) (the statuses `APPROVED`, `IN_APPEAL`, `PENDING`, `REJECTED`, `PENDING_DELETION`, `DELETED`, `DISABLED`, `PAUSED`, `LIMIT_EXCEEDED`, `ARCHIVED`; errors 80008, 100, 200 and 190)

Google API details are from general platform knowledge; confirm endpoints, scopes and quotas against current provider docs during build.
