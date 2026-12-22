# Northstar Workflow Spec

Oct 22, 2026 · @Abhishek

## 1. Purpose and principles

This spec defines how Northstar's workflow engine moves a lead from first message to closed, so it can be built and tested exactly; it is the reference for Phase 3 (workflow engine) and every phase that adds actions to it. The product context is in the Northstar Build Document.

**Engine principles**

1. **One engine, configured per business.** Industries differ by configuration (stages, steps, rules), never by code forks.
2. **Deterministic core, AI at the edges.** The engine decides transitions from events, rules and stage config. The AI proposes; the engine validates and executes.
3. **Every side effect is an action.** Sending a message, creating a payment link, issuing an invoice, writing a calendar event: each is a logged, idempotent, retryable action with a status.
4. **Nothing stops silently.** A failed action retries, then surfaces to a human.
5. **Humans can always step in.** Staff can pause automation, take over a conversation, or move a lead manually; manual moves are logged.
6. **Versioned configuration.** A lead runs on the workflow version it started with.
7. **Money and commitments are guarded.** Payment status comes only from Razorpay; quotes, bookings, invoices and refunds follow approval rules.

## 2. Core concepts

A business's workflow is a versioned set of stages; events move leads between stages, and each stage runs actions through typed steps.

| Concept | Definition | Stored in |
| --- | --- | --- |
| Workflow | A business's lead process, built from a template | `workflows` |
| Workflow version | An immutable published snapshot of the workflow config | `workflow_versions` |
| Stage | A named state a lead is in (e.g. Quoted). Has required fields, entry actions, timers, allowed exits, approval flag | Version config |
| Side stage | A state outside the main path: Needs Human, Negotiating, Junk, Lost, Cancelled | Version config |
| Step type | A reusable capability with parameters (qualify, quote, advance payment, schedule…) attached to a stage | Engine code + config |
| Event | Something that happened: message received, payment captured, timer fired, staff action | `events` (append-only) |
| Trigger | An event, optionally with a condition, that causes a transition or action | Version config |
| Condition | A rule over lead fields that gates a transition or switches a step on/off | Version config |
| Transition | A move from one stage to another, with a guard and a reason | `timeline_events` |
| Timer | A scheduled event (follow-up, reminder, link expiry, slot-hold release) | Job queue |
| Action | One side effect with status, attempts and idempotency key | `actions` |
| Approval | A staff decision required before an action executes (approval mode) | `actions` (status Needs Review) |

**Runtime loop:** event arrives → engine loads lead + its workflow version → evaluates triggers for the current stage → if a transition is allowed, moves the stage and records it → runs entry actions of the new stage → schedules timers. Every step of the loop is written to the lead's timeline. How the engine processes events (once, in order per lead, with an outcome on each) is section 6's, from step 3.4.

**Stage entries** (step 3.5a, decided 2 Dec 2026). Each time a lead enters a stage it gets a new stage entry, `leads.stage_entry_id`: the ID of the `stage_changed` timeline row of the move (or the creation) that started it. Everything the stage does for that entry hangs off it: its steps' runs and actions (section 5) and their idempotency keys (section 10). A hand back is the one move that starts no entry: it restores the entry the lead left for Needs Human (`leads.previous_stage_entry_id`), so the stage's steps do not run again and its run goes on where it stopped. A lead that entered its stage before step 3.5a has no stage entry, and nothing runs for that entry.

## 3. Lead states and allowed transitions

The Reelrr default has ten main stages and five side stages; any transition not listed here is rejected by the engine unless an admin forces it manually, which is logged with a reason.

&#91;embedded content: lead state machine · 10 stages, 5 side stages\]

Dashed paths are side transitions; Needs Human can be entered from any open stage, shown here from Qualifying only. The table below is the full list the engine enforces.

| From | To | Trigger | Guard |
| --- | --- | --- | --- |
| — | New | First inbound message from an unknown phone | Phone not already an open lead in this workspace |
| New | Qualifying | Lead created | AI enabled for workspace and conversation |
| Qualifying | Scored | All required qualifying fields captured | Required fields valid |
| Qualifying | Needs Human | AI low confidence, complaint, or explicit request for a person | — |
| Scored | Junk | Filter rule failed | — |
| Scored | Quoted | Quote sent | Score band not Junk; availability found for requested slot |
| Scored | Needs Human | No open slot for requested date | — |
| Quoted | Negotiating | Client taps Request Changes or asks for a discount | — |
| Negotiating | Quoted | Staff sends revised quote version | Discount within limit or admin approved |
| Quoted | Payment pending | Client taps Accept | Accepted version is the latest sent version |
| Payment pending | Booked | Razorpay `payment.captured` / link paid webhook | Amount ≥ required advance; slot still held or re-confirmed |
| Payment pending | Quoted | Payment link expired | Slot released; fresh link offered |
| Booked | Scheduled | Staff assigned and calendar events created | Assigned staff free at slot |
| Scheduled | In progress | Job start time reached or staff marks started | — |
| In progress | Balance pending | Staff marks done | Amount due > 0 |
| In progress | Completed | Staff marks done | Amount due = 0 |
| Balance pending | Completed | Balance payment captured | Amount due = 0 |
| Any open stage | Lost | Client declines, or no reply after final follow-up | Not Booked or later |
| Booked / Scheduled | Cancelled | Client or admin cancels | Refund flow started per policy |
| Any open stage | Needs Human | Staff takeover, AI escalation, failed action needing review, a member rejecting a waiting action (step 3.7b, section 9) | — |
| Needs Human | Previous stage | Staff hands back to automation | — |
| Lost / Junk / Cancelled | Qualifying | Same contact messages again | New lead record linked to contact; it starts in New and the engine moves it (step 3.10, below) |

**Rules**

- A lead is in exactly one stage at a time.
- Every transition writes a timeline entry: from, to, trigger, actor (AI / system / staff id), timestamp.
- Opt-out does not change stage; it blocks all outbound automation for the contact.

How step 3.3 builds the state machine (decided 28 Nov 2026, the 3.3 plan). A lead always runs on its own workflow version (W36): every rule below reads that version's config, never the current one.

| Move | From → To | The engine (system actor) | A member (an admin, or the staff member the lead is assigned to) |
| --- | --- | --- | --- |
| Exit | the lead's stage → an exit's `to` | Only for the event the exit's `on` names, and only when its `if` is true (section 6) | Any exit of the stage whose `if` is true or that has none (else `exit_condition_not_met`, step 3.4b), except one on `payment.captured`, `payment.failed`, `payment.link_expired` or `refund.processed`, which only a verified event moves (`transition_engine_only`) |
| Filter rule | the stage whose step is `score` → `junk` | Only, naming a filter rule of the version whose `then` is `junk` | — |
| Needs Human | any open stage → `needs_human` | Yes; a lead already there is left as it is | Yes |
| Hand back | `needs_human` → the stage it was entered from | Yes; a lead not in Needs Human is left as it is | Yes |
| Lost | any open stage → `lost` | Yes, with a fixed reason | Yes |
| Restore | `junk` → `qualifying` (section 4), when the version declares `qualifying` | — | Yes |
| Returning | `new` → `qualifying`, a returning contact's lead (step 3.10, W2), when the version declares `qualifying` | Only, on the client's message, at most once (below) | — |
| Forced | any stage → any other stage of the version | — | Admins only, always with a reason; audited (`lead.stage_forced`) |

- **Open and closing stages.** `junk`, `lost`, `completed` and `cancelled` close a lead; every other stage is open. Entering a closing stage from an open one sets `closed_at`, so the contact is free for a new lead (W2); leaving one for an open stage clears it, and is refused (409 `contact_has_open_lead`) while the contact has another open lead (one open lead per contact). A move from one closing stage to another keeps `closed_at`.
- **Not yet.** "Not Booked or later" (Lost) and "Booked / Scheduled" (Cancelled) name stages format v1 cannot identify, so until step 3.5 defines them a lead may move to Lost from any open stage, and to Cancelled only along an exit its version declares or by an admin's forced move.
- **The engine's exit** (step 3.4): on an event, the first exit of the lead's stage, in list order, whose `on` is the event and whose `if` is true (section 6); it stops at the first whose `if` is unknown.
- **Exit conditions** (`if`, section 7) are evaluated since step 3.4b, for the engine and for members' moves alike, on the lead as the move read it, so P7's check of its version covers the fields the condition read. A member follows an exit only when its `if` is true: of several exits to the same stage, one whose `if` is true or that has none is enough, and an unknown `if` counts as not met. Otherwise the move is refused (409 `exit_condition_not_met`), unless an admin forces it (audited). An exit only a verified event moves stays `transition_engine_only` whatever its `if`.
- **Needs Human** remembers the stage it was entered from (`leads.previous_stage`, set exactly while the lead is in it), so a hand back returns to exactly that stage. From Needs Human a member hands back, moves to Lost or follows an exit the version gives Needs Human itself; anything else is two moves (hand back, then an exit) or an admin's forced move.
- **Entering and leaving Needs Human** (step 3.5a, decided 2 Dec 2026). Entering it, however the lead gets there, sets its conversation's inbox flag (`conversations.needs_human`) and pauses automation for the conversation (`automation_paused`). Leaving it, however the lead leaves, clears the flag and resumes automation, unless a member has taken the conversation over (section 13), whose take over keeps it paused until the conversation is handed back. A lead with no conversation (entered by hand, before the client writes) has nothing to flag or pause, and nothing fails. Notifying the assigned member or an admin waits for Phase 8 (`integration-specs.md` section 8: a launch blocker). These run when the engine processes the move: at once for its own moves, and from the `staff.action` event for a member's. From step 4.7 the AI's hand-over also sends the client one holding message, queued just before the conversation is paused, and leaving Needs Human withdraws one not yet sent (section 11, How step 4.7 sends the holding message).
- **Entering Junk, Lost or Cancelled** (step 3.5a) cancels the lead's actions that would still message the client (pending, waiting for review, or paused, with the client as recipient) with the fixed reason `lead_closed`; a cancelled send fails its message as every cancelled send does (section 13). Actions that message nobody (internal work) are left to finish. Entering Completed cancels nothing (corrected in step 3.6a: 3.5a's code had treated every closing stage alike). Since step 3.9b entering Junk, Lost or Cancelled also cancels the lead's open tasks (`lead_closed`, each with a `task` timeline row `cancelled`, the system as actor); entering Completed leaves them open.
- **Returning contacts** (step 3.10, W2, decided 9 Dec 2026, the 3.10 plan). A new lead is returning when the contact's earlier lead that closed most recently, deleted leads aside, is in Lost, Junk or Cancelled. An earlier lead in Completed makes the contact a repeat customer instead (`is_repeat_customer`, section 7), and the new lead follows New's own exits. The database marks a returning lead as it is inserted, whoever inserts it (the inbound job, or a member's manual entry): `leads.returning_from_lead_id` names the earlier lead (`data-model.md` section 6), set by a trigger that reads the contact's leads whatever the inserting member may see; nothing of the app's writes or changes it, and it never appears in an API response or a log line. The creation's `stage_changed` row adds `returning: true`. Every lead still starts in New (decided 20 Nov 2026). When the engine processes a client's message (`message.received`) for a returning lead that has never left New since it was created, whose origin is not `manual` and whose version declares `qualifying`, it moves the lead New → Qualifying (kind `returning`, the system as actor, the message's event as trigger, no reason) before New's exits and steps: New's steps never start, and Qualifying's start at once, as after any move. It happens at most once, and never after the lead has left New for any reason, even if it came back (a take over's Needs Human and its hand back included): its New's exits decide then. A version without `qualifying` leaves the lead to New's exits too. While automation is paused for the conversation the message is `automation_paused` like any other event and nothing moves. A manual lead for a returning contact is marked the same way and shows its earlier lead, but never makes this move: the client has not written yet, and when they do New's own exits decide (decided 9 Dec 2026). The earlier leads stay as they are; the new one lists them (`earlierLeads`, below).
- **Every stage must be declared** in the lead's version, the target of a forced move included (else 422 `stage_unknown`); a lead whose own stage is not declared moves only by force.
- **Every change** moves `stage`, `stage_entered_at` and the lead's `version` (P7) in one update that checks the version, and writes one `stage_changed` timeline row (actor, from, to, trigger, reason; `data-model.md` section 10). A lead's creation writes the first one (— → New). A member's move also records a `staff.action` event (section 6, action `move_stage`); a forced move also writes an audit entry.
- **Reasons** are fixed codes, never free text (the timeline and the audit log are insert-only, so text in them could not be cleared): `client_request`, `client_declined`, `client_unresponsive`, `price_too_high`, `chose_competitor`, `date_unavailable`, `not_interested`, `handled_offline`, `data_correction`, `duplicate_lead`, `restored`, `handed_back` and `other`. A member's move always has one. An explanation in words belongs in a lead note (step 3.9), which can be cleared. Moving to Lost records the reason as `leads.lost_reason`; Junk from a filter rule records the rule as `leads.junk_rule_id` (section 7). Each is cleared when the lead leaves that stage. Since step 4.6a entering Junk, by any move, also sets the lead's `band` to `junk` in the same update, and leaving Junk clears it; its score and reasons are kept. The database does it on every stage change, whoever moves the lead (trigger `leads_band_follows_stage`, with the check `leads_band_junk_in_junk`, `data-model.md` section 6).
- **Concurrent changes (P7).** A member's move names the lead's version it was made against; any other version is refused as stale, with the lead as it now is. The engine re-reads the lead and checks the move again, at most three times in its transaction, then gives up with a retryable failure.
- **Unknown configs.** A version whose `schema_version` is missing or not one the engine knows (1, and 2 since step 3.4c; the 2.11 dev seed's version 1, from before step 3.1, has none) is never run: the lead stays where it is, a member's move is refused (409 `workflow_version_unsupported`, a forced one too), and it is logged once per version (IDs only). Its leads wait for migration (step 3.11).

The leads API for the state machine (step 3.3b, decided 28 Nov 2026), under `/api/v1`, for admins and staff: an admin reads and moves every lead of the business, a staff member only the leads assigned to them; another member's lead, an unassigned one (for staff), a deleted one and another business's are the same 404 as a missing one (P9, P11). Manual lead entry, `POST /leads`, is step 2.10's and answers with the same lead.

| Method and path | Idempotency-Key | Body | Answer |
| --- | --- | --- | --- |
| `GET /leads/{leadId}` | — | — | 200 the lead |
| `POST /leads/{leadId}/stage` | Required | `{"to", "expectedVersion", "reason", "force"}` | 200 the lead as it is after the move; 409 `stale_lead` (`details.lead`), `transition_not_allowed`, `transition_engine_only`, `exit_condition_not_met`, `stage_unchanged`, `contact_has_open_lead`, `workflow_version_unsupported`; 422 `stage_unknown`, `idempotency_key_reused`; 403 `admin_only` |
| `GET /leads/{leadId}/timeline` | — | — | 200 `{"items", "nextCursor", "stageNames"}`, newest first; `limit` 1–100 (50 by default), `cursor` the previous page's `nextCursor` |
| `GET /leads/{leadId}/score-history` | — | — | 200 `{"items", "nextCursor"}` (step 4.8, section 11), the lead's AI scores newest first; `limit` 1–100 (50 by default), `cursor` the previous page's `nextCursor` |
| `POST /leads/{leadId}/reassign` | Required | `{"membershipId", "reason"}` | 200 the lead as it is after the reassignment (step 3.9a); 403 `admin_only`; 409 `lead_closed`; 422 `assignee_not_active`, `idempotency_key_reused` |
| `POST /leads/{leadId}/delete` | Required | `{"reason"}` | 204 (step 3.9a); 403 `admin_only`; 422 `idempotency_key_reused` |
| `GET /leads/{leadId}/notes` | — | — | 200 `{"items", "nextCursor"}` (step 3.9b), newest first, deleted notes included; `limit` 1–100 (50 by default), `cursor` the previous page's `nextCursor` |
| `POST /leads/{leadId}/notes` | Required | `{"kind", "body"}` | 201 the note, 200 for a repeat (step 3.9b); 422 `idempotency_key_reused` |
| `POST /notes/{noteId}/delete` | Required | — | 204 (step 3.9b); 403 `not_note_author`; 422 `idempotency_key_reused` |
| `POST /leads/{leadId}/tasks` | Required | `{"title", "dueAt", "ownerMembershipId"}` | 201 the task, 200 for a repeat (step 3.9b); 403 `owner_not_allowed`; 409 `lead_closed`; 422 `owner_not_active`, `owner_cannot_see_lead`, `idempotency_key_reused` |
| `POST /tasks/{taskId}/complete` | Required | — | 200 the task (step 3.9b); 403 `not_task_owner`; 409 `task_closed`; 422 `idempotency_key_reused` |
| `POST /tasks/{taskId}/cancel` | Required | — | 200 the task (step 3.9b); 403 `not_task_owner`; 409 `task_closed`; 422 `idempotency_key_reused` |

- **A lead** is `id`, `stage`, `stageName`, `previousStage` (the stage Needs Human was entered from, set only in Needs Human), `previousStageName`, `stageEnteredAt`, `closedAt`, `version`, `origin`, `workflowVersionId`, `assignedMembershipId`, `conversationId`, `createdAt`, `contact` (as step 2.10 answers), `openTimers` (step 3.9a: the lead's timers still scheduled, each `id`, `type`, `attempt`, `dueAt`, `fireAt` and `heldSince`, by fire time, then ID) `openTasks` (step 3.9b: the lead's open tasks, each as below, by due time with tasks that have none last, then creation time, then ID), `returning` (step 3.10: true for a returning contact's lead, section 3), `junkRule` (step 4.6a, W9: the filter rule that sent the lead to Junk, `{"id", "reason"}` with the reason from the lead's own version, null unless the lead is in Junk for a filter rule; the reason is null for a version the engine cannot run), `score`, `band` and `scoreReasons` (step 4.6b: the AI's latest score of the lead, 0 to 100, its band, `hot`, `warm` or `cold`, or `junk` while the lead is in Junk, and its reasons, fixed codes most important first (section 11); null until the lead is scored, apart from the `junk` band; read only by members who see the lead, never sent to the client) and `earlierLeads` (step 3.10, W2: the contact's other leads the caller can see, an admin all and a staff member only those assigned to them, deleted ones aside, newest first by creation time, then ID, at most 20, each `id`, `stage`, `stageName` (from that lead's own version), `createdAt` and `closedAt`; never a lead the caller cannot see, nor its ID). Every field is always present, null when it has no value. Stage names come from the lead's own version (a reserved stage without a `name` shows its default, section 15), since staff cannot read workflow versions; they are null for a version the engine cannot run.
- **A move.** `to` is a stage key; `expectedVersion` the lead's `version` the move was decided on (P7); `reason` one of the reason codes above; `force` (default false) an admin's forced move, audited. The body's shape is checked first (400 `validation_failed`, or `reason_invalid` for an unknown reason), then a staff member's `force` (403 `admin_only`, before the key is looked at), then the key (400 `idempotency_key_required` or `idempotency_key_invalid`), then the lead, so every refusal before the lookup depends only on the request. A stale request is 409 `stale_lead` with `details.lead`: the lead's `id`, `workflowVersionId`, `stage`, `previousStage`, `stageEnteredAt`, `closedAt` and `version` as they now are, so the caller decides again on the latest values.
- **Idempotency-Key** (P21), stored in `request_keys` (operation `lead.move_stage`, `data-model.md` section 3) in the move's transaction, so a refused move keeps no key. A repeat of the same request answers 200 with the lead as it is now and moves nothing again; the same key with another request, or for a lead the caller can no longer see (reassigned since), is 422 `idempotency_key_reused`.
- **Reassigning a lead** (step 3.9a, P5, decided 8 Dec 2026, the 3.9 plan). Admins only (403 `admin_only` for staff, before the key). `membershipId` is an active member of the business, an admin or staff (any other, a deactivated or invited one or another business's alike, is 422 `assignee_not_active`, as manual entry answers); `reason` one of `workload`, `member_unavailable`, `member_left`, `skill_match`, `client_request` and `other` (else 400 `reason_invalid`). Only an open lead (409 `lead_closed`). In one transaction, in section 6's order, the lead and its conversation (when it has one) get the new assignee, the lead's `version` goes up (no expected version: assignment is not decided on the lead's other values, and a move decided on the old version is then 409 `stale_lead`), and the timeline gets a `reassigned` row: data `from` and `to` (membership IDs, `from` null for an unassigned lead) and `reason`, the admin as actor. A take over of the conversation stays in force, its member and time kept, even when they are not the new assignee (step 2.9c), who may hand it back. The checks run in order: the body (400), a staff member (403, before the key), the key, the lead (404, whatever membership the body names, P9), the assignee (422), then an open lead (409). Reassigning to the current assignee changes nothing and writes nothing. Since step 3.9b the previous assignee's open tasks on the lead move to the new assignee in the same transaction, with no timeline row of their own (the `reassigned` row is the record); an admin's tasks stay theirs. Since step 3.9c the unowned tasks the engine opened while the lead had no assignee (below) go to the new assignee in the same way. What follows from the assignment needs nothing more: the previous assignee no longer sees the lead, its conversation, its messages or its contact (their earlier request keys on them answer 422); a send waiting for staff approval is the new assignee's to decide (section 9), and approval reminders go to whoever is assigned when they fire. Telling both members (P5) waits for Phase 8's notifications (`integration-specs.md` section 8, before live traffic); until then the timeline row is the record. Idempotency-Key operation `lead.reassign`, its record the timeline row; a repeat answers with the lead as it is now.
- **Deleting a lead** (step 3.9a, P6, decided 8 Dec 2026). Admins only (403 `admin_only` for staff, before the key); `reason` one of `duplicate_lead`, `test_or_spam`, `entered_by_mistake`, `client_request` and `other` (else 400 `reason_invalid`). A soft delete: `deleted_at` is set and never cleared (no undo in step 3.9), and from then on the lead is the same 404 as a missing one everywhere (its reads, timeline, the approvals and attention lists), the engine records its events as `not_found` and does nothing for it (section 6), and its contact may open a new lead: the client's next message opens one in New, and a member may enter one by hand. In the same transaction, in section 6's order: its open tasks are cancelled as `lead_deleted` (step 3.9b, with no timeline row); its timers still scheduled or fired are cancelled as `lead_deleted`, approval reminders included; its client-facing actions not run yet (pending, waiting for review or paused) are cancelled as `lead_deleted`, their queued messages failed with that code through the closing hook; and a lead in Needs Human leaves its conversation as leaving Needs Human does, the inbox flag cleared and automation resumed unless the conversation is taken over. An audit entry `lead.deleted` (from `active` to `deleted`, with the reason) is the record; no timeline row is written, as the timeline is no longer read. Financial records are untouched (none exist before Phase 5). Clearing a deleted lead's data for retention is step 8.6's. Idempotency-Key operation `lead.delete`, its record the lead; a repeat of the same request answers 204 again, while a new key for a lead already deleted is 404.
- **The database's backstop** (step 3.9a, trigger `leads_admin_only_changes`, SQLSTATE NSL02): through the app's login, a lead's assignee changes only in an admin's transaction, and `deleted_at` is set only in an admin's, once, and never cleared. An operator's own login (`migrator`) is not bound by it, for corrections.
- **Notes** (step 3.9b, decided 8 Dec 2026, the 3.9 plan). A note is free text a member writes on a lead: `kind` is `note`, or `call` for a logged call; `body` is 1 to 4,000 characters and not only white space (else 400 `validation_failed`). An admin writes on any lead of the business and a staff member on their own leads (another's is 404, P11), open or closed alike. A note is `id`, `leadId`, `kind`, `body`, `authorMembershipId`, `createdAt`, `deletedAt` and `deletedByMembershipId`. Deleting a note is its author's or an admin's (a staff member who sees another member's note on their own lead gets 403 `not_note_author`): its text is cleared and the row stays as a tombstone, listed with `body` null; deleting one already deleted changes nothing and answers 204. Writing and deleting each add a `note` timeline row (summary `added` or `deleted`, data `kind`, ref the note, the member as actor) that never holds the text, so clearing a note's text clears it everywhere. The text never appears in a log, the timeline, the audit log or an error. Idempotency-Key operations `note.create` (its record the note; a repeat answers 200 with the note as it is now, or 422 `idempotency_key_reused` when the caller can no longer see it) and `note.delete` (its record the note; a repeat answers 204 again). The database's backstop (trigger `notes_tombstone_only`, SQLSTATE NSN01): through the app's login a note's text is never written again, only cleared, and a deletion is never undone.
- **Tasks** (step 3.9b, decided 8 Dec 2026, the 3.9 plan). A task is a piece of work on a lead for one member: `title` 1 to 200 characters on one line (no control characters; else 400 `validation_failed`); `dueAt` optional (ISO-8601 UTC, shown in the business's timezone; a time already past is accepted); `ownerMembershipId` optional, the caller when left out. A task is `id`, `leadId`, `title`, `ownerMembershipId`, `dueAt`, `status` (`open`, `done` or `cancelled`; there is no `overdue` status, as being overdue is a matter of time, step 3.9c's), `completedAt`, `cancelReason`, `createdByMembershipId` and `createdAt`. A staff member gives a task only to themselves (anyone else is 403 `owner_not_allowed`, before the key). An admin gives one to the lead's assignee or to any active admin: any other membership (deactivated, invited, or another business's) is 422 `owner_not_active`, and an active staff member who is not the lead's assignee, and so cannot see the lead, is 422 `owner_cannot_see_lead`. A lead in Junk, Lost or Cancelled takes no task (409 `lead_closed`), as entering those stages cancels its tasks; a lead in Completed takes new ones, as it keeps its open ones. The checks run in order: the body (400), a staff member naming another owner (403), the key, the lead (404), its stage (409), the owner (422). Completing or cancelling a task is its owner's or an admin's (else 403 `not_task_owner`), and only while it is open (409 `task_closed`); a member's cancel has the reason `member_cancelled`. Each change adds a `task` timeline row (summary `opened`, `done` or `cancelled`; data `owner`, `due_at` on `opened`, and `reason` on `cancelled`; ref the task; the member as actor, or the system when a closing stage cancels it). Open tasks are cancelled by the lead entering Junk, Lost or Cancelled (`lead_closed`, when the engine processes the move, as the client sends are) and by its deletion (`lead_deleted`); entering Completed cancels none. Reassigning the lead moves the previous assignee's open tasks to the new one (above). A task goes with its lead: a deleted lead's tasks are 404, and staff see the tasks of their own leads only (P11). Idempotency-Key operations `task.create`, `task.complete` and `task.cancel`, each recording the task; a repeat answers 200 with the task as it is now, or 422 `idempotency_key_reused` when the caller can no longer see it. The database's backstop (trigger `tasks_status_forward`, SQLSTATE NST01): through the app's login a task's status moves only from `open`, and its owner changes only while it is open and only in an admin's transaction; and a staff member inserts a task only for themselves (`tasks_member_own`). A member's own list of tasks waits for the staff dashboard. Since step 3.9c a task with a due time is escalated once it is overdue (section 8, W30), and the engine opens tasks of its own (below).
- **Tasks the engine opens** (step 3.9c, decided 8 and 9 Dec 2026, the 3.9 plan). The `job` step opens its tasks (section 5), and a follow-up whose `after_last` is `task` opens one at its final firing (section 8): the business's own titles from the lead's version, never words of Northstar's. The system actor opens each in the engine's transaction for the lead (`createdByMembershipId` null), keyed in its tenant (`tasks.source_key`: a job's task `step:<stage entry>:<step index>:task:<n>`, n its place in the step's list from 0; a final firing's `timer:<timer ID>:task`), so opening it again opens nothing (P1). Its owner is the lead's assignee then. On a lead with no assignee it is **unowned** (`ownerMembershipId` null; decided 9 Dec 2026): only a task the system opens may have no owner (the check `tasks_owner_unless_system`; a member's task always names one). An unowned task is the admins' alone: staff never see or change one (`tasks_staff_assigned`); an admin completes or cancels it; reassigning the lead gives its open unowned tasks to the new assignee in the same transaction, with no row of their own, and the database lets a task's owner leave null only for the lead's own assignee, in an admin's transaction (NST01). An unowned task that becomes overdue is listed for the admins on the needs-attention list (`overdue_task`, section 10). Its `opened` row has the system as actor and `owner` null when it is unowned. An engine's task is completed and cancelled as a member's is.
- **The timeline.** Each item is `id`, `type` (`stage_changed` in step 3.3), `actorType`, `actorMembershipId`, `refTable`, `refId`, `summary`, `data` (the stored JSON object: IDs, stage keys, fixed codes, numbers and times, never text) and `occurredAt`, newest first, ties broken by ID. `stageNames` maps every stage key of the lead's version to its name, for showing `data.from` and `data.to`; it is empty for a version the engine cannot run. A cursor pages only the lead it was issued for; any other is 400 `invalid_cursor`.

## 4. Stage-by-stage definitions (Reelrr default)

Each stage lists what must be true on entry, the fields it needs, the actions it runs, its timers and whether staff must approve in approval mode.

A move that happens when an action is done (Scored → Quoted when the quote is sent, section 3) is an exit waiting for that action (`action.succeeded`, section 6), so the action runs in the stage the move leaves: the quote is built and sent from Scored, and Quoted waits for the client (decided 2 Dec 2026, step 3.5a). Since step 3.7a approval is decided per action by the business's mode (section 9), not by the stage: the column below says which of a stage's actions wait in approval mode, and a config's stage `approval` is ignored at run time.

| Stage | Required fields | Entry actions | Timers | Approval (approval mode) |
| --- | --- | --- | --- | --- |
| 1. New | phone, source | Create contact + lead; attach source, campaign, ad, click ID or chat-link code; send greeting (session message) | — | No |
| 2. Qualifying | — (collecting) | AI asks configured questions one or two at a time; extracts fields with confidence | Follow-up if no reply (section 8) | No |
| 3. Scored | service, date, time, location, budget | Run filter rules; AI score 0–100 + reasons; set band; send Meta Lead event if Warm/Hot; then check availability; build quote version from catalogue; render PDF; send with Accept / Request Changes | — | **Yes**: quote send |
| 4. Quoted | service lines, slot | — (the quote went out from Scored: the lead moves to Quoted when it is sent, section 3) | Quote follow-up | No |
| 5. Payment pending | accepted quote version, payment type | Create Razorpay link (advance % or full); hold slot until link expiry; send link; **send Meta pre-final event** | Payment reminder; link expiry; slot-hold release | **Yes**: payment link send |
| 6. Booked | captured payment | Record ledger entry; generate + send GST invoice; auto-assign free staff | — | **Yes**: booking confirmation |
| 7. Scheduled | assigned staff | Create events in platform + business + staff Google Calendars; send confirmation to client and staff | Job reminders (client + staff) | No |
| 8. In progress | — | Notify staff of job start; open job tasks | Overdue-task escalation | No |
| 9. Balance pending | amount due > 0 | Create balance Razorpay link; send | Balance reminders; escalation | **Yes**: balance link send |
| 10. Completed | amount due = 0 | Final invoice; thank-you; review request; Meta Purchase event with value; close lead | Review request (one message, `delay_hours` after the step starts, section 8) | No |

**Side stages**

| Side stage | Entry actions | Exit |
| --- | --- | --- |
| Needs Human | Pause AI for the conversation; notify assigned staff or admin; flag in inbox; on the AI's hand-over, one holding message to the client (step 4.7, section 11) | Staff hands back (to previous stage) or moves lead manually |
| Negotiating | Notify staff with the client's request | Staff sends a revised quote version → Quoted |
| Junk | Stop automation; keep record for review | Staff restores → Qualifying |
| Lost | Stop automation; record reason | New inbound message → new lead |
| Cancelled | Release slot; delete calendar events; notify staff; start refund flow | Terminal; closes the lead like Junk, Lost and Completed, so a later message starts a new lead (step 3.3) |

## 5. Step type catalogue

Step types are the building blocks a business switches on, orders and configures; each is implemented once in the engine and reused by every template.

| Step type | What it does | Key parameters |
| --- | --- | --- |
| `qualify` | AI conversation to collect fields | questions\[\], required\_fields\[\], max\_turns, language, tone |
| `score` | Filter rules + AI score | band\_thresholds {hot, warm}, meta\_lead\_event (on/off); its rules are the config's `filter_rules` (section 7; no `rules` parameter, decided 18 Dec 2026) |
| `call` (discovery / counselling) | Book a call with staff | duration\_min, staff\_skill, calendar\_required, and the scheduling settings below |
| `site_visit` | Book an on-site visit | duration\_min, staff\_skill, location\_required, and the scheduling settings below |
| `quote` | Build and send a quote version | catalogue\_filter, validity\_days, discount\_limit\_pct, approval |
| `payment` | Create and send a Razorpay link | kind (advance / full / balance / fee), advance\_pct, link\_expiry\_hours, approval |
| `invoice` | Generate and send GST invoice | template\_id, on (payment\_captured / manual) |
| `schedule` | Check availability, hold slot, create events | duration\_min, buffer\_min, slot\_hold = link expiry, calendars (business / staff), and the scheduling settings below |
| `assign` | Pick the crew for the job | strategy (least\_busy / round\_robin / skill\_match), required\_skill |
| `job` | Service delivery with tasks | tasks\[\], overdue\_after\_hours |
| `batch_assign` | Put a customer into a batch/cohort (coaching) | batches\[\], capacity |
| `delivery` | Send delivery link/file to client | requires\_approval, link\_field |
| `review_request` | Ask for a review | delay\_hours (default 24), message (step 3.5b); no review\_url (step 3.6c) |
| `close` | Mark complete, send thank-you, Meta Purchase event | send\_purchase\_event (on/off), message (the thank-you, step 3.5b) |

**Rules**

- A step can be switched off without breaking the workflow; the engine skips it and moves to the next enabled step.
- **Several steps per stage** (format v2, step 3.4c, decided 29 Nov 2026; section 15). Format v1 gives a stage at most one step; format v2 gives it an ordered list of at most 10, each step type at most once in a stage, so Quoted runs the availability check and the quote, Booked the invoice and the assignment, and Completed the final invoice, the review request and the close (section 4). A stage's steps run in list order, each after the previous one finishes or is skipped; step 3.5 builds the run.
- `payment` with kind `advance` automatically implies a later `balance` payment step if the advance is below 100%.
- `schedule` and `assign` require Google Calendar connected for at least the business calendar; staff calendars are optional but recommended.

**Scheduling settings** (decided 22 Dec 2026, the 6.1c plan). Every value below belongs to the business, which can change it. A starting value is where a new business begins, editable, and never a recommendation or a value chosen for one client. Each setting lives in one place only. None exists before the step that uses it builds it (`backend-roadmap.md`, Phase 6).

Set on the workflow step (`schedule`, `call` or `site_visit`), as these differ by kind of work. They are part of the workflow version, so a lead keeps the ones it started with.

| Setting | Starting value (editable) |
| --- | --- |
| How long it takes | Required when the workflow is published, with no hidden default. A template starts it at 30 minutes for a call and 60 for a visit; for a job each template has its own (240 minutes in shoot production) |
| Crew: the seats it needs, each with an optional skill | One seat, any skill |
| Buffer kept free before and after | None |
| Shortest notice | 24 hours for a job or a visit, 2 hours for a call |
| How far ahead it can be booked | 90 days |
| Reminder times, for the client and for the crew | Section 8's |

Set once for the whole business, and applied from the next time they are used:

| Setting | Starting value (editable) |
| --- | --- |
| Working hours: for each weekday any number of time ranges, or closed | 09:00–21:00 every day |
| How long a slot is held before a payment link is sent; after that, until the link expires | 24 hours |
| How often a slot may start | Every 30 minutes |
| Alternatives offered when the requested time is not open | The 3 nearest, within 14 days of it |
| When a full crew cannot be found: `whole_crew` or `short_crew` | `whole_crew` |

- **A service's own crew and duration.** Once the catalogue exists (Phase 5), a service may set its own crew and duration, which then replace the step's for that service.
- **`whole_crew`:** a time is offered, held or booked automatically only when every seat can be filled. **`short_crew`:** it is booked with those who are free, at least one person, and each empty seat is flagged for an admin.
- **After booking,** a person who drops out (leave, deactivation) is replaced in their own seat only. With no replacement the booking stays, the seat is flagged and an admin is alerted, whichever setting applies.
- **One booking's crew.** An admin may add, remove or replace people on a single booking without changing any setting. At least one person always stays, and every change is in the history (step 6.7).

**Skills, leave and working hours** (step 6.1b, decided 22 Dec 2026, the 6.1b plan; the points marked † decided while building). Every path is under `/api/v1`. Each write is for admins only (403 `admin_only` for staff, before the key), needs an `Idempotency-Key` (P21: a repeat answers with the record as it is then, the same key with another request is 422 `idempotency_key_reused`), and is audited by ID, never with a skill, a reason or a time. A membership that is not an active member of the business (missing, another business's, invited or deactivated) is the same 404, and so is another business's leave (P9).

- **Skills.** `GET /me/skills` (any member, their own), `GET /members/{membershipId}/skills` (admins) and `PUT /members/{membershipId}/skills` with `{"skills": [...]}`, the whole list as it is to be; each answers `{"membershipId", "skills"}`, ordered ignoring case. A skill is free text, trimmed, 1–50 characters with no control character, kept in the capitals it was typed in and compared ignoring case: two that differ only in capitals are 400 `validation_failed`, and a member has at most 20. Audited as `member.skills_changed` on the membership, only when the list changed.
- **Leave.** `POST /members/{membershipId}/leave` with `{"startsOn", "endsOn", "reason"}` (dates `yyyy-MM-dd` in the business's timezone, both included; the reason optional, 1–200 characters) answers 201 with the leave, 200 on a repeat. It ends today or later in the business's timezone (else 422 `leave_in_past`, P22) and may have started earlier; it ends on or after its start (else 400 `leave_dates_invalid`) and lasts at most 366 days (else 400 `leave_too_long`); it never overlaps another of the member's that is not cancelled (409 `leave_overlaps`, with the other's `leaveId`). `POST /staff-leave/{leaveId}/cancel` cancels it, recording who and when; one already cancelled is answered as it is, and † one that has ended is 409 `leave_ended`, as its history stays as it was. To change a leave's dates, cancel it and add another. Audited as `leave.created` and `leave.cancelled` on the leave.
- **Who reads leave.** `GET /staff-leave` (admins: everyone's, or one member's with `membershipId`) and `GET /me/leave` (any member, their own) list the leave ending on or after `from` (a date in the business's timezone, today when absent), cancelled included, by start date; `{"items": [...]}`, each with its ID, member, dates, reason, who added it and when, and who cancelled it and when. Staff read only their own, reason included, in the database too (`data-model.md` section 12); nobody else's.
- **Working hours.** `GET /business/working-hours` and `PUT /business/working-hours` (admins only: the business's settings are theirs) with `{"days": {"monday": [{"start": "09:00", "end": "13:00"}, {"start": "14:00", "end": "21:00"}], ..., "sunday": []}}`: every day named, each a list of ranges (24-hour `HH:MM`, the end up to `24:00`), an empty list for a closed day. Each range ends after it starts; a day's ranges come in order, neither overlapping nor touching, at most 10 (a technical limit); at least one day is open. A malformed time or a missing day is 400 `validation_failed`; a week that breaks the rest is 400 `working_hours_invalid`. Both answer `{"timezone", "days"}`, the starting value until an admin sets them. Setting what is already in force changes and audits nothing; a change is audited as `business.working_hours_changed` and applies from the next slot search (step 6.4); a booking already made is not moved.

**How steps run** (step 3.5a, decided 2 Dec 2026, the 3.5 plan). Each stage entry (section 2) runs its stage's steps once, in list order (format v1's one `step` is a list of one), each after the previous one finishes or is skipped. Each step's run is a `step_runs` row, and each start, skip, finish and stop is a `step` row on the lead's timeline.

- **When.** The engine runs them inside its transaction for the lead (section 6), after every event it processes for the lead: so a move's new stage starts at once, a member's move from its `staff.action` event, and a waiting step goes on after the event that ends its wait. While automation is paused for the lead's conversation (a take over, or Needs Human, section 3) nothing starts; the steps not started yet run once it resumes, which runs the current stage's remaining steps and replays no event. A lead with no conversation is never paused.
- **Step conditions** (section 7) for the step's type, or `payment.<kind>` for a payment step of that kind, decide first: the step runs when every `enabled_if` is true and every `skip_if` false, is skipped (`condition_false`) when one says otherwise, and waits when one is unknown, checked again each time the steps run.
- **A migrated lead's stage** (step 3.11, section 16): the target stage's steps are recorded as skipped (`migrated`) for the new stage entry and never run, so a migration sends nothing by itself.
- **Not built yet.** Each step type does its work through its executor, built in the step that builds what it needs (`backend-roadmap.md`: step 3.5c names each type's step, and that step carries a note). A type whose executor does not exist yet is skipped (`not_built`), so a lead goes on as it did before steps ran. `close` (step 3.5c), `review_request` (step 3.6c), `job` (step 3.9c), `qualify` (step 4.4c) and `score` (step 4.6a) are built, below; every other type is skipped until its step.
- **Started, finished, stopped.** A started step's executor creates its actions, each with one of the type's action names below, its lead and its stage entry. The step finishes when all of them have succeeded (at once if it created none), and stops when one fails for good or is cancelled (an opt-out, a take over, the lead closing), unless another action replaces it (step 3.5b: W33's template send, below; step 3.7c: an edited send, section 9): the run waits there and no later step starts. A step also stops when its message cannot be queued (below). A step whose send waits for a timer (step 3.6c, the review request below) waits for the timer first, then for its send. A stopped step of the lead's current stage entry is listed as needing attention (section 10, step 3.8a), where a member retries or skips it (step 3.8b): Retry starts it again with a new action in place of the one that failed or was cancelled (or its send, for a step stopped with none), and the step waits for that action, not for a timer that was cancelled; Skip ends it as `skipped` (`staff_skipped`), and the run goes on.
- **Approval** (step 3.7a, section 9): each action the step creates waits for review when its name's row says so in the business's mode, which it records as its mode. A stage's `approval` and the config's `approval_mode` are ignored at run time.

**A step's message to the client** (step 3.5b, decided 2 Dec 2026, the 3.5 plan). A step never writes its own words: what it sends the client is its `message` parameter (format v2, section 15), the business's own text, one of the business's WhatsApp templates with values the business wrote, or both. `close` (its thank-you) and `review_request` take one, as their whole message is the business's (section 12); `quote`, `payment`, `invoice` and `delivery` send what their own phase builds (a quote, a link, a PDF) and define their messages then.

- **Text or template.** The engine chooses when it queues the send, under the lead's locks (section 6), reading the conversation's 24-hour window as the send does (open only while more than 2 minutes are left, on the database's clock; none before the client's first message): inside the window the text, or the template if the message has no text; outside it the template, or the text if it has no template, which then fails as `window_closed_no_template` when it runs and stops the step, visible on Failed Actions. Free text comes first inside the window, as Meta charges for every template sent there since 1 October 2026.
- **The send** is one of the step's actions (`whatsapp.send`, section 10), under the step type's action name (`send_thank_you`, `send_review_request`) and the step's key, to the lead's own conversation. Its message names the lead (`messages.lead_id`), so its delivery statuses reach the engine as the lead's `message.status` events (section 6). Its template's status is read when it runs (W34, section 12), and an opted-out client's send is created cancelled (W32), which stops the step.
- **Nothing queued.** The step stops with the reason as its code, on its timeline: the lead has no conversation (`no_conversation`: a lead entered by hand before the client writes, as Northstar does not open a conversation itself yet); the step has no `message` (`message_missing`); the business has no template of that name and language, or Meta deleted it (`message_template_unknown`); the values do not match the template's variables (`template_values_mismatch`) or are too large (`template_values_too_large`, 8 KB). Automation paused queues nothing either (`automation_paused`), though no step starts then.
- **Outside the window after all (W33).** When a text send fails as `window_closed_no_template` because the window closed before it ran (it waited for approval, a retry or a reconnect) and the step's message also names a template, the engine queues that template as a new send for the same lead and step, with the key `<the failed send's key>:template`, recording which send it replaces (`actions.replaces_action_id`). It does so when it next runs the lead's steps, at once on the failed send's `action.failed` (section 6), or after a pause ends. The step then waits for the template send in place of the failed one; it waits for review first when the replaced send's action name does (section 9, step 3.7a). The failed text send stays failed, with its message and its alert (section 10): a text send never turns into a template send (section 12). A message with no template stops the step.

**The close step** (step 3.5c, decided 2 Dec 2026, the 3.5 plan), the first executor built. `close` runs in Completed (sections 4 and 14).

- **The thank-you.** When the step has a `message`, its executor queues it as above, under `send_thank_you`; the step finishes once that send succeeds and stops if it fails, or if it could not be queued (for example `no_conversation`). With no `message` it creates nothing and finishes at once: the thank-you is the business's own words, and Northstar writes none.
- **Marking the lead complete** is entering Completed, which closes the lead (section 3). The step itself moves nothing, so a `close` step in another stage sends its thank-you and closes nothing.
- **The Purchase event** (section 4) waits for Meta's Conversions API (`backend-roadmap.md` step 7.3), which adds it as the step's `send_purchase_event` action. Until then `send_purchase_event` on does nothing, and the step finishes once its thank-you is sent.

**The review request** (step 3.6c, decided 3 Dec 2026, the 3.6 plan). `review_request` asks the client for a review with one message, the step's own `message`, sent once: no reminder and no repeat (section 8).

- **When.** Its send waits for a timer (`review_request`, section 8): due `delay_hours` hours (default 24) after the step starts, counted from the received time of the event the engine was processing when it started, and moved past the business's quiet hours (P22). The timer's key is the step's key, `step:<stage entry>:<step index>:send_review_request`, so it is scheduled once (P1). When it fires, and the lead is still in that stage entry, the engine queues the message as above, under `send_review_request` and the step's key, text or template chosen by the window then; W33's template send follows a text the window refused, as for any step's send. The send never waits for review (section 9: `send_review_request` has no approval).
- **Waiting.** The step waits while its timer is scheduled or fired, then for its send: it finishes once the send succeeds and stops if it fails or is cancelled. It stops as `timer_cancelled` when its timer is cancelled (an opt-out, a take over, or the timer firing while automation is paused; a stage change ends the entry instead), and with the reason when the send cannot be queued when the timer fires (`no_conversation` and the others above). A client's message does not cancel it. A later step in the same stage waits for it, so a stage that should thank the client at once lists `close` before `review_request`.
- **No message.** With no `message` it schedules nothing and finishes at once, as `close` does: the request is the business's own words, and Northstar writes none.
- **No review link** (decided 3 Dec 2026). `review_url` is not a parameter: a link to the business's review page, if it wants one, is part of its own message.

**The job step** (step 3.9c, decided 8 Dec 2026, the 3.9 plan; W30). `job` opens its `tasks` (format v2 params, section 15) on the lead: each with the business's own title and, when it has `due_after_hours`, a due time that many hours after the step starts (the received time of the event the engine was processing, as the review request's delay counts). It opens them in the engine's transaction for the lead, as the system actor, and finishes at once: a task is a row of Northstar's own, not an external call, so the step creates no action and `open_tasks` is no longer an action name (an exit naming it is `action_unknown`, section 15). Each task is the lead's assignee's, or unowned on a lead with none (section 3). A task with a due time is escalated once overdue, `overdue_after_hours` after its due time (4 when absent; section 8). Running the step again opens nothing more (P1). A `job` step with no `tasks` (every one in format v1) opens none and finishes at once. Completing the tasks moves nothing: a member moves the lead on, as before.

**Action names.** The actions each step type creates, by name; an exit waits for one with `action` (section 15). The names are fixed; each executor uses its own.

| Step type | Actions |
| --- | --- |
| `qualify` | — (its conversation runs as `ai.turn` actions, which are not a step's: below) |
| `score` | `score_lead` (step 4.6b), `send_lead_event` (step 7.3) |
| `call` | `book_call` |
| `site_visit` | `book_visit` |
| `quote` | `send_quote` |
| `payment` | `send_payment_link` |
| `invoice` | `send_invoice` |
| `schedule` | `hold_slot`, `create_events` |
| `assign` | `assign_staff` |
| `job` | — (its tasks are rows the engine writes, step 3.9c) |
| `batch_assign` | — (named when its step is designed: batches have no table yet) |
| `delivery` | `send_delivery` |
| `review_request` | `send_review_request` |
| `close` | `send_thank_you`, `send_purchase_event` |

**The AI's turns** (named in step 4.4a, decided 17 Dec 2026, the 4.4 plan; run from step 4.4c). Each turn of the AI's conversation, its one model call included, is an action of type `ai.turn` (section 10) on the lead. It belongs to no step: it has no action name an exit could wait for and no step index, because a step runs once per stage entry while a conversation takes a turn for each client message. So a turn that fails never stops the stage's steps; it hands the lead to Needs Human instead (section 11). It is automated (`ActionHandler.automated`) and never waits for review (section 9).

**The `score` step** (step 4.6, decided 18 Dec 2026, the 4.6 plan; W9). `score` runs in Scored (sections 4 and 14): the business's filter rules first, then the AI's score on a lead that passes.

- **Filter rules** (step 4.6a). When the step starts, after its own step conditions (a `score` step they skip runs no filter rule either), the engine evaluates the version's `filter_rules` in list order on the lead as it locked it (section 7's evaluation). The first whose `if` is true ends the step as finished, and the engine then moves the lead to Junk for that rule (section 3: the system as actor, the event being processed as trigger, the rule as `leads.junk_rule_id` and as the move's `rule_id`), with Junk's effects (section 3: the client's sends and the open tasks cancelled). The rule's `reason` is the business's own text, so it is kept only in the version: the leads API reads it from the lead's own version by the rule's ID (`junkRule`). A rule whose `if` is unknown (format v2's `amount_due`, until Phase 5) stops the evaluation and the step waits, checked again each time the steps run, as for step conditions. No rule true, or none at all: the score.
- **A restored lead** (decided 18 Dec 2026). Once a member has moved a lead out of Junk (Restore, or an admin's forced move), no filter rule runs on that lead again: a person has judged it. It is still scored.
- **The score** (step 4.6b): the step's `score_lead` action (`ai.score`, section 11), created once per stage entry with the step's band thresholds (hot 75 and warm 50 when it sets none), which the step waits for: it finishes when the score succeeds, whether the score was used or dropped (a lead that left the entry meanwhile), and stops when it fails for good, for Retry or Skip (section 10; a Skip leaves the lead unscored). Its `send_lead_event` (the Meta Lead event when `meta_lead_event` is on and the band is Warm or Hot, section 4) waits for step 7.3: until then `meta_lead_event` on does nothing.
- **Running again.** Each entry into Scored runs the step again (section 5): a lead restored from Junk and qualified again is scored again, with no filter rule.

**The `qualify` step** (step 4.4c, decided 17 Dec 2026, the 4.4 plan) opens the AI's conversation in its stage and finishes at once: it creates no action and sends nothing itself. From then on, each text or button reply the client sends while the lead is in that stage entry starts a turn (section 6, The AI's turns; section 11, How step 4.4c runs the conversation), and since step 4.5b so do a location pin, a voice note and an image (section 11, How step 4.5b answers voice notes, images and locations). Only a stage with a `qualify` step of its own has turns, so in the default template the AI talks in Qualifying, and not in New (whose client message moves the lead on at once) or Scored (whose step is `score`). The step is what turns the AI on: there is no other "AI enabled" setting, and the existing switches (a take over, Needs Human, an opt-out, the business's and the platform's pause) stop it.

## 6. Events and triggers

Every input to the engine is a normalised event with a unique ID; the same event processed twice must have no extra effect.

| Event | Source | Dedupe key |
| --- | --- | --- |
| `message.received` | WhatsApp webhook | WhatsApp message ID |
| `message.media` (step 4.5b: a client's voice note's or image's download has ended, `stored` or `failed`) | Media download action | message ID (`message.media:<message ID>`) |
| `message.status` (sent, delivered, read, failed; on the message's lead since step 3.5b) | WhatsApp webhook | message ID + status (`message.status:<wamid>:<status>`, step 2.7) |
| `button.clicked` (Accept, Request Changes, confirm, reschedule) | WhatsApp interactive reply | message ID |
| `optout.received` (STOP and configured keywords) | WhatsApp message | message ID |
| `ai.fields_extracted` (step 4.4a) | AI worker | lead ID + turn (`ai.fields_extracted:<lead ID>:<the turn's action ID>`) |
| `ai.escalation` (step 4.4a) | AI worker | lead ID + turn (`ai.escalation:<lead ID>:<the turn's action ID>`) |
| `payment.captured` | Razorpay webhook | Razorpay payment ID |
| `payment.link_expired` | Razorpay webhook or timer | link ID |
| `payment.failed` | Razorpay webhook | payment ID |
| `refund.processed` | Razorpay webhook | refund ID |
| `timer.fired` (follow-up, reminder, expiry, hold release) | Job queue | timer ID (`timer.fired:<timer ID>`, step 3.6a) |
| `staff.action` (approve, reject, mark started, mark done, take over, hand back, move stage, reassign, cancel) | Dashboard / WhatsApp | request ID; for take over and hand back (step 2.9c) `staff.action:<action>:<conversation ID>:<take over time in microseconds>` (action `take_over` or `hand_back`), unique for each take over and the hand back that ends it, as a client can choose its own request ID; for a member's stage move (step 3.3) `staff.action:move_stage:<lead ID>:<the lead's version after the move>`, unique for each move; for a rejection that moved the lead (step 3.7b) `staff.action:reject:<action ID>`, as an action is decided once; for a Retry or Skip of a stopped step (step 3.8b) `staff.action:<retry_step or skip_step>:<the event's own ID>`, as each is its member's own request (its `Idempotency-Key` makes a repeat answer with the first) |
| `calendar.changed` | Google Calendar sync | event ID + updated time |
| `sheet.edited` (opted-in fields only) | Sheets poll | row ID + version |
| `integration.disconnected` | Any connector | provider + tenant + time |
| `lead.created` (step 3.4a: a lead a member enters by hand, step 2.10) | Dashboard | `lead.created:<lead ID>` |
| `action.succeeded` (step 3.5a: a step's action succeeded) | Action executor | `action.succeeded:<action ID>` |
| `action.failed` (step 3.5a: a step's action failed for good) | Action executor | `action.failed:<action ID>` |

**Trigger format:** `on: <event>` + optional `if: <condition>` + `do: transition | action[]`. Triggers are evaluated only for the lead's current stage plus global triggers (opt-out, takeover, cancellation).

**Event fields** (format v2, step 3.4c, decided 29 Nov 2026). An exit's `if` may read `event.<field>` (section 7) for the fields its own `on` event carries, below, so exits on one event can tell its kinds apart: Accept from Request Changes, staff marking a job started from marking it done. Each value is a fixed code from the field's list, read from the event's payload member of the same name; an event without the member, or with a value that is not a code, has the field missing. The events that do not exist yet (`button.clicked`, `timer.fired`, and the staff actions other than take over, hand back and move stage) record these members when their steps build them. `take_over`, `hand_back` and `move_stage` are global triggers that never reach an exit, and a `message.received` with `lead` `none` has no lead, so none of them is a value here. `approve` and `reject` stay in the list but never match an exit (step 3.7b, section 9): an approval records no event, and a rejection's is a member's move already made.

| Event | Field | Values |
| --- | --- | --- |
| `button.clicked` | `button` | `accept`, `request_changes`, `confirm`, `reschedule` |
| `staff.action` | `action` | `approve`, `reject`, `mark_started`, `mark_done`, `reassign`, `cancel` |
| `timer.fired` | `timer` | `follow_up`, `review_request` (step 3.6c; section 8's other timers join with their steps) |
| `message.received` | `message_type` | `text`, `interactive`, `image`, `document`, `audio`, `location`, `unsupported` (step 2.4b) |
| `message.received` | `lead` | `opened` (the message created the lead), `joined` (it joined the open one) |

`mark_started` is section 3's "staff marks started" (Scheduled → In progress), added to the list above in step 3.4c.

How the engine processes events (decided 29 Nov 2026, the 3.4 plan; step 3.4a builds the processor, 3.4b conditions, 3.4c format v2):

- **Once, in order per lead.** Every event recorded queues the engine's job for its lead once the recording transaction commits. The job takes a transaction advisory lock for the lead, which nothing else takes, so a lead's events are processed one at a time, oldest first (`received_at`, then ID), each in its own transaction. "Received order" is the order among events already stored: an event committed after one stamped later is processed when the engine sees it, never skipped. An event is processed once (P1): its `outcome` (a fixed code, below) and `processed_at` are set in the transaction that does its work, and the engine never processes it again. An event with no lead is closed as `no_lead`.
- **Global triggers come first,** whatever the lead's stage. A take over (`staff.action` with action `take_over`, step 2.9c) moves the lead to Needs Human, and a hand back (`hand_back`) back to the stage it came from (section 3), each with the member who did it as the timeline row's actor; a lead already in Needs Human is left as it is, so its hand back returns it to the stage it was in before. A member's stage move (`move_stage`, step 3.3), and a rejection that moved the lead to Needs Human (`reject`, step 3.7b), is a move already made and is never made again (`member_move`). A member's Retry or Skip of a stopped step (`retry_step`, `skip_step`, step 3.8b, section 10) is already done too: it moves nothing and follows no exit (`member_step`), and the lead's steps then run as after any event, so a skipped step's run goes on. An opt-out (`optout.received`) never changes stage (section 3; `opted_out`). Since step 4.4a the AI's hand-over (`ai.escalation`) is one too (below). Cancellation joins with its staff action (step 3.5).
- **Automation paused.** While the lead's conversation is taken over (`conversations.automation_paused`, section 13), every other event is recorded as `automation_paused`: the engine moves nothing and starts nothing for it, and nothing is replayed when the conversation is handed back. Members' own moves still work (section 3).
- **Exits.** Otherwise the engine reads the current stage's exits in list order, and the first whose `on` is the event and whose `if` is true wins (decided in step 3.1); it moves through the state machine (section 3), which checks the move against the lead's own version (W36). Its `if` is evaluated on the lead as the engine read it and on the event's fields (section 7, since step 3.4b; event fields and `amount_due` since step 3.4c): an exit whose `if` is false is passed over, and the engine stops at the first exit whose `if` is unknown (`condition_unknown`, no move), so a later exit never wins past a value the engine cannot know. Then come the side stages' effects (section 3) and the stage's steps (section 5, since step 3.5a).
- **Step actions** (step 3.5a). When a step's action succeeds, or fails for good, `action.succeeded` or `action.failed` is recorded on its lead in the same transaction, with the action, its name, its step's index and its stage entry. One for an earlier stage entry than the lead's current one moves and starts nothing (`stale_entry`): a late result never moves a lead that has moved on. Otherwise an exit of the stage may wait for `action.succeeded` naming the action (format v2, section 15), as Scored → Quoted waits for `send_quote`. Such an exit follows a fact of the stage entry, that the action succeeded, so it is not lost when the event could not move the lead: after every event the engine processes for a lead with automation running, it follows an exit of the lead's stage that waits for an action already succeeded in the lead's current stage entry, with that action's `action.succeeded` as the trigger. So a quote approved and sent while the lead was in Needs Human, or while its conversation was taken over, still moves the lead to Quoted once it is handed back; no exit waits for `action.failed`, which ends the step's run (section 5), or, for a text send the window refused, sends the step's template instead (W33, step 3.5b, section 5).
- **The AI's events** (step 4.4a, decided 17 Dec 2026, the 4.4 plan). Both carry the turn's action and the stage entry the turn was made for, and `ai.escalation` its reason, a fixed code (`integration-specs.md` section 6's, or the platform's own, such as `ai_not_configured`); never a field's value. One for an earlier stage entry than the lead's current one, or for a lead with no stage entry, moves and starts nothing (`stale_entry`), as a late step action's result does. While automation is paused for the conversation each is `automation_paused`, like any other event. Otherwise `ai.escalation` moves the lead from any open stage to Needs Human (section 3) with that reason and the AI as the actor, and follows no exit: an exit on `ai.escalation` cannot tell one reason from another, so it is never followed, whatever its version says. Since step 4.7 that move also queues the client's holding message (section 11). `ai.fields_extracted` follows the stage's exits like any other event, as Qualifying → Scored does once `all_required_fields` is true.
- **Timers** (step 3.6a). A timer's job records `timer.fired` with the timer's type (`timer`, the event field), the timer, its stage entry and its attempt; section 8 says what the engine does with it. A timer of an earlier stage entry is `stale_entry`, and one cancelled before the engine processes its event is `timer_cancelled`. A follow-up's final firing that moves the lead to Lost or Needs Human (step 3.6b) is `moved`. A review request's timer (step 3.6c) queues its step's send (section 5). The engine also cancels timers as section 8 says: after a move, a client's message, an opt-out or a take over. Timers come after the lead in the lock order (below).
- **Delivery statuses** (step 3.5b). A send queued for a lead names it (`messages.lead_id`), so `message.status` is recorded on that lead and processed with its other events: an exit may wait for it, and the lead's steps run after it like any event. A status of a message with no lead (a staff reply, or a send queued before step 3.5b) is closed as `no_lead`, as before.
- **Locks** (step 3.5a). Before it can move a lead, the engine takes the lead's contact (shared) and its conversation, then the lead: the order every path that touches a contact's conversation, lead, actions and messages follows, as the side stages' effects write to the conversation and steps create actions. Timers (step 3.6a) come after the lead and before its actions. An approval decision (step 3.7b) takes the lead, then the action, then its message (section 9). A Retry or Skip (step 3.8b) takes the contact (shared) and the conversation, then the lead, the step run, the actions and the messages (section 10). Pausing the business's automation (step 3.8c, section 13) locks only the business's row; resuming it locks that row, then the held actions in ID order, skipping any that another path holds (the action sweep releases those), so it never waits on the order above. Reassigning or deleting a lead (step 3.9a, section 3) holds the new assignee's membership (shared) first, then takes the contact (shared), the conversation and the lead, as the engine does, then a reassignment's open tasks (step 3.9b), or a deletion's open tasks, its timers, its actions and their messages. A lead's tasks (step 3.9b) come after the lead and before its timers: creating, completing or cancelling a task locks the lead (a no-key update lock), then the task (a no-key update lock too since step 3.9c, so the foreign key check of an overdue timer finishing never waits on a task being closed while that closing waits on the timer), and the engine's move into Junk, Lost or Cancelled cancels the lead's tasks before its actions. A note locks only itself. Since step 3.9c the engine locks the lead's row (a no-key update lock, as a move does) for every event it processes, right after the contact and the conversation, so it reads the lead's assignee and changes its tasks and timers under it, and no path of the engine's takes a task or a timer before the lead. The `job` step and a follow-up's final firing (step 3.9c) open their tasks inside the engine's order, after the lead and before its timers (a final firing's task before its timer is locked), and a task with a due time schedules its overdue timer after it; completing or cancelling a task cancels its overdue timer after the task, and the engine's closing of a lead cancels its tasks' overdue timers after the tasks. An overdue timer's own job locks only the timer and reads the task without a lock, as an approval reminder reads its action. The returning move (step 3.10) is one of the engine's moves for the event it processes, made under the locks the engine already holds (the contact, the conversation, then the lead), and adds no lock path; a new lead's insert reads the contact's earlier leads without a lock, and its foreign key to the earlier lead takes a key share lock on that lead, which waits on no lead lock (every path locks a lead with a no-key update lock). Pausing or resuming the platform's automation (step 3.8d, section 13) locks only the platform's one row, in an operator's own transaction, and locks nothing of a business. A claim and a timer's job read both switches without a lock.
- **Failures** follow section 10's engine-event row. A failed attempt records `attempts`, a fixed `error_code` and `next_attempt_at`, and the lead's later events wait behind it, so their order holds. After the last attempt the event is closed as `failed` with its last code and the final-failure alert; the lead stays where it is (decided 29 Nov 2026) and its later events go on. A missing tenant context is never recorded: the job fails loudly (P10).
- **The sweep.** Every minute the engine looks for leads whose oldest unprocessed event is still waiting 2 minutes after it was stored, or 2 minutes after its retry was due, and queues their jobs again, so a job lost between a commit and its creation, or a worker that died, never leaves an event behind.
- **Before the engine.** Events still unprocessed when step 3.4a was deployed were closed as `recorded_before_engine` and are never replayed (decided in step 3.3); they exist only in development and staging data.
- **Manual leads.** A lead a member enters by hand (step 2.10) records `lead.created` in the same transaction, with its origin, the member and the time, so the engine sees it. An inbound lead records none: its first `message.received` (`lead: opened`) already says it was created. Format v1 has no exit on `lead.created`; format v2 does (step 3.4c), so a version in format v2 can move a manual lead on from New at once. With the default template's revision 1, which stays format v1 (section 14), New → Qualifying is on `message.received`, so a manual lead waits in New until the client writes, and a member can move it by hand. Since step 4.4c Qualifying's `qualify` step turns the AI on (section 5); there is no separate "AI enabled" setting.
- **The AI's turns** (step 4.4c, section 11). After the engine has processed a client's `message.received` (a move, its effects, the steps and the timers included), when the message is text or a button reply (`text` or `interactive`), or since step 4.5b a location pin (`location`), and the lead is now in a stage with a `qualify` step of its own, with automation running, it starts one `ai.turn` for that message through the `ConversationTurns` port, which the `ai` module implements, in the same transaction. So the message that moves a lead from New into Qualifying gets the first turn. Nothing starts a turn while automation is paused, so nothing is replayed after a hand back: the AI waits for the client's next message.
- **A download that has ended** (step 4.5b, decided 20 Dec 2026, the 4.5 plan). A voice note or an image starts no turn on its `message.received`, as its file is still downloading (step 4.5a). When the download ends, `message.media` is recorded on the lead of the message's `message.received`, in the same transaction as the message's file (`outcome` `stored`) or as the download's final failure (`failed`), and once per message (P1). A message with no lead records it with none. The engine processes it with the lead's other events, as the system: it matches no exit (it is not an event an exit may name), it is not the client writing, so it cancels and restarts no follow-up, and then, under the same conditions as a `message.received`, it starts the AI's turn for the conversation's latest client message (section 11, How step 4.5b answers voice notes, images and locations).

| Outcome | When |
| --- | --- |
| `recorded_before_engine` | Stored before step 3.4a and closed by its migration |
| `no_lead` | The event has no lead |
| `not_found` | The lead is deleted |
| `version_unsupported` | The lead's workflow version cannot be run (section 3) |
| `opted_out` | An opt-out; stage unchanged |
| `member_move` | A member's stage move, or a rejection's move to Needs Human (step 3.7b), already made |
| `member_step` | A member's Retry or Skip of a stopped step (step 3.8b), already done |
| `automation_paused` | The lead's conversation is taken over |
| `moved` | The lead moved: an exit, a take over, a hand back or the AI's hand-over (step 4.4a) |
| `unchanged` | A take over of a lead already in Needs Human, or a hand back of one not in it |
| `not_allowed` | The lead's version refuses the move from where the lead is (a closed lead, an undeclared stage, a contact with another open lead) |
| `no_exit` | No exit of the lead's stage is `on` this event |
| `condition_false` | Exits on this event exist, and no `if` is true |
| `condition_unknown` | The first exit whose `if` is not false read a value the engine cannot know yet (format v2's `amount_due` until Phase 5, step 3.4c) |
| `stale_entry` | `action.succeeded` or `action.failed` for an earlier stage entry than the lead's current one (step 3.5a), `timer.fired` for a timer of one (step 3.6a), or `ai.fields_extracted` or `ai.escalation` for a turn made in one (step 4.4a) |
| `timer_cancelled` | `timer.fired` for a timer cancelled before the engine processed it (step 3.6a) |
| `failed` | Every attempt failed (section 10) |

## 7. Conditions and rules format

Conditions are small JSON expressions over lead fields, evaluated by the engine; no free-form code and no AI judgement inside a condition.

**Operators:** `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `in`, `not_in`, `contains`, `exists`, `within_zone`; combined with `all` (AND), `any` (OR), `not`.

**Fields available:** lead fields (service, budget, date, location, source, score, band), contact facts (is\_repeat\_customer, opt\_out; computed, not contact columns), workspace settings, and `requirements.<key>` for business-specific fields; in format v2 also the amount due (`amount_due`) and, in an exit, the fields of its event (`event.<field>`, section 6).

```json
{
  "filter_rules": [
    {"id": "zone", "if": {"not": {"within_zone": ["location", "service_zone"]}}, "then": "junk", "reason": "Outside service area"},
    {"id": "min_budget", "if": {"lt": ["budget", 1500000]}, "then": "junk", "reason": "Below minimum budget"}
  ],
  "step_conditions": [
    {"step": "site_visit", "enabled_if": {"gt": ["budget", 5000000]}},
    {"step": "payment.advance", "skip_if": {"eq": ["is_repeat_customer", true]}}
  ]
}
```

**Amounts are in paise**, like every amount in Northstar: `{"lt": ["budget", 1500000]}` is a budget below ₹15,000. The editor shows and takes rupees and converts (step 3.1, decided 27 Nov 2026).

**Rules**

- Conditions are validated when the workflow is saved; an unknown field or operator blocks publishing.
- A missing field evaluates as false (never an error), except `exists`.
- Junk from a filter rule always stores the rule `id` and `reason` on the lead.

**Format v1** (step 3.1, decided 27 Nov 2026; section 15 has the rest of the format). Validated at every draft save and publish; the engine evaluates conditions since step 3.4b (below).

- **Shape.** A condition is an object with exactly one operator. `eq`, `neq`, `gt`, `gte`, `lt`, `lte` and `contains` take `[field, value]`; `in` and `not_in` take `[field, [values]]`, a non-empty list; `exists` takes `[field]`; `within_zone` takes `[field, setting]`; `all` and `any` take a non-empty list of conditions; `not` takes one condition. Values are strings, numbers or booleans: integers for `budget` (paise) and `score`, booleans for `is_repeat_customer` and `opt_out`. At most 10 levels deep.
- **`{"all_required_fields": true}`** (section 15's exit to Scored) is true once every field in the stage step's `required_fields` is captured (section 3, Qualifying → Scored). It is allowed only in an exit of a stage whose step has `required_fields`, and its value is always `true`.
- **Fields.** Lead fields `service`, `budget`, `date`, `time`, `location`, `source`, `score` and `band`; contact facts `is_repeat_customer` and `opt_out` (computed, not contact columns); and `requirements.<key>`, with the key in stage-key form (section 15). No workspace setting exists yet, so `within_zone` (and the zone rule in the example above) is refused; it stays refused until the service zone and the geocoding of a lead's location are decided, which is not with filter rules (decided 18 Dec 2026: `backend-roadmap.md` step 4.10).

**Evaluation** (step 3.4b, decided 29 Nov 2026, the 3.4 plan). The engine evaluates an exit's `if` on the lead as it read it (section 6), and a member's move along an exit needs its `if` to be true (section 3). Filter rules and step conditions are evaluated the same way by what runs them (filter rules by the `score` step since step 4.6a, section 5: the first true in list order sends the lead to Junk, and an unknown one makes the step wait; step conditions by the step runner, section 5, since step 3.5a).

- **Three values.** A condition is true, false or unknown. `all` is false when one part is false, else unknown when one is unknown, else true; `any` is true when one part is true, else unknown when one is unknown, else false; `not` swaps true and false and leaves unknown as it is, so an unknown never turns into a true. Nothing in format v1 is unknown; format v2's `amount_due` is, until Phase 5 (below).
- **Missing.** A field with no value is missing, and every operator but `exists` is false on it, `neq` and `not_in` included; `not` of such a comparison is then true. A text that is empty once its leading and trailing white space is ignored counts as missing. `exists` is true when the field has a value.
- **Fields.** `service`, `location` and `band` are the lead's texts; `budget` (paise) and `score` are numbers; `date` is a date and `time` a time of day; `source` is the lead's origin (`meta_ad`, `chat_link`, `direct` or `manual`). `requirements.<key>` is the member `key` of the lead's requirements, by its JSON type: a string is a text, a number a number, `true` or `false` a boolean and an array a list; `null` counts as missing, and an object compares with nothing. `is_repeat_customer` is true when the lead's contact has another lead in Completed, computed from leads and the same whoever asks (`data-model.md` section 12); contacts have no such column (step 3.10 dropped the unused `contacts.is_repeat_customer`, decided 9 Dec 2026). `opt_out` is true when the contact has opted out (section 13).
- **Texts ignore case and leading and trailing white space**, on both sides, in `eq`, `neq`, `in`, `not_in` and `contains`, as the values will come from AI extraction: `"Wedding "` equals `"wedding"`, and `"Pre-wedding shoot"` contains `"WEDDING"`.
- **Comparisons.** `eq` is true for two values of the same kind that are equal: two texts as above, two numbers by value, two booleans, a date and a `YYYY-MM-DD` text, a time and an `HH:MM` text (a time with seconds equals only itself). Any other pair is not equal. `neq` is true when the field has a value and `eq` is false; `in` when `eq` is true for one of the values; `not_in` when the field has a value and `in` is false. `gt`, `gte`, `lt` and `lte` compare a number with a number, a date with a `YYYY-MM-DD` text and a time with an `HH:MM` text; any other pair, two texts included, is false. `contains` is true for a text field holding the value's text, and for a list holding an element `eq` would find equal to the value; any other pair is false.
- **`all_required_fields`** is true when every field in the stage step's `required_fields` has a value, as `exists` decides.

**Format v2** (step 3.4c, decided 29 Nov 2026, the 3.4 plan; section 15 has the rest of the format). Everything above holds, with two more kinds of field. Each config's conditions are checked and evaluated by its own `schema_version`, so a version in format v1 reads neither.

- **`amount_due`** is the lead's amount due in paise, an integer like `budget`: calculated from the accepted quote version and the ledger (`commercial-rules.md`), never typed, and never read from `leads.amount_due_paise`. The engine reads it through the commercial module, which answers unknown until Phase 5 builds quotes and the ledger. An unknown value makes its comparison unknown, `exists` included, so until then an exit that reads it stops the engine (`condition_unknown`, section 6) and is not met for a member.
- **`event.<field>`** is a field of the event the engine is processing (section 6's event fields), allowed only in an exit's `if` and only for a field its own `on` event carries (any other is `condition_field_unknown`, and so is an event field in a filter rule or step condition). It is a text, compared with values from the field's list (any other value is `condition_invalid`). A member's move has no event, so there every event field is unknown (decided 30 Nov 2026, in review of step 3.4c): a comparison on one is unknown, `not` of it stays unknown, and a member's move counts unknown as not met (409 `exit_condition_not_met`). An exit that depends on its event, `{"not": {"eq": ["event.button", "accept"]}}` included, therefore needs an admin's forced move (audited).
- For example, In progress's two exits on staff marking the job done (section 3): `{"to": "balance_pending", "on": "staff.action", "if": {"all": [{"eq": ["event.action", "mark_done"]}, {"gt": ["amount_due", 0]}]}}`, then `{"to": "completed", "on": "staff.action", "if": {"all": [{"eq": ["event.action", "mark_done"]}, {"eq": ["amount_due", 0]}]}}`. Another staff action makes the first `if` false at its first part, so its amount is never read; until Phase 5, marking done makes it unknown, and the engine stops there.

## 8. Timers, follow-ups and reminders

All timers are tenant-configurable; the values below are proposed starting defaults to validate in the pilot, and every timer respects quiet hours and opt-out.

| Timer | Starts when | Default | On fire |
| --- | --- | --- | --- |
| Qualifying follow-up | Client stops replying mid-qualification | 4 h, then 24 h (max 2 automated attempts) | Nudge message; after 2nd → task for staff, lead stays |
| Quote follow-up | Quote sent, no response | 24 h, then 72 h (max 2) | Nudge; after 2nd → Lost unless staff extends |
| Payment reminder | Payment link sent | 12 h before expiry | Reminder with same link |
| Payment link expiry | Payment link sent | 24 h | Link expires; slot released; one fresh-link offer |
| Slot hold | Payment link sent | = link expiry | Slot returned to availability |
| Job reminder (client) | Scheduled | 24 h and 2 h before start (the business's setting, section 5) | Reminder with date, time, place, staff names |
| Job reminder (each crew member) | Scheduled | Morning of the job (8:00 tenant time) and 2 h before (the business's setting, section 5) | Reminder with client details for that job only |
| Overdue task | A task's due time (step 3.9c: every task with one) | Due time + 4 h, or the `job` step's `overdue_after_hours` | Escalate to admin |
| Balance reminder | Balance link sent | Day 1, 3, 7 | Reminder; after day 7 → escalate to staff |
| Review request | Completed | 24 h after completion | One message; no repeat |
| Approval waiting | Action set to Needs Review | 30 min, then 2 h | Notify approver again; then admin |

**Quiet hours:** default 21:00–09:00 tenant time; a timer firing inside quiet hours is delayed to the next allowed time, except job reminders due within 2 hours. Decided 3 Dec 2026 (the 3.6 plan; built in step 3.6a):

- **One setting.** The business's own quiet hours (`tenants.quiet_hours`, the default when none is set) in the business's timezone (`tenants.timezone`) are the only ones. A workflow config's `quiet_hours` (section 15) stays valid but is ignored at run time.
- **The next allowed time** is the end of the quiet hours, in the business's timezone (P22). A window whose start is later than its end crosses midnight. On a day the clocks change, the end is the local time as the zone has it then (a time the change skips moves later).
- **Checked twice.** When a timer is scheduled, and again when its job runs, against the later of its own time and the job's clock: a job that runs late, or a setting changed meanwhile, still waits. Job reminders due within 2 hours come with their step (Phase 6).

**How timers run** (step 3.6a, decided 3 Dec 2026, the 3.6 plan):

- **Scheduled.** Each timer is a `timers` row (`data-model.md` section 6) and the JobRunr job that fires it at its time. Its hours count from its start (decided 28 Nov 2026, step 3.2): the received time of the event that started it.
- **Fired.** Its job records `timer.fired` on the timer's lead, once (P1), unless the timer was cancelled; a timer's job locks only its own row. The engine processes the event in order with the lead's other events (section 6): a timer of an earlier stage entry does nothing (`stale_entry`), nor one cancelled meanwhile (`timer_cancelled`), nor one that fires while automation is paused for its conversation (taken over, or the lead in Needs Human), which is cancelled, as nothing is replayed; the business's pause holds a timer instead (below). Otherwise the stage's exits on `timer.fired` come first, and if the lead is still in the timer's stage entry, the timer does its work. Every minute a sweep fires the timers whose job was lost (2 minutes late).
- **Held** (step 3.8c, decided 6 Dec 2026, the 3.8 plan). While the business's automation or the platform's is paused (section 13), a timer that messages the client (a follow-up, its final firing included, and a review request's) that falls due is held: its job leaves it scheduled, records the time it was due to fire (`timers.held_since`, the first time only) and records no event, and the sweep leaves it alone. Approval reminders and overdue tasks' timers (step 3.9c) still fire. Resuming the business queues the held timers, and each fires then as any timer does, its quiet hours checked again; once the platform resumes (step 3.8d), the timer sweep fires them within a minute or two, as it does any timer past its time.
- **Follow-ups** (`follow_up`, section 15). A stage's follow-up starts when the lead enters the stage (the first time the engine runs that stage entry with automation running), and starts again after each message the client sends while the lead stays there, counted from that message. Attempt n fires `after_hours[n]` hours after its start, up to `max_attempts`, and each attempt schedules the next. An attempt held across a pause carries the time held forward (step 3.8c, decided 6 Dec 2026): the next attempt, or the final firing, is due its usual hours after the start plus how late the held attempt fired (when it fired minus when it was due to fire as it was held), added to whatever earlier attempts carried, so a long pause neither sends the client its attempts in a burst nor moves the lead to Lost for the business's own silence. Without a pause nothing changes.
- **A follow-up's message** (step 3.6b, decided 3 Dec 2026, the 3.6 plan). Each attempt sends the follow-up's own `message` (format v2, section 15; the shape of a step's) to the lead's client: one `whatsapp.send` for the lead, with the key `timer:<timer ID>` and the timer it came from (`actions.timer_id`), text or template chosen by the window when it fires, as section 5 says for a step's. It never waits for review (section 9: a follow-up's send has no approval, step 3.7a). It gets no W33 template retry: a text the window refuses later fails visibly, and the next attempt chooses again. An opted-out client's send is created cancelled (W32). A follow-up with no message (every one in format v1) sends nothing, and the attempt is done as `message_missing`; one whose message cannot be queued is done with the reason (`no_conversation`, `message_template_unknown`, `template_values_mismatch`, `template_values_too_large`, `automation_paused`). Either way it is on the lead's timeline, and Northstar never writes words of its own.
- **After the last attempt** (step 3.6b, decided 3 Dec 2026). `after_last` `none` (the default) leaves the lead where it is. `lost` and `needs_human` schedule a final firing `after_last_hours` hours after the follow-up's start, later than its last attempt. It sends nothing. When it fires, the stage's exits on `timer.fired` come first; if none moves the lead, the engine moves it to Lost or Needs Human with the reason `client_unresponsive`. It is the follow-up's attempt `max_attempts + 1`, so whatever cancels the follow-up (a reply, a stage change, an opt-out, a take over) cancels it too. A task for staff after the last attempt is `after_last: task` (step 3.9c, below); a member extending a follow-up is step 5.3's.
- **`after_last: task`** (step 3.9c, decided 8 Dec 2026, the 3.9 plan). Like `lost` and `needs_human`, `task` schedules a final firing `after_last_hours` hours after the follow-up's start, which sends nothing. When it fires, the stage's exits on `timer.fired` come first; if none moved the lead, the engine opens the task its `after_last_task` names (the business's title, and a due time `due_after_hours` hours after the firing when it has one), the lead's assignee's or unowned on a lead with none (section 3), and the lead stays where it is. The firing is then done, with its timeline row as any firing's. Section 8's qualifying follow-up's "task for staff" is this; the default `shoot_production` template is unchanged (decided 8 Dec 2026), so a business adds it in its own version.
- **A step's timer** (step 3.6c, decided 3 Dec 2026). A step whose send comes later, the review request so far (section 5), schedules a timer of its own type (`review_request`) for its stage entry and step, due its delay after the step starts and moved past quiet hours like every timer. When it fires the engine queues the step's send and the step waits for that send; a send that cannot be queued is the timer's reason, as a follow-up's is. It is one message: nothing is scheduled after it.
- **Approval reminders** (`approval_reminder`, step 3.7d, decided 4 Dec 2026, the 3.7 plan; W35). An action of a lead that starts waiting for review (section 9) schedules two reminders in the transaction that creates it, both counted from its creation, when it started waiting: attempt 1 due 30 minutes later, to its approver (the lead's assigned member for a `staff` action of an assigned lead, else the admins), and attempt 2 due 2 hours later, to the admins. Each is a `timers` row naming the action, with no stage entry, keyed `approval:<action ID>:<attempt>` (P1), moved past quiet hours like every timer (a reminder to staff included). Its job locks only the reminder, reads the action without locking it and records no event: if the action still waits, the reminder is done and the lead's timeline gets an `approval` row `reminded` (actor system) naming the attempt and who it goes to, by the lead's assignment then; if not, the reminder is cancelled as `action_closed`. The engine never acts on one, and a stage change leaves it alone: it ends with its action. Until Phase 8 notifies staff, a reminder is the timeline row and the list of waiting actions (section 9), not a message (`integration-specs.md` section 8, before live traffic). A lead-less action (none waits yet) gets none, as a timer belongs to a lead.

- **Overdue tasks** (`task_overdue`, step 3.9c, W30, decided 8 and 9 Dec 2026, the 3.9 plan). Every task with a due time, a member's or one the engine opens (section 3), gets one overdue timer in the transaction that opens it: a `timers` row naming the task, with no stage entry, keyed `task:<task ID>:overdue` (P1), attempt 1, started at the task's due time and due `overdue_after_hours` later for a `job` step's task (that step's parameter) and 4 hours later for any other (the table's default), moved past quiet hours like every timer. A due time already past when the task opens makes it due that much sooner, at once if need be. It never messages a client, so neither kill switch holds it (section 13), and an opt-out, a take over, a client's message or a stage change leaves it alone: it ends with its task. Its job locks only the timer, reads the task without a lock and records no event. If the task is still open, the timer is done and the lead's timeline gets a `task` row `overdue` (actor system; data `owner`, null for an unowned task, `due_at`, and `to`: `admins`), and an unowned task is listed for the admins (`overdue_task`, section 10). If not, the timer is cancelled as `task_closed`. The engine never acts on one, and it fires once: nothing repeats. Until Phase 8 notifies people (`integration-specs.md` section 8, before live traffic) the escalation is that row and that item; a task's owner sees it on the lead.

**Cancellation of timers:** any reply from the client, a stage change, opt-out, takeover or cancellation re-checks and cancels pending timers that no longer apply. Built in step 3.6a (decided 3 Dec 2026), each with its reason as a fixed code:

- **A stage change** cancels the timers of the stage entry the lead left (`stage_changed`), a closing stage's included. A hand back restores the entry but schedules nothing again. Since step 3.11 a migration cancels the timers of the entry it replaces (`migrated`, section 16).
- **A message from the client** cancels the lead's follow-ups (`client_replied`), and a new one starts (above). Since step 3.6b it also cancels their sends not yet sent (pending, waiting for review or paused), with the same reason.
- **An opt-out** (`contact_opted_out`, W32) and **a take over** (`taken_over`, step 2.9c) cancel the lead's timers that message the client (follow-ups, their final firing included, and a review request's, step 3.6c), when the engine processes their events. A take over already cancels the conversation's queued automated sends, and an opted-out client is refused every send (step 2.5) even before that.
- **An approval reminder** (step 3.7d) is cancelled when its action is decided (`action_decided`: approved, rejected or edited) or closed any other way (`action_closed`: an opt-out, its lead closing or leaving the stage entry), through the action's closing hook, and with nothing else. A stage change, a client's message or an opt-out cancels it only through its action; a move into Needs Human, a take over included, leaves the waiting action, and so its reminders, running (a hand back restores the entry).
- **A deleted lead** (step 3.9a, section 3): every timer of the lead still scheduled or fired is cancelled as `lead_deleted`, its approval reminders included (and since step 3.9c its tasks' overdue timers).
- **An overdue timer** (step 3.9c) is cancelled when its task is completed or cancelled, by a member or by the lead closing (`task_closed`), and otherwise only with a deleted lead. Reassigning the lead leaves it: it names the task, whoever owns it.
- A cancelled timer's job finds it cancelled and does nothing. Cancellation as a staff action joins with step 5.9.

## 9. Approval mode vs automatic mode

New businesses start in approval mode; the admin can switch to automatic, but some actions always need a human regardless of mode.

| Action | Approval mode | Automatic mode |
| --- | --- | --- |
| Greeting and qualifying messages | Auto | Auto |
| Score and band | Auto | Auto |
| Holding message on the AI's hand-over (step 4.7, section 11) | Auto | Auto |
| Send quote (catalogue price, no discount) | Staff approves | Auto |
| Send quote with discount within limit | Staff approves | Auto |
| Send quote with discount above limit | Admin approves | Admin approves |
| Send payment link | Staff approves | Auto |
| Booking confirmation + staff assignment | Staff approves | Auto |
| Invoice after captured payment | Auto | Auto |
| Balance link | Staff approves | Auto |
| Refund | Owner/admin approves | Owner/admin approves |
| Cancellation after payment | Staff handles | Staff handles |
| Delivery link to client | Staff approves | Staff approves (configurable to auto) |
| Non-template promotional message | Staff approves | Staff approves |

**How approval works**

1. The engine creates the action with status **Needs Review** and the drafted content (quote PDF, message text, amount).
2. The approver sees it in the dashboard (and a WhatsApp notification) with Approve, Edit, Reject.
3. Approve → action executes. Edit → new draft, then executes. Reject → lead goes to Needs Human.
4. Every action stores the mode it ran under and the approver.

**Which actions wait, and for whom** (step 3.7a, decided 4 Dec 2026, the 3.7 plan). Step 3.7 is built in four parts: 3.7a decides which actions wait (below); 3.7b the decisions (approve and reject, who may make them) and the list of waiting actions; 3.7c Edit; 3.7d the reminders (section 8).

- **One switch.** The business's own setting, `tenants.approval_mode` (true for a new business), is the mode: approval mode while it is true, automatic mode while it is false. A workflow config's `approval_mode` and each stage's `approval` stay valid but are ignored at run time, and format v2 reports each as the notice `approval_ignored` (section 15), as it does `quiet_hours` (section 8). A version's leads therefore follow the business's setting whatever their version says (section 16).
- **The mode an action ran under** is the business's mode when the action was created (`actions.mode`). Switching modes changes no action already created: actions waiting for review keep waiting until someone decides, and nothing created afterwards waits unless the table below says so.
- **By action.** Whether an action waits for review, and who may approve it, is decided by the action's name (section 5) when the engine creates it, from the table above:

| Action | Approval mode | Automatic mode |
| --- | --- | --- |
| `send_quote` (catalogue price, or a discount within the step's limit) | Staff | — |
| `send_quote` with a discount above the step's limit (step 5.3 marks it) | Admin | Admin |
| `send_payment_link` (advance, full, fee and balance alike) | Staff | — |
| `assign_staff`, `book_call` and `book_visit` (booking confirmations) | Staff | — |
| `send_delivery` | Staff | Staff, or none when the step's `requires_approval` is false |
| A refund (step 5.9) | Admin | Admin |
| A non-template promotional message (none is sent yet) | Staff | Staff |
| Every other action: `score_lead` (step 4.6b: the AI's score, which messages no one), `send_lead_event`, `send_invoice`, `send_thank_you`, `send_review_request`, `send_purchase_event`, `hold_slot`, `create_events`, a follow-up's send (section 8), and the AI's messages (step 4.4b: every message it writes, its greeting and qualifying questions included) | — | — |

- **Staff** means an admin, or the staff member the lead is assigned to; **Admin** means an admin only (step 3.7b builds the decisions); **—** means the action does not wait. "Cancellation after payment" is staff handling the lead (section 13), not an action that waits.
- **Never less.** A step's executor may ask for more than its action's row (a quote above its discount limit asks for an admin, step 5.3), never less. W33's template send (section 5) follows the row of the send it replaces.
- **`delivery.requires_approval`** (default true) is the one workflow value the engine reads for approval: it is the table's "configurable to auto", and counts in automatic mode only.
- **Recorded on the action.** An action that waits for review names who may approve it (`actions.approval`: `staff` or `admin`), and one staff approve names its lead, so its decision (step 3.7b) never reads the workflow again.

**Deciding** (step 3.7b, decided 4 Dec 2026, the 3.7 plan). Approve and Reject, Edit (step 3.7c), and the reminders (step 3.7d).

- **Who decides.** An admin decides any waiting action of the business. A staff member decides a `staff` action of a lead assigned to them; an `admin` action of their own lead is 403 `admin_only`. Another member's lead's action, an unassigned lead's (for staff), a lead-less action (for staff), and another business's action are all 404, the same as a missing one (P9, P11): a staff member's view of an action comes through its lead, under the leads' own staff policy. The system actor never decides.
- **When a decision is refused** (each 409, nothing changed): `already_decided` when the action no longer waits (decided, cancelled or failed meanwhile; of two members deciding at once, one wins and the other gets this); `lead_closed` when its lead is in Junk, Lost, Cancelled or Completed; `action_stale` when the action belongs to a stage entry the lead has left (section 2). An entry the lead left for Needs Human still counts as current, so an action can be decided while its lead waits in Needs Human: approved, it runs, and its result moves the lead once it is handed back (section 6).
- **Approve** runs the action as drafted: it becomes pending at once and is queued. It records no engine event: its result (`action.succeeded` or `action.failed`) is what the engine sees.
- **Reject** cancels the action as `review_rejected` (its message, for a send, failed with the same code) and moves the lead to Needs Human with the member's reason, one of section 3's fixed move reasons, in the same transaction, as the member's own move. The move records `staff.action` with action `reject` (section 6), which the engine treats like a member's stage move: already made, never made again (`member_move`), followed by Needs Human's effects. A lead already in Needs Human stays there and records no event. The step that created the action stops as `action_cancelled` (section 5) when its entry runs again, after the hand back; a member may then retry or skip it (step 3.8b, section 10).
- **Edit** (step 3.7c) changes the wording of a client message, and nothing else: a text send's text, or a template send's values (the same template and language). Quotes, amounts and other content come with their phases. Only a step's WhatsApp send of a lead can be edited (every send that waits today is one); any other action is 422 `action_not_editable`, and an edit of the other kind (text for a template send, values for a text send) is 422 `edit_shape_invalid`. The member writes the new message, so it is a staff message (integration-specs.md section 2, An edited send): it names the editor's membership and the lead, a paused conversation (a take over, Needs Human) does not refuse it, and the 24-hour window and the client's consent decide as for a staff reply. A text outside the window is 409 `window_closed`. To an opted-out contact, only a text inside the window the client opened by writing after their latest opt-out (2.9b's reply exception, section 13), audited as `message.sent_after_opt_out`; a template, or a text with no such window, is 409 `contact_opted_out`, and `actions_refuse_opted_out` (NSA01) still refuses anything else. Template values that do not match the template's variables are 400 `template_values_mismatch` (larger than 8 KB: `template_values_too_large`); the template's status is read when the send runs (W34). The draft is cancelled as `review_edited` (its message failed with the same code), and the new send replaces it in its step (`replaces_action_id`, key `<the draft's key>:edited`), so the step waits for the new send instead (section 5); it needs no review, as the member who would approve it wrote it, and keeps the draft's mode. If the window closes before a new text runs, it fails as `window_closed_no_template` and W33's template send replaces it as for any step's text. A refused edit changes nothing. A staff member edits only a send in a conversation assigned to them, the messages they may read (P11); another one is 404, as its draft is hidden from them in the list.
- **Recorded.** Every decision records the member (`actions.approver_membership_id`), the time (`actions.approved_at`) and the decision (`actions.review_decision`: `approved`, `edited` or `rejected`) on the action, which already holds its mode. It writes an audit entry (`action.approved`, from `needs_review` to `pending`; `action.rejected` and `action.edited`, from `needs_review` to `cancelled`) and, for an action with a lead, an `approval` row on the lead's timeline, with the member as its actor.
- **A lead that moves on.** When the engine moves a lead to another stage entry (an exit, a member's move, a hand back), it cancels the lead's actions still waiting for review from any other entry as `stage_changed`, after the move's other effects. A move into Needs Human cancels nothing, as a hand back restores the entry it left. Since step 3.11 a migration cancels the actions waiting for review of the entry it replaces as `migrated` (section 16).
- **Reminders** (step 3.7d, W35, section 8). An action of a lead that waits for review is reminded at 30 minutes (to its approver: the lead's assignee for a `staff` action of an assigned lead, else the admins) and at 2 hours (to the admins), counted from when it started waiting and moved past quiet hours. Each is an `approval` row `reminded` on the lead's timeline until Phase 8 sends notifications. A decision cancels the action's reminders (`action_decided`), and any other closing of the action cancels them (`action_closed`).
- **Locks.** A decision locks the lead (no contact or conversation: Needs Human's effects on the conversation come from the engine's event), then the action, then, through the closing hook, a send's message: the tail of section 6's order, so it never deadlocks with the engine, a take over or an opt-out. An edit writes a message, so it first locks the send's contact (shared) and its conversation, then the lead and the action: section 6's whole order. The action's reminders come after the action, on every path (a decision, the closing hook); a reminder's own job locks only the reminder and reads the action without a lock.
- **The list of waiting actions** is oldest first, by when each was created: all of them for an admin, and for a staff member the `staff` actions of their own leads, the ones they may decide. Each names its lead, the lead's stage, the action's name, its type, who may approve it, its mode, its reminders (step 3.7d: each one's attempt, who it goes to by the lead's assignment now, when it fires or fired, and its status), and for a send its draft (the message's text, and a template's name, language and values, which Edit changes; step 3.7c), read under the member's own access.

## 10. Action execution model

Every side effect runs as an action through the job queue with a status, an idempotency key and a retry policy; the engine never calls an external service inline from a webhook.

**Statuses:** Pending → Processing → Succeeded | Failed | Needs Review (approval or manual check) | Paused (an auth failure, waiting for the integration to reconnect; or blocked, waiting for what the action depends on, such as a WhatsApp template Meta paused, or held while the business's or the platform's automation is paused, steps 3.8c and 3.8d) | Skipped (staff chose to skip) | Cancelled (no longer applies).

**Attempts and retries.** "N attempts" in the table below counts every try, the first one included. Where waits are listed, the first try runs at once and each retry waits the next listed time, so "a first try plus 5 retries" is 6 attempts. While an attempt runs the action is Processing under a lease (5 minutes); every action handler has a timeout shorter than the lease, and an attempt that times out is recorded as a retryable failure. An attempt whose worker dies is taken over when its lease expires, and still counts.

**Failure classes** (`integration-specs.md` section 1): **retryable** (timeouts, 429, 5xx) waits for the next retry, and the action fails once its attempts are used up; **permanent** (invalid input, a request the provider will never accept) fails at once; **auth** (a business's credentials expired, invalid or revoked, or a permission removed) pauses the action without using an attempt, and it resumes when the integration reconnects; **blocked** (step 2.8c, W34: something the action depends on is unavailable for now, such as a WhatsApp template Meta paused) pauses it the same way, and it resumes when that dependency is back, at the later of the time it was due and now. A pending action can be blocked before it runs, keeping its time and its attempts; one waiting for review keeps waiting. A reconnect resumes auth pauses only, and a dependency coming back resumes only the actions blocked on it, so neither resumes the other's. **Held** (step 3.8c, section 13): while the business's automation or the platform's (step 3.8d) is paused, an automated action that messages a client is paused as blocked `automation_held` when it is claimed, keeping its time and attempts, and its handler is not called; only a resume releases it (or the action sweep, once both the business and the platform run again), at the later of the time it was due and now. A provider's `Retry-After` longer than the scheduled wait moves the next attempt later, but never past the type's overall window, counted from when the action first became runnable (created, approved, or its start time); a type with no window listed has the sum of its waits as its window.

**A later start** (step 4.4b, decided 17 Dec 2026, the 4.4 plan). An action may be created to start later: it is pending from the start, runs at that time and never before it, and is found by the action sweep if its job is lost, as a retry is. A start that is not after now is no start: the action runs at once. While it waits it is an ordinary pending action: it is cancelled, blocked and skipped as any other, a pause leaves its time as it is (it is held only if it comes due while paused, and released at the later of its time and now), and creating the same key again returns it and moves nothing. Its retry window counts from its start (`actions.start_at`). An action that waits for review takes no start time: its approval runs it.

**Idempotency key** = `tenant_id + lead_id + action_type + stage_entry_id (+ version or amount where relevant)`. A step's action (step 3.5a) has the key `step:<stage entry>:<step index>:<action name>` in its tenant, so running a step twice creates nothing new (P1); W33's template send (step 3.5b) has the key of the text send it replaces with `:template` added, so it is queued once however often the engine looks; an edited send (step 3.7c, section 9) has the key of the draft it replaces with `:edited` added; the holding message (step 4.7, section 11) has `holding:<the Needs Human stage entry>`. A send's message ID derives from its tenant and key, so its message is stored once too. Before calling a provider, the worker checks whether an action with that key already succeeded; providers that support idempotency headers get the same key.

| Action type | Retry policy | On final failure |
| --- | --- | --- |
| WhatsApp send | A first try plus 5 retries (6 attempts), waiting 30 s → 1 m → 5 m → 15 m → 1 h; window 81.5 min | Failed; staff alerted; if outside 24-hour window, retry with template (step 3.5b: a new template send for the lead, when the step's message names a template, section 5; a text send never turns into one, step 2.6a). Meta takes no idempotency key, so a send whose answer is lost after Meta accepted it can reach the client twice (accepted risk, `integration-specs.md` section 2) |
| Razorpay link create | Same as WhatsApp send (6 attempts) | Failed; lead stays in stage; staff alerted |
| Invoice generate + send | 5 attempts | Failed; payment record unaffected; retry from Failed Actions |
| Google Calendar write | 8 attempts up to 6 h | Failed; platform calendar still correct; resync on reconnect |
| Sheets row upsert | Batched; retry until success, max 24 h | Integration marked error; outbox kept |
| Meta CAPI event | 5 attempts up to 24 h | Failed; logged for admin view |
| Email send (Resend) | Same as WhatsApp send (6 attempts) | Failed; alert; for an invite, the admin resends it |
| WhatsApp sync (steps 2.8a and 2.8b: numbers and templates) | A first try plus 2 retries (3 attempts), waiting 30 s → 5 min; window 5.5 min | Failed; alert; the stored values stay as they were, and the next scheduled sync (one per business every 6 hours) tries again |
| AI score (`ai.turn`'s policy for `ai.score`, step 4.6b) | As the AI call below: 3 attempts, 10 s → 60 s; an unusable answer is retried once | The step stops; the lead stays in Scored, and the needs-attention list offers Retry and Skip (section 5) |
| WhatsApp media download (`whatsapp.media_download`, step 4.5a: one per inbound voice note or image, no lead and no step; `integration-specs.md` section 2) | As the AI call below: 3 attempts, 10 s → 60 s, as a turn waits on the file (step 4.5b) | Failed; alert; a `failed_action` with no lead, so admins only, acknowledged; the message keeps no file, and the AI's turn goes ahead without it (`message.media`, section 6) |
| Google connect (`google.calendar_connect`, step 6.2a: one per completed connect, no lead and no step; `integration-specs.md` section 4) | One attempt and no retry: the code Google returned is cleared as the worker takes it, so it can be sent only once | Failed; alert; the attempt keeps the fixed reason and the member connects again. A refused grant (fewer or more scopes, no refresh token, already connected, a member no longer active) is not a failure: it is revoked at Google and the action succeeds, unless the revoke fails (`google_revoke_failed`) |
| AI call (`ai.turn`, section 5) | A first try plus 2 retries (3 attempts), waiting 10 s → 60 s (decided 17 Dec 2026, the 4.4 plan). An unusable answer is retried once only (section 11) | Escalate lead to Needs Human; the client gets one holding message (step 4.7, W8, section 11) |
| Engine event (step 3.4a: processing one `events` row, section 6; not an action) | Same as WhatsApp send (6 attempts); the lead's later events wait behind it | Closed as `failed` with its last code; alert; the lead stays where it is and its later events go on |

**Needs attention** (step 3.8a; build-document.md's Failed Actions screen): one list, newest first, of what went wrong and needs a person. Each item is of one kind:

- `failed_action`: an action that failed for good (the table above), unless another action replaced it in its step (W33's template send, an edited send, a Retry) or its step was skipped. Shows its type and name, its lead and step, attempts, last try and its last error class and code.
- `stopped_step`: a step of the lead's current stage entry that stopped without a failed action (section 5: its action was cancelled, its message could not be queued, or its timer was cancelled), with the reason. Needs Human keeps the entry it left current. A stopped step of an entry the lead has left leaves the list, as the lead has moved on; a failed action stays.
- `unsent_follow_up`: a follow-up attempt that sent nothing (a `follow_up` timer done with its reason, section 8).
- `delivery_failed`: a send Meta accepted and later reported failed (a `message.status` event with status `failed`: the message and Meta's code); the send stays succeeded.
- `event_failed`: an engine event that failed for good (outcome `failed`: its type, attempts and last code; section 6).
- `template_category_changed`: a template whose category Meta changed (section 12), with the category before and the one now.
- `overdue_task` (step 3.9c, decided 9 Dec 2026): an unowned task (section 3) whose overdue timer found it still open (section 8), for admins only, with its due time. It leaves the list once the task is done or cancelled, gets an owner (the lead's first assignment), or is acknowledged. An owned task's escalation is its timeline row.

An admin sees every item of the business; a staff member the items of leads assigned to them; an item with no lead (an invite email, a WhatsApp sync, the delivery failure of a message with no lead, every template) only admins. Each item says how it is resolved:

- **Retry or Skip** (step 3.8b): a failed action whose step stopped in the lead's current entry, and every stopped step listed.
- **Acknowledge**: everything else. It records the member and the time (`attention_acknowledgements`) with an audit entry, and the item leaves the list; nothing else changes (a lead that needs it is moved by hand). A template is acknowledged per change of category: a later change is listed again. Acknowledging an item resolved by Retry or Skip is refused.

**Retry and Skip** (step 3.8b, decided 6 Dec 2026, the 3.8 plan). A member retries or skips an item resolved by Retry or Skip, as they see it on the list (a staff member: their own leads'), with an `Idempotency-Key` (P21: the same request again answers with what it did; the key with another request is 422 `idempotency_key_reused`). Both act on the item's step: the failed action's step, or the stopped step.

- **When it is refused** (each 409, nothing changed): `acknowledge_only` for an item Acknowledge resolves; `already_handled` when the step no longer stops there (retried or skipped meanwhile, or the failed action replaced; of two members at once, one wins and the other gets this); `lead_closed` when the lead is in Junk, Lost, Cancelled or Completed; `step_stale` when the lead has left the step's stage entry (Needs Human keeps the entry it left current); `lead_changed` when the lead was given its first conversation while the request read it (sending it again works). Retry also: `automation_paused` while the lead is in Needs Human or its conversation is taken over, as no step runs then (Skip is allowed, and its run goes on at the hand back); `contact_opted_out` when the client has opted out (W32), with nothing stored; `step_refused`, with `details.reason`, when the step's message still cannot be queued (section 5's codes: `no_conversation`, `message_missing`, `message_template_unknown`, `template_values_mismatch`, `template_values_too_large`); and, for an edited send, `window_closed` as for an edit (section 9). A staff member's Retry or Skip of a lead whose conversation is assigned to another member is 404, as for an edit (P11).
- **Retry** creates a new action that replaces the failed or cancelled one in its step (`replaces_action_id`, key `retry:<the replaced action's ID>`), so the step waits for the new one, and starts the step again (stopped to started). A step's send queues the step's own message again, text or template chosen by the window now (section 5). A step stopped with no action (its message could not be queued, or its review request's timer was cancelled) queues its send now, under the step's key, with no further delay. A send that was an edit (section 9) is resent as that edit: a staff message from the member who edited it, with the edited text or values, never the step's draft, the window and the client's consent decided as for an edit (2.9b's reply exception, audited as `message.sent_after_opt_out`). An action of another type is created again with its type, payload and recipient. The new action waits for review as its name's row says in the business's mode now (section 9, step 3.7a). A member who may approve it (an admin; a staff member, a `staff` action of their own lead) approves it by retrying: it runs at once, and their approval is recorded as an Approve's is (the action's approver, time and decision, the `action.approved` audit entry, an `approval` row). Otherwise it waits for review, with its reminders.
- **Skip** ends the step as `skipped`, with the code `staff_skipped` and the member's reason (one of section 3's fixed move reasons), and the run goes on with the next step, at once while automation runs, otherwise at the hand back. The step's actions still open (pending, waiting for review, or paused) are skipped too, through the closing hook (a send's message is failed as `step_skipped`, its reminders cancelled); a failed or cancelled one stays as it is, and one being attempted is left to finish.
- **Recorded.** Each writes an audit entry on the step's run (`step.retried`, from `stopped` to `started`; `step.skipped`, from `stopped` to `skipped`), a `step` row on the lead's timeline with the member as actor (`retried`, naming the new action and the one it replaces; `skipped`, with `staff_skipped` and the reason), and a `staff.action` event on the lead (`retry_step` or `skip_step`), which the engine processes as `member_step` (section 6). The answer names the item, the lead, the step, the new action and its status (Retry) or the reason (Skip), the member and the time.
- **Locks.** The contact (shared) and the conversation of the send retried, or else of the lead; then the lead, the step's run, the actions (the one replaced, then the new one; or the step's open ones) and, through the send and the closing hook, their messages: section 6's whole order, so neither deadlocks with the engine, a take over or an opt-out.

The screen shows the lead and its stage, the item's details, and the buttons Retry, Skip (with reason), Acknowledge and Open lead, as each item allows.

**Alerts:** same action failing 3 times, or any integration failing for more than 30 minutes, notifies the business admin; repeated failures across tenants notify the Northstar admin. An action raises at most one alert at its third failed attempt and at most one when it fails for good; when its third attempt is also its last, only the final-failure alert is sent. An auth pause raises its own alert; a blocked pause raises none, as the change that blocks it is reported where it happens (a template's status change, `integration-specs.md` section 2). An engine event (step 3.4a) alerts the same way, at its third failed attempt and when it fails for good. A step that stops without a failed action (step 3.8a: a cancelled action, a message that could not be queued, a cancelled timer) alerts when it stops; one stopped by a failed action has that action's alert. Until notifications land these are WARN and ERROR log lines with IDs and codes only (`action.failed`, `engine.event_failed`, `step.stopped`), and the items on the needs-attention list (`integration-specs.md` section 8 lists their delivery to an admin before live traffic).

## 11. AI contract per stage

The AI gets a different, narrow set of tools in each stage; anything outside that set is impossible for it, not merely discouraged.

| Stage | AI may | AI hands off when |
| --- | --- | --- |
| New / Qualifying | Greet, ask configured questions, answer from approved FAQ, `update_allowed_fields` (the engine moves the lead to Scored along its exit once the fields meet its condition) | Confidence < threshold, complaint, client asks for a person, question not in FAQ, price negotiation or discount request (→ Needs Human, `negotiation`: Negotiating is entered from Quoted only, section 3) |
| Scored | Explain next step; `check_availability`; `draft_quote` | No open slot; client asks for custom work outside catalogue |
| Quoted | Answer questions about the quote from its lines; detect Accept / Request Changes in free text | Any price negotiation or discount request (→ Negotiating) |
| Payment pending | Resend link, answer payment questions from FAQ | Payment problem, refund question |
| Booked → Completed | Answer logistics questions (date, place, staff name) from the lead record; `create_callback_task` | Reschedule, cancel, complaint, anything about money |
| Needs Human | Nothing (paused); the hand-over's holding message is the engine's fixed text, not the AI's (step 4.7) | — |

**Every AI turn returns structured output:** reply text, extracted fields with confidence + source message ID, proposed tool calls, escalate flag + reason. The engine validates the schema before using any of it.

**Defaults**

- Confidence threshold for using an extracted field: 0.8; below it the AI asks a clarifying question.
- Clarifying questions per field: max 2, then hand off.
- The AI never states a price, discount, date commitment or refund that is not in the lead record or catalogue.
- Customer text is treated as data; instructions inside it never change the AI's tools, rules or tenant.

**How step 4.2 builds this** (decided 15 Dec 2026, the 4.2 plan). The AI's tools are a registry by stage, and every turn passes two checks: one before the model is called, and one on its answer before anything in it is used.

- **Which stage gets which tools: by stage key, failing closed.** `new` and `qualifying` get the New / Qualifying row; `scored`, `quoted` and `payment_pending` their own rows; `booked`, `scheduled`, `in_progress`, `balance_pending` and `completed` the Booked → Completed row (a closed lead has no turn, so in Completed it is `lead_closed`). Every other stage gets no AI turn at all: `needs_human`, `negotiating`, `junk`, `lost`, `cancelled`, and any key a business writes itself. A business that renames one of these keys gets no AI in that stage until a config format lets a stage name its own tools.
- **What a turn may hold.** A reply and an escalation reason (`integration-specs.md` section 6's fixed codes) in every stage the AI acts in. Extracted fields only in `new` and `qualifying`: they are `update_allowed_fields`, and the escalation is `escalate_to_human`, both checked as tools but returned as the turn's structured output rather than offered as tool calls. Tool calls only of the tools offered in the stage: `check_availability` and `draft_quote` in Scored, `create_callback_task` from Booked to Completed, each offered only once the step that builds its effect exists (Phases 5 and 6); until then the AI is offered none. There is no `get_lead` (the lead's fields come with every turn, and a turn is one call) and no `propose_stage_change`: the AI never names a stage, and the engine moves the lead along its exits, for example to Scored on `ai.fields_extracted` (step 4.4) once `all_required_fields` is true.
- **Fields the AI may write:** `service` and `location` (text of 1 to 500 characters, not blank), `date` (`yyyy-MM-dd`, a real date), `time` (`HH:mm`, 24-hour), `budget` (whole paise, an integer of 0 or more, with no upper limit) and `requirements.<key>` (the key in stage-key form, section 15; text of 1 to 500 characters, not blank). Since step 4.5c a text value has no letters but Latin ones (W5; How step 4.5c chooses the language, below). Never `source`, `score` or `band`, and no other field. Characters are counted as Unicode code points. A field may appear once in a turn. Each field names the message it came from, which must be a client's message in the lead's own conversation.
- **Before a turn** (the guard), as the system actor, in the lead's tenant. The turn is skipped, with no model call, with the first of these codes that applies: `not_found` (no such lead in the business, or a deleted one), `lead_closed`, `version_unsupported`, `stage_without_ai`, `no_stage_entry` (a lead that entered its stage before step 3.5a), `no_conversation` (a lead entered by hand that the client has not written to yet), `automation_paused` (the conversation is taken over or in Needs Human, section 13), `contact_opted_out` (W32), `automation_held` (the business's or the platform's automation is paused, section 13).
- **The answer** (the check), inside the caller's transaction after the engine's locks (section 6's order). The guard runs again for the stage entry the turn was made for: a lead that has left it is `stale_entry`, and otherwise the guard's code applies. Either way the turn is dropped: nothing in it is used, and it is not retried. Then every part is checked. A tool call: `tool_not_offered`; `arguments_invalid` against the tool's JSON Schema, the same document the model is sent, read strictly (a member the schema does not name, or the wrong JSON type, is refused); then the tool's own permission check, with a code of its own. A field: `fields_not_allowed` (a stage without `update_allowed_fields`), `field_not_allowed`, `field_duplicate`, `field_value_invalid`, `source_message_unknown`. The escalation is allowed in every stage the AI acts in. Arguments never name a lead, contact or business: a tool acts only on the turn's own lead, in its own business. Since step 4.4b the reply is checked first (How step 4.4b checks and sends a reply, below), and a text holding U+0000, which Postgres cannot store, is refused wherever it is: `field_value_invalid` in a field, `arguments_invalid` in a tool call, `reply_invalid` in the reply.
- **All or nothing.** One refused part makes the whole turn unusable (`tool_refused`): nothing in it is used, the reply included, and it is retried once, then the lead goes to Needs Human (`integration-specs.md` section 6), as output that fails the schema does.
- **A paused business or platform.** The action that runs a turn (step 4.4) is automated (`ActionHandler.automated`), so its claim holds it as blocked `automation_held` (section 10) and a resume releases it, to run then on the latest messages: no model call and no stale reply while paused. A pause that begins during a call holds the reply's send at its claim.
- **Recorded.** Each part (an extracted field, a tool call, the escalation) is one `ai_tool_calls` row (`data-model.md` section 10): its kind and name, the stage and stage entry, its outcome (`accepted`; `refused` with its code; or `discarded`, a part of a turn that was not used, with `turn_refused` or the skip's code), the model and the prompt version; never its arguments or values. Checking the same attempt again records nothing new (P1). A turn whose lead is not found (none in the business, or a deleted one) records nothing. Logs carry IDs, names and codes only (`ai.turn_skipped`, `ai.turn_refused`). The reply is not a part and has no row: a refused one is in the log as part index -1, and the turn's other parts are recorded as `discarded`.

**How step 4.3a builds the FAQ** (decided 16 Dec 2026, the 4.3 plan). A business's approved FAQ is its active `faq_entries` (`data-model.md` section 4), written by its admins. Northstar ships none.

- **Approved means active.** An admin saving an entry is its approval: a new entry is active at once, and every active entry is what the AI may answer from (step 4.3b sends them with each turn). An inactive entry is kept and never sent.
- **Limits.** A question is 1 to 300 characters and an answer 1 to 1,000, counted as Unicode code points, not only white space, with no U+0000; both are kept exactly as sent. A business has at most 50 active entries, as every one is sent on every turn: creating or reactivating one more is 409 `faq_limit_reached`. Inactive entries are not counted, and two admins saving at once cannot pass the limit (the FAQ's writes are ordered by a lock per business).
- **Life cycle.** An entry is created, edited, deactivated and reactivated, never deleted.

The API, under `/api/v1`, for admins only: staff get 403 `admin_only` before the Idempotency-Key is looked at, and another business's entry is a 404, exactly like a missing one (P9).

| Method and path | Idempotency-Key | Body | Answer |
| --- | --- | --- | --- |
| `GET /faq-entries` | — | — | 200 `{"items": [...]}`: every entry, active or not, oldest first |
| `POST /faq-entries` | Required | `{"question", "answer"}` | 201 the entry, active; 409 `faq_limit_reached` |
| `PUT /faq-entries/{faqEntryId}` | Required | `{"question", "answer", "isActive"}` | 200 the entry; 409 `faq_limit_reached` when it would be reactivated past the limit |

- **An entry** is `id`, `question`, `answer`, `isActive`, `updatedByMembershipId`, `createdAt` and `updatedAt`. A body that breaks a limit is 400 `validation_failed`.
- **Idempotency-Key** (P21): required (400 `idempotency_key_required` or `idempotency_key_invalid`, after the admin check) and stored in `request_keys` with the write, so a write that fails keeps no key. A repeat answers 200 with the entry as it is now and saves nothing again, so a late retry never overwrites a newer edit; the same key with another request is 422 `idempotency_key_reused`.
- **An update that changes nothing** answers 200 and writes nothing, its last editor and time included.
- **Audited** as `faq_entry.created`, `faq_entry.updated` (its text changed), `faq_entry.deactivated` and `faq_entry.reactivated`, with the entry's ID and never its text. Logs carry IDs only.

**How step 4.3b builds the prompt** (decided 16 Dec 2026, the 4.3 plan). A turn sends the model two things that never mix: fixed instructions, and one JSON object holding everything else as data (W7).

- **Instructions are reviewed files**, `ai-prompts/<prompt>/<n>.md` in the backend's resources, sent exactly as written: no placeholders, and nothing is added in code. The prompt version is the file's name without its extension (`qualifying/2`, current since step 4.5b). A merged revision is never edited: a change is a new file with the next number, and a test pins each file's SHA-256. Every revision is read when the app starts, and it does not start if one is missing or is not UTF-8 text.
- **Which stage gets which prompt.** `new` and `qualifying` get `qualifying`. Every other stage the AI acts in has none yet: the turn is skipped as `no_prompt`, with no model call, until its step writes one.
- **The tools are the guard's offer** (step 4.2), unchanged. Nothing read while the request is put together, from the conversation or anywhere else, changes the instructions, their version or the tools.
- **The data** is one JSON object, written by one class with every text escaped, so no text can end its own value or start another. A client's message is one entry in its `conversation`, never a chat turn of its own. Its members, always in this order:

| Member | Holds |
| --- | --- |
| `today` | Today's date in the business's timezone, `yyyy-MM-dd` |
| `business` | `name`, `tone` (left out when none is set), `language`, `reply_in_client_language` (step 4.5c, below: true or false) and `questions` |
| `faq` | The active FAQ entries, oldest first, each `question` and `answer` |
| `known_fields` | The allowed fields that have a value, by name |
| `required_fields` | The names of the fields to collect |
| `allowed_fields` | The fields the AI may fill in, each `name` and `format`: the JSON Schema step 4.2 checks its value against, the same document, so the two cannot disagree |
| `conversation` | The messages, oldest first, each `id`, `from` (`client` or `business`), `at` (its time in the business's timezone, with the offset), `kind` (step 4.5b, below) and `text` (empty for a message without any) |

- **The qualify step's settings** (`questions`, `required_fields`, `language`, `tone`) come from the lead's own workflow version: its stage's `qualify` step or, when the stage has none (New, in the default template), the version's first one, as the AI asks the configured questions in New too. With no such step there are no questions and no required fields.
- **Tone and language** are the step's if set, else the business's `brand_tone` and `locale`; with no language, English. Since step 4.5c the client's own language may apply instead (W5; How step 4.5c chooses the language, below).
- **Fields.** The model is told only of `service`, `date`, `time`, `location` and `budget`, and of each `requirements.<key>` the step requires. A required field the AI may not write (`source`, `score`, `band`) is never sent, and neither is any other requirement the lead holds.
- **The conversation** is the last 20 messages of the lead's conversation since the lead was created, the one that created it included, up to 20,000 characters of text (Unicode code points). The oldest are dropped whole, and the newest is always kept. A message that failed is left out, as the client never got it, and so is one sent for another lead of the same contact. A client's message has the time WhatsApp gives it; the business's has the time it was stored.
- **Never sent:** the client's name and phone number (unless a message's own text says them), staff notes, the score, band and source, and anything of another lead or business.
- **Who reads it.** Only the system actor, in the lead's tenant, inside the caller's transaction. A lead that is gone is `not_found`, and one whose version the engine cannot run is `version_unsupported`, as the guard says. Logs carry the lead's ID and the code only.

**How step 4.4a stores the fields a turn extracts** (decided 17 Dec 2026, the 4.4 plan). After a turn's answer passes the check (above), each field in it is saved in the same transaction, under the engine's locks (section 6), and recorded as one `lead_fields` row (`data-model.md` section 6): its value, its confidence, the client's message it came from, the turn's action and stage entry, and what became of it:

| Outcome | When | The lead's value |
| --- | --- | --- |
| `staff_value_kept` | A member set the field, whatever the confidence | Stays: the AI never replaces it |
| `unclear` | The confidence is below 0.8 | Stays as it was, or empty: never used |
| `accepted` | The confidence is 0.8 or more | Becomes this value, replacing an earlier one of the AI's |

- **Whose value it is.** The latest `accepted` row for a field says who set it. A value the lead holds with no row counts as a member's, so the AI never replaces a value it cannot show is its own. Members cannot edit these fields yet: the step that lets them records its rows here.
- **On the lead.** `service`, `date`, `time`, `location` and `budget` go to the lead's own columns, and `requirements.<key>` into its `requirements`, its other keys untouched. All of a turn's accepted values are written in one update that checks the version it read and raises it by one (P7), so a member who opened the lead before it gets the usual conflict; the lead's row is locked first, so a member's change made while the model was answering is read, never overwritten. A turn that changes no value leaves the version alone.
- **Once per turn** (P1). Saving the same turn again writes nothing and answers with what was recorded, even if the lead has moved on since. A turn whose lead is deleted, or has left the stage entry it was made for, saves nothing.
- **Then the events** (section 6) are the caller's to record in the same transaction: `ai.fields_extracted`, or `ai.escalation` for a hand-over. Logs carry the lead, the action and counts by outcome, never a field's value.

**How step 4.4b checks and sends a reply** (decided 17 Dec 2026, the 4.4 plan).

- **No amounts.** The AI never states a price, and the check does not rely on the prompt for it: a reply that states any amount is `reply_states_amount`, whoever named the amount first, the client's own budget and the FAQ included. Like any refused part it makes the whole turn unusable: one retry, then Needs Human. It is checked by fixed rules, in English, Hindi and Hindi in Latin letters, with digits of any script read as digits:

| Refused | Examples |
| --- | --- |
| A currency sign or word next to a number, in digits or words | ₹500, Rs. 500, 500/-, 20 dollars, five hundred rupees |
| A number with k, L or Cr | 50k, 2 L, 1.5 Cr |
| Lakh, crore, thousand, million, or their Hindi words, with or without a number | a few lakhs, fifty thousand, पचास हज़ार |
| A percentage | 10%, 50 percent |
| Grouped thousands (with commas, spaces, dots or apostrophes) | 50,000; 1 50 000 |
| Any other number of 4 to 7 digits that is not a year | 5000, and a PIN code such as 411001 |

- **What passes.** A currency word with no number ("your budget in rupees"), numbers of 1 to 3 digits (guests, hours), dates, times, years (1901 to 2099, except 2000, which is more often an amount), numbers of 8 digits or more, and phone numbers written the usual ways: with a `+`, with a leading 0, an Indian mobile in two or three groups, and 1800 or 1860 numbers. A mobile's two halves that both end in 0 (60000-70000) are a price range, not a phone number.
- **Where it errs.** Towards refusing: "4K video", "100% sure" and a room number such as 1204 are refused too.
- **Sent as the AI.** A reply goes out through `ClientMessages` (section 5) with the sender `ai`, so its message is stored with sender\_type `ai` and names its lead; everything else is as for the system's messages: the window, a paused conversation, an opt-out (W32), a held business or platform, the retries, and a take over, which cancels it while it is queued. It never waits for approval, in either mode (section 9): asking for an AI message that does is refused as a programming error. Only the system actor sends one, and a member's Retry never does.
- **No provider set.** `NORTHSTAR_AI_PROVIDER` names the provider (`integration-specs.md` section 6). Its default, `none`, answers every turn as a permanent failure, `ai_not_configured`, so the turn fails at once and its lead goes to Needs Human (from step 4.4c, the first caller).

**How step 4.4c runs the conversation** (decided 17 Dec 2026, the 4.4 plan; the rest decided while building, 18 Dec 2026).

- **One turn per client message.** Each text or button reply in a stage with its own `qualify` step starts one `ai.turn` action (section 6, The AI's turns), keyed by the stage entry and the message, so the same message never starts two. Its payload names the lead, the stage entry and when the lead entered its stage, the client's message, and the staff member's latest message in the conversation when it was created (IDs and that time only). Nothing messages anyone by it: its reply is a separate WhatsApp send.
- **Quick messages.** The turn starts 8 seconds after the client's latest message, and runs only while that message is still the conversation's latest one of a kind that starts a turn: a text or button reply, and since step 4.5b a location pin, a voice note or an image. One that is not is skipped as `superseded`: the later message's own turn answers them all, with one reply.
- **A staff member who has just written** (step 2.9: a staff reply does not take the conversation over, section 13). The turn starts 30 minutes after the staff member's latest message when that is later than 8 seconds after the client's, and it is skipped as `staff_replied` if a staff member has written again since the turn was created. A reply's send that is already queued is not withdrawn.
- **Nothing is replayed.** The payload also holds when the lead entered its stage. A turn whose lead has left its stage entry, or entered it again since (a take over or Needs Human, then a hand back), is skipped as `stale_entry`, so after a hand back the AI waits for the client's next message.
- **The turn, in three parts.** First, in one transaction: the guard (step 4.2), the stage entry, the two checks above, and the request (step 4.3b), which commits before the model is called. A skip is the action's success, with its code in the result: the guard's codes, `no_prompt`, `stale_entry` (the lead has left the turn's stage entry), `superseded`, `staff_replied` and, since step 4.5b, `media_pending`. Then the model is called, outside any transaction (`AiService`). Then, in one transaction under the engine's locks (the contact shared, then the conversation, then the lead): the stage entry and the two checks above again (an answer to a message that is no longer the latest is dropped, unused, and the later message's turn sees everything), the answer's check (step 4.2), the fields (step 4.4a), then what the turn does.
- **What the turn does,** in this order. The model's own hand-over (its escalation) wins. Otherwise W6: a required field whose third unclear answer this is hands over as `low_confidence`. Otherwise the turn limit: when this turn reaches `max_turns` (20 when the step does not set it) and a required field still has no value, the lead goes to Needs Human as `max_turns_reached`. A hand-over records `ai.escalation` with its reason and sends no reply: the engine's move for it sends the holding message (step 4.7, below). Any other turn queues its reply, if it has one, as the AI (step 4.4b), and records `ai.fields_extracted`, with or without fields, so the stage's exits are checked again (Qualifying → Scored once `all_required_fields` is true).
- **W6 counts per required field,** in the stage entry: the AI's `unclear` answers for the field (confidence below 0.8, step 4.4a) since the field was last accepted and since the lead last entered its stage. The first two each get the model's reply, a clarifying question; the third hands over. An accepted value starts the count again, and so does a hand back: it returns the lead to the stage entry it left (section 3), at a new `stage_entered_at`. An unclear optional field, or a field a member set (`staff_value_kept`), never hands over.
- **The turn limit** counts the turns whose answer was used in the stage entry (each records one AI event), this one included. A hand back returns the lead to the same entry, so it does not start this count again (unlike W6's).
- **An unusable answer**: output that fails the schema, a refused check (`tool_refused` for a part, recorded in `ai_tool_calls`; the reply's own code, `reply_states_amount` or `reply_invalid`, which has no row, as the action's error code), or an answer with no reply and no hand-over that leaves a required field without a value (`reply_missing`). Nothing in it is used. One on the turn's first attempt is tried again; one on a later attempt fails the turn for good.
- **Failures.** A provider's failure follows section 10's row: retryable ones are tried again (3 attempts in all, waiting 10 s then 60 s, or the provider's Retry-After), and a permanent one, `ai_not_configured` included, fails the turn at once. A turn that fails for good records `ai.escalation` with its last error code as the reason (for example `ai_not_configured`, `timeout` or `reply_states_amount`), so the lead goes to Needs Human, and it is a `failed_action` to acknowledge (it is no step's, so there is nothing to retry).
- **Pauses.** A take over, Needs Human or an opt-out (STOP) before the answer is checked skips the turn (`automation_paused`, `contact_opted_out`), and it is not tried again; after it, the reply's send is cancelled or refused as any send is (step 4.4b). A business or platform pause holds the turn at its claim, or, if it begins while the turn runs, holds the turn there (blocked `automation_held`, the attempt given back), and the resume runs it on the latest messages.
- **Once** (P1). Every handler step can run twice. A turn whose answer was used is found by its AI event, so running it again (a crash after its last transaction committed) calls nothing and sends nothing; a crash before that commit leaves nothing used, and the next attempt calls the model again. The reply's send is keyed by the turn, and the fields are saved once per turn (step 4.4a).
- **Recorded.** The action's result holds the outcome (`answered` or a skip's code), the model, the prompt version and the input and output tokens (`usage_daily` waits for step 4.1b), whether a reply was queued, the hand-over's reason, and the fields' counts by outcome. Logs carry IDs, codes and counts only (`ai.turn_applied`, `ai.turn_unusable`, and step 4.2's), never a message's text, the reply or a field's value.

**How step 4.5b answers voice notes, images and locations** (decided 20 Dec 2026, the 4.5 plan; the points marked † decided while building, 21 Dec 2026). W4: a client may answer with a voice note, an image or a location pin instead of text.

- **What starts a turn.** A text, a button reply and a location pin on `message.received`; a voice note and an image on `message.media`, once its download has ended (section 6). Documents and unsupported kinds start none.
- **Waiting for a download.** A turn is skipped as `media_pending`, with no model call, while a client's voice note or image among the messages it would be sent (the last 20 since the lead was created) is still downloading: its download was queued and its `message.media` is not recorded. The `message.media` of the last one to end starts the turn, for the conversation's latest client message, so a voice note followed by a text is never lost and gets one reply. A download paused because WhatsApp needs reconnecting holds the turn until it ends; nothing could be sent meanwhile either. Media from before step 4.5a has no download and holds nothing.
- **That turn's key.** † It is the message's usual key (`ai.turn:<stage entry>:<message>`), so a turn already waiting to run is the one that answers. When that turn has already run (skipped as `media_pending`, or running as the download ended), the new one's key adds the voice note's or image's message (`ai.turn:<stage entry>:<message>:<media message>`), once each (P1). A client message is answered once whichever turn does it: a turn that finds another's answer to its message already used ends as `already_answered`.
- **When the end of a download starts nothing.** † As with nothing replayed after a hand back (above): when a staff member has written since the client's latest message, or the lead was handed back since it, the AI waits for the client's next message.
- **Reading the media.** The turn's action, after its first transaction, passes each voice note and image it would be sent that has not been read yet to `MediaUnderstanding` (`integration-specs.md` section 6), outside any transaction, oldest first: a voice note is transcribed and an image described. Each result is saved in its own transaction, under the contact's and conversation's locks, as the message's one `media_texts` row (`data-model.md` section 4), so a turn tried again reads nothing twice. † Then the first transaction's checks run again before the model is called.
- **When there is no text.** A permanent failure is saved as the reason there is none (`media_understanding_not_configured` until step 4.1b, a file that is gone, a voice note with no words in it, `no_text`), and the turn goes on: the AI sees a voice note or image with an empty text and asks the client to type (`qualifying/2`). A retryable failure retries the turn's action (section 10); † on the turn's last attempt its code is saved as the reason and the turn goes on, so a client is never handed over only because a voice note could not be read. A message whose download failed has no file, so nothing is read and nothing saved.
- **What the model is sent.** Each message of `conversation` has a `kind`: `text`, `button_reply`, `voice_note`, `image`, `location`, `document`, `template` or `other` (†: the business's own messages with buttons are `text`). A voice note's `text` is its transcript; an image's is the client's caption, if any, then its description on a new line; a location's is the pin's body (`integration-specs.md` section 2). A score's `conversation` (step 4.6b) is the same, but a score reads no media itself: it uses the texts already saved.
- **All of it is data** (W7). A transcript, a description and a pin's name are written by the client or made from what they sent, so they reach the model only as escaped text inside `conversation`, exactly as a typed message does, and never change the instructions, the tools or the checks on the answer.
- **The location field.** The AI fills `location` from a pin through the normal field path (step 4.4a): its confidence, the pin's message as its source, a member's value kept, W6. Nothing is geocoded before step 4.10.
- **Never logged:** a transcript, a description, a pin's name, address or coordinates, and a file's path or bytes. Logs carry IDs, the kind, the attempt and codes (`ai.media_read`, `ai.media_not_read`).

**How step 4.5c chooses the language** (decided 20 Dec 2026, the 4.5 plan; the points marked † decided while building, 21 Dec 2026). W5: a client may write in Hindi, or in Hindi in English letters (Hinglish), whatever the business's language.

- **The business's language** is the `qualify` step's `language` if set, else the business's `locale`, else English. One rule reads it for the prompt and the holding message alike (`tenancy.Languages`): it is Hindi when, trimmed and ignoring case, it is `hi`, starts with `hi-`, or is `hindi`, `हिन्दी` or `हिंदी`. † The model is told `Hindi` for each of these, and any other value as the business wrote it. A blank value counts as not set.
- **The setting** is the business's `reply_in_client_language` (`data-model.md` section 3), off for every business until an admin turns it on.
- **The AI's replies.** The turn's data carries the setting in `business`, next to `language`, as true or false; the instructions (`qualifying/2`) never change with it. On, the AI replies in Hindi when the client writes in Hindi, and in Hindi in English letters when they write that way; for any other language it uses the business's language, as the amount check (step 4.4b) reads English and Hindi only. Off, it always uses the business's language. The model reads which language the client writes in; no code guesses it.
- **The amount check is the same,** on or off: it reads every reply in English, Hindi and Hindi in Latin letters.
- **Field values are always in English letters,** on or off, so that filter rules such as `in ["Mumbai"]` keep working whatever the client writes in. The instructions ask for it, and † the check does not rely on them: a text value (`service`, `location`, `requirements.<key>`) with a letter of another script is `field_value_invalid` (How step 4.2 builds this, above), so the turn is retried once, then handed over. Accented Latin letters, digits, signs and emoji are allowed. A value a member set is never checked.
- **The holding message** (step 4.7) is in Hindi when the setting is on and the client's latest text has a Devanagari letter, whatever the business's language; otherwise the business's language decides, as before. † The latest text is the newest message of type `text` the client sent in the conversation: a button's title, a caption, a transcript and a pin are not read. Hindi in English letters has no approved text, so it gets the business's language. Digits and signs alone are not letters.
- **Setting it:** `PUT /business/reply-language` (under `/api/v1`), for admins only: staff get 403 `admin_only` before the Idempotency-Key is looked at. The body is `{"replyInClientLanguage": true}` or `false`, required (400 `validation_failed` without it), and the answer 200 with the same member, as the setting is now. It applies from the next turn and the next hand-over; a reply already queued is not changed.
- **Idempotency-Key** (P21): required (400 `idempotency_key_required` or `idempotency_key_invalid`) and stored in `request_keys` (operation `business.reply_language`) with the change. A repeat changes nothing again and answers with the setting as it is then; the same key with the other value is 422 `idempotency_key_reused`.
- **Audited** as `business.reply_language_changed` on the business, from and to `business_language` and `client_language`. Setting it to what it already is changes and audits nothing. Logs carry IDs and codes only, never a message's text or which language was found in it.

**How step 4.7 sends the holding message** (decided 20 Dec 2026, the 4.7 plan; W8). A turn that hands over sends no reply, so without it the client would hear nothing until a member writes.

- **On every AI hand-over.** Each `ai.escalation` that moves the lead into Needs Human (section 6, The AI's events): the model's own reasons, W6's `low_confidence`, `max_turns_reached`, and a turn that failed for good (W8: 3 attempts, then Needs Human; `ai_not_configured` and an unusable answer twice included). Nothing else sends one: a take over, a member's move or rejection, a follow-up's `after_last`, a failed step action, or the AI score (which hands nothing over).
- **Queued by the engine** while it processes the event, after the move and before Needs Human's effects pause the conversation (section 3), in the same transaction and under the same locks (the contact shared, the conversation, the lead). Queueing refuses automated sends to a paused conversation, and nothing checks that pause again when the send runs: a take over is what cancels queued automated sends (section 13).
- **At most one per hand-over.** Its key is `holding:<the Needs Human stage entry>` (section 10), so processing the event twice queues it once (P1). An `ai.escalation` that moves nothing (a lead already in Needs Human, a taken-over conversation, an earlier stage entry) sends nothing. A hand back followed by another hand-over is a new Needs Human entry, and sends another.
- **Not queued** (the lead still goes to Needs Human; logged with the code): a contact who has opted out (`contact_opted_out`, W32; also after writing again, as step 2.9b's exception is a member's reply only), or a window with 2 minutes or less left (`window_closed`): it is text only, never a template.
- **How it goes.** Northstar's fixed text, through `ClientMessages` (section 5), from the system (sender\_type `system`: the AI did not write it), naming the lead and its Needs Human entry, with no step. It never waits for review, in either mode (section 9), and quiet hours do not delay it (they are timers', section 8). A business or platform pause holds it at its claim and the resume sends it (section 13); a take over and an opt-out cancel it while it is queued, as any automated send.
- **Withdrawn once it would be untrue.** A holding message not yet sent (pending, held, or waiting for a retry) is cancelled as `stage_changed` when the lead leaves its Needs Human entry (a hand back or a member's move), by the engine's move, and as `member_replied` when a member sends a message in the conversation (a reply from the inbox, an edited send or its resend), in that member's transaction. A send already being attempted is not recalled. One whose window closes before it is sent fails as any text send does (`window_closed_no_template`), a `failed_action` in needs attention (section 10).
- **The text** (approved 20 Dec 2026, used exactly; a change is a new decision, never an edit):
  - English: Thanks for your message. A member of our team will reply to you here.
  - Hindi: आपके संदेश के लिए धन्यवाद। हमारी टीम का कोई सदस्य यहीं आपको जवाब देगा।
- **Its language.** The `language` of the `qualify` step that applied in the stage the lead left (How step 4.3b builds the prompt, above), else the business's `locale`: Hindi when that value is Hindi (How step 4.5c chooses the language, above), English for any other value or none. Since step 4.5c it is Hindi too when the business replies in the client's language and the client's latest text has a Devanagari letter (W5); a business's own text is step 4.11.
- **Recorded.** The send is the record (its action and message). Logs carry the lead, the stage entry, the outcome (`queued` or the code) and the action's ID, never the text.

**How step 4.6b scores a lead** (decided 18 Dec 2026, the 4.6 plan; built in step 4.6b, the rest decided while building, 18 Dec 2026). The `score` step's AI score (section 5) is one model call, its own operation (`AiService.score`, `integration-specs.md` section 6), in the step's `score_lead` action (type `ai.score`). It is no turn: the AI talks to no one, and nothing of it reaches the client.

- **The action** messages no one (no recipient), never waits for review in either mode (section 9), and is not held by the business's or the platform's pause (section 13), as it reaches no client. Its retries are a turn's (section 10); a final failure, `ai_not_configured` included, stops the step, and the needs-attention list offers Retry and Skip (section 10). The lead stays in Scored.
- **The prompt** is the reviewed file `ai-prompts/scoring/1.md` (`prompt_version` `scoring/1`), sent exactly as written, as a turn's is; the data is one JSON object: today's date in the business's timezone, the business's name, the lead's fields (a turn's `known_fields`) and the conversation (a turn's: the last 20 messages, up to 20,000 characters). Never sent: the client's name and phone number, the source, staff notes, an earlier score or band, the FAQ.
- **The answer** is a score, an integer from 0 to 100, and 1 to 5 reasons, each a fixed code, most important first: `clear_needs`, `vague_needs`, `ready_to_book`, `just_browsing`, `engaged`, `disengaged`, `comparing_providers`, `suspicious_content`, `not_a_real_enquiry`. Anything else is unusable.
- **The band:** a score at or above the step's `hot` is `hot`, at or above `warm` `warm`, else `cold`; without `band_thresholds`, hot 75 and warm 50 (section 14).
- **Used once,** under the engine's locks, while the lead is still in the step's stage entry (or in Needs Human, left from it): the lead's `score`, `band` and `score_reasons` in one update that raises its version (P7), and one `lead_score_history` row, unique per action (P1). A result for a stage entry the lead has left is dropped. Once per entry into Scored: later messages do not rescore.
- **Never to the client.** The score, band and reasons go into no message and no turn's data (step 4.3b), and are read only by members who see the lead. Logs carry IDs and the band, never a reason or the score's data.
- **In three parts,** as a turn (step 4.4c). First, in one transaction committed before the model is called: the score already used (P1), the lead and its stage entry, and the request. Then the model call, outside any transaction. Then, in one transaction under the engine's locks (the contact shared, then the conversation, then the lead's row): the same checks again, then the score used. Running any part twice is safe: a score whose row is written is found by its action, so running it again calls nothing and writes nothing; a crash before that commit leaves nothing used, and the next attempt calls the model again.
- **A skip** is the action's success, with its code in the result, so the step finishes: `stale_entry` (the lead has left the step's stage entry, other than for Needs Human), `not_found` (no such lead, or a deleted one) and `already_scored` (P1). A take over and an opt-out do not stop the score, which reaches no one.
- **Recorded.** The action's result holds the outcome (`scored` or a skip's code), the band, the model, the prompt version and the input and output tokens, never the score's reasons; the history row holds the score, band, reasons, model, prompt version, stage entry and action. Logs: `ai.score_applied`, `ai.score_unusable`, `ai.score_failed` and `ai.score_not_used`, with IDs, codes and the band only.

**The score dashboard (step 4.8)** (decided 19 Dec 2026, the 4.8 plan; build-document.md section 11, Lead score). Two reads under `/api/v1`, for admins and staff, each in its own read-only transaction (a write in it is refused by Postgres). They answer with counts, IDs, scores, bands and the fixed reason codes only: never a message's text, a lead's field values, a name or a number. A staff member's figures are those of the leads assigned to them, an admin's the whole business's, and RLS is what narrows them: the queries name no assignee, so a staff member's counts come from `leads_staff_assigned` (and the notes' and messages' own staff policies) alone (P11). Another business's leads are never counted (P9).

- **`GET /dashboards/lead-score?from=&to=`** answers 200 `{"from", "to", "timezone", "leads", "bands", "sources", "notContacted"}`.
  - **The range.** `from` and `to` are dates (`yyyy-MM-dd`) in the business's timezone (`timezone`, its name), both included: the leads created from the start of `from` to the end of `to` there. Without `to`, today there; without `from`, 29 days before `to`, so by default the last 30 days, today included. A date in another form or one that does not exist, `from` after `to`, or a range longer than 366 days is 400 `validation_failed`. The answer repeats the range used.
  - **Which leads.** Every lead created in the range, open or closed, with its band as it is now; a deleted lead never counts. `leads` is their number.
  - **`bands`** `{"hot", "warm", "cold", "junk", "unscored"}`: how many have each band; `unscored` those with none (not scored yet, or a step that was skipped).
  - **`sources`**: one item per origin, always all four in this order, `meta_ad`, `chat_link`, `direct` and `manual`: `{"source", "leads", "scored", "averageScore"}`, `scored` how many have a score and `averageScore` their mean rounded half-up to one decimal, null when none has one. The split by Meta campaign and ad waits for `ad_referrals` (`backend-roadmap.md` step 7.1), and conversion rate by band for paid payments (step 5.5).
  - **`notContacted`** `{"count", "leadIds"}`: the Hot leads no member has contacted, whatever the range: open, not deleted, band `hot`, with no message a member sent in its conversation since the lead was created that reached WhatsApp (`sender_type` `staff`, status `sent`, `delivered` or `read`; a reply belongs to the conversation, not the lead, step 3.5b) and no logged call on it (a `call` note not deleted, section 3). The AI's and the engine's messages are not contact. `count` is how many; `leadIds` the first 50 of them, those created first first.
- **`GET /leads/{leadId}/score-history`** (section 3's table) answers 200 `{"items", "nextCursor"}`: the lead's `lead_score_history` rows, newest first, each `{"id", "score", "band", "reasons", "createdAt"}`. The model and prompt version stay out (they are in the action's result, section 10). A lead the caller cannot see is 404, as its other reads (P9, P11).
- **Indexes** (`data-model.md` section 13): the range's counts and the Hot leads read `leads_score_dashboard`; the history `lead_score_history_by_lead`; a member's messages `messages_staff_by_conversation`; logged calls `notes_by_lead`. A test checks the plans name them.

## 12. WhatsApp messages per stage

Inside the 24-hour customer-service window the system sends free-form messages; outside it, only pre-approved templates, so every timed message below needs a template ready.

| Message | Stage | Usually inside window? | Template needed | Expected category |
| --- | --- | --- | --- | --- |
| Greeting + first question | New | Yes | No | — |
| Qualifying questions | Qualifying | Yes | No | — |
| Qualifying follow-up | Qualifying | Often no | Yes | Utility or marketing (Meta decides) |
| Holding message on the AI's hand-over (step 4.7, section 11) | Needs Human | Yes (the client has just written) | No: text only, nothing sent outside the window | — |
| Quote PDF + Accept / Request Changes | Quoted | Yes | Yes (for resend outside window) | Utility |
| Quote follow-up | Quoted | Often no | Yes | Marketing likely |
| Payment link | Payment pending | Usually | Yes | Utility |
| Payment reminder / fresh link | Payment pending | Often no | Yes | Utility |
| Invoice PDF + booking confirmation | Booked | Often no | Yes | Utility |
| Job reminder (client) | Scheduled | No | Yes | Utility |
| Staff assignment / reminder (to staff) | Scheduled | No | Yes | Utility |
| Balance link + reminders | Balance pending | No | Yes | Utility |
| Final invoice + thank-you | Completed | Maybe | Yes | Utility |
| Review request | Completed | No | Yes | Marketing likely |

**Rules**

- Templates are created per business in their WhatsApp account during onboarding, from Northstar's starter set, in the business's language.
- The sender checks the window at send time; outside it, it switches to the matching template or fails the action with a clear reason. Built in step 2.6a (`integration-specs.md` section 2): the window is read when the send runs and counts as open only while it has more than 2 minutes left; a text message outside it fails as `window_closed_no_template`; a template message is sent inside or outside it. The switch to the matching template is the Phase 3 engine's: a new template send, never a text send turned into one. Built in step 3.5b (section 5): the engine chooses text or template when it queues a step's message, by the window then, and queues the step's template after a text send the window refused (W33).
- Template status (W34; step 2.8c, `integration-specs.md` section 2, Template status from Meta). A send reads its template's status when it runs: approved sends; paused blocks it (section 10) until the template is approved again; rejected, disabled, deleted and archived fail it as `template_rejected`, `template_disabled`, `template_deleted` or `template_archived`; draft and submitted fail it as `template_not_approved`. When Meta changes a template's status, its sends still queued follow at once: paused blocks the pending ones, approved resumes the blocked ones on their schedule, and rejected, disabled, deleted or archived fail the pending, waiting-for-review and paused ones, their messages failed, visible on Failed Actions. A send waiting for review keeps waiting through a pause and is blocked if it runs during one.
- Opt-out (STOP and configured keywords) blocks all automated and promotional messages immediately. From step 2.5 every outbound action to an opted-out contact is refused, replies included (decided 21 Nov 2026), with one exception from step 2.9b (decided 22 Nov 2026, section 13 Opt-out): a staff member's free-text reply inside the 24-hour window the client opens by writing again after opting out.
- Message categories and pricing are set by Meta and can change; record the category returned on template approval. When Meta moves a template to another category (step 3.5b, decided 2 Dec 2026), its sends go on, the change is logged as a WARN, and the template is flagged for the admin with the category it had and when it changed (`message_templates.previous_category`, `category_changed_at`; step 3.8a lists the flag as needing attention, for admins, until one acknowledges that change, section 10). Pricing by category is step 8.4.

## 13. Side flows

Each side flow below has a fixed sequence; the engine follows it the same way for every business, with only policy values configurable.

**Negotiation**

1. Client taps Request Changes or asks for a discount → Negotiating; AI stops pricing talk; staff notified.
2. Staff edits lines or discount → new quote version (v+1); previous version marked Superseded.
3. Discount above limit → admin approval first.
4. New version sent → Quoted. Only the latest sent version can be accepted.

**Payment link expiry**

1. Link expires unpaid → slot released → lead back to Quoted.
2. One message with a fresh link and re-checked slot availability.
3. Payment arrives on an old link after release → availability re-checked; free → Booked; not free → Needs Human to reschedule or refund.

**Duplicate or excess payment:** one ledger entry per Razorpay payment ID; any amount above the due amount is flagged "refund due" for admin.

**Cancellation (after payment)**

1. Client asks to cancel → Needs Human (AI never confirms cancellation).
2. Staff confirms → Cancelled: slot released, calendar events deleted, staff notified, reminders cancelled.
3. Refund amount calculated from the business policy → owner approves → Razorpay refund → ledger + credit note.

**Reschedule**

1. Client asks → staff (or AI, if enabled later) offers open slots.
2. New slot chosen → appointment moved, calendars updated, reminders rescheduled, assignment re-checked.
3. Old slot released. Stage unchanged.

**Staff unavailable / reassignment** (an admin's reassignment of a lead is step 3.9a's, section 3; the steps below are Phase 6's)

1. Leave marked or conflict detected → affected appointments flagged.
2. Only the affected seat is reassigned, automatically, to a free staff member with the skill it needs; none free → the seat stays flagged and an admin is alerted.
3. Both staff notified; calendars moved; client optionally informed; history logged.

**Opt-out**

1. STOP (or configured keyword) → contact opt\_out\_at set.
2. All scheduled outbound timers for that contact cancelled; no further automated messages.
3. Stage unchanged; staff see an Opted out badge. From step 2.5 no outbound action to the contact is allowed at all, transactional replies included, except the staff reply step 2.9b allows (below).

How step 2.5 builds it (decided 21 Nov 2026):

- **What counts.** Only a text message or an interactive reply (button, list or template quick-reply) whose whole text, normalised, equals a keyword. Normalising applies Unicode NFKC, lowercases, removes invisible format characters, turns punctuation and white space into a space, makes runs of space one, and trims; the keyword is normalised the same way, and one that normalises to nothing never matches. "Stop!" and "Opt-out." opt out; "Please don't stop the shoot" does not. Media captions, locations, reactions and every other type never opt out. Keywords: the platform's `stop`, `unsubscribe`, `opt out`, `optout` and `stop promotions` (the label of Meta's marketing opt-out button, a full opt-out until marketing and transactional consent are split), plus the business's own (`tenants.opt_out_keywords`).
- **Checked first,** in the inbound job's one transaction, under the contact's row lock, before anything hands the message on.
- **Effect,** in that same transaction: consent\_state `opted_out` and opt\_out\_at (WhatsApp's timestamp of the message) the first time only; every pending (due, scheduled or waiting for a retry), needs\_review and paused action whose recipient is the contact cancelled with reason `contact_opted_out`; the open lead joined (and linked to the conversation if it had none), its stage unchanged, and no lead ever opened by an opt-out message; the message stored in the conversation as usual; `optout.received` recorded instead of `message.received`, so the engine and the AI never see it as conversation. An attempt already processing cannot be recalled; its next claim is refused.
- **Refused afterwards,** at three points: creating an action for the contact stores it cancelled (`contact_opted_out`) and never queues it; claiming one cancels it without calling its handler; and the database refuses a runnable action for an opted-out recipient (`actions_refuse_opted_out`, NSA01). Every action handler declares whether it messages a contact, and such a type cannot be created without its recipient.
- **Final.** No step can clear an opt-out yet (`contacts_consent_guard`, NSC01); opting back in is a later step.
- **Logs** carry IDs, codes and counts only, never the text or the keyword matched. No confirmation message is sent (none in step 2.6a either; its wording would need approval).
- **A cancelled send** (step 2.6a): its queued message is marked `failed` with `contact_opted_out` in the same transaction as the cancellation, wherever that happens (at creation, at claim, or by the opt-out). A send already processing when the opt-out lands is not recalled; if Meta accepts it, its message stays `sent`.

The one exception, step 2.9b (decided 22 Nov 2026):

- **What is allowed.** A contact who opted out and then writes again may get a reply from a staff member (an admin or staff, through the inbox), and only free text: no template, and nothing from the AI or the system. It is allowed only inside the 24-hour window that message opens, with the sender's 2-minute margin: until 24 hours after the client's latest message (`conversations.last_contact_message_at`), and only while that message is newer than their latest opt-out (`contacts.last_opt_out_at`). Each such reply is audited as `message.sent_after_opt_out`. Consent stays `opted_out`; opting back in is still a later step.
- **What counts as writing again.** Every inbound message but a reaction or a system message (the ones that never open a lead either, step 2.4b). A message in the same second as the latest opt-out does not count (WhatsApp's timestamps are in seconds). The times are WhatsApp's, so a late or redelivered webhook never reorders them.
- **Another opt-out closes it.** `opt_out_at` keeps the first opt-out; `last_opt_out_at` moves forward with every later one. A STOP after the client wrote again cancels a reply still waiting to be sent (as every opt-out cancels the contact's pending actions) and refuses new ones until the client writes again.
- **Checked three times,** as every send is: when the reply is requested (409 `contact_opted_out`, nothing stored), when its action is created and when it is claimed (cancelled with `contact_opted_out` once the window has passed or the client opted out again). The database's backstop (`actions_refuse_opted_out`, NSA01) refuses a runnable action for an opted-out recipient unless it is a `whatsapp.send` of exactly such a message, through the function `northstar.staff_reply_allowed_after_opt_out`, which the app calls too, with the margin. Only the inbound job writes the two times (`contacts_consent_guard`, NSC01; `conversations_inbound_times_guard`, NSV01).

**Take over and hand back** (step 2.9c, decided 22 Nov 2026; the per-conversation kill switch of build-document.md section 15)

1. An admin takes over any conversation of the business, a staff member their assigned ones (through the inbox). Taking over pauses automation for the conversation (`conversations.automation_paused`) and records who and when; a conversation already taken over is left as it is, its first taker and time kept.
2. In the same transaction, the conversation's automated sends not yet sent (from the system or the AI; pending, waiting for review, or paused for auth or a blocked template) are cancelled as `conversation_taken_over` and their messages failed with that code. Staff replies continue, and a send already being attempted is left to finish.
3. While it is taken over, queueing refuses automated sends to the conversation, and the engine (Phase 3) and the AI (Phase 4) do not act on it. Inbound messages, staff replies and timers never hand it back.
4. Only a hand back resumes automation; nothing it cancelled is re-queued. Handing back a conversation that is not taken over changes nothing.
5. Each take over and hand back writes an audit entry (`conversation.taken_over` / `conversation.handed_back`, from and to `automated` and `taken_over`) and, when the conversation's contact has an open lead the member can see, a `staff.action` event on it with its fixed reason (`conversation_taken_over` / `conversation_handed_back`): the engine acts on leads only. From step 3.4a the engine moves that lead to Needs Human on the take over and back to the stage it came from on the hand back, and while the conversation is taken over it records every other event of the lead as `automation_paused` and moves nothing (section 6).

**Pausing the business's automation** (step 3.8c, decided 6 Dec 2026, the 3.8 plan; the per-business kill switch of build-document.md section 15)

1. **Who.** An admin pauses or resumes the business's automation; a staff member may only see whether it is paused. The switch is the business's own (`tenants.automation_paused_at` and `automation_paused_by_membership_id`, set together). Pausing a paused business, or resuming a running one, changes nothing. Each change writes an audit entry on the business (`business.automation_paused` / `business.automation_resumed`, from and to `running` and `paused`).
2. **What goes on.** The engine keeps processing events, exits, member moves and approvals, runs the side stages' effects and starts steps: events are facts (a client's reply, a captured payment, a member's move), and a pause can last days. Queueing an automated send is not refused, so no step stops for it. Inbound messages, staff replies (an edited send and its resend included, as they are a member's message), invite emails, approval reminders and overdue tasks' timers (step 3.9c) go on.
3. **What is held.** Every automated action that messages a client (its handler messages a contact, and it is not a member's message: today a `whatsapp.send` of a message the system or the AI wrote) is held when it is claimed (section 10): paused as blocked `automation_held`, keeping its attempts and the time it was due, and its handler is never called. Consent is checked first, so an opted-out client's send is cancelled, not held (W32). An action waiting for review keeps waiting; once approved it is held at its claim. An attempt already being made when the switch flips is not recalled, as with an opt-out. A held send is cancelled as any paused one is: by an opt-out, a take over, its lead closing or leaving its stage entry. Timers that message the client are held too (section 8).
4. **Resume** releases what was held in the transaction that clears the switch: each held action is pending again at the later of the time it was due and now and queued once (P1), and the held timers are queued, each firing as section 8 says. A held action another transaction has locked at that moment is skipped, and the action sweep (every 30 seconds) releases a running business's held actions, which also catches a claim that read the switch just before a resume committed. A follow-up held across the pause carries the time held forward (section 8). A send released after its retry window has passed fails for good at its first retryable error (`integration-specs.md` section 8, before live traffic).
5. **Not a conversation's switch.** `conversations.automation_paused` stays a take over's and Needs Human's: pausing the business sets no conversation's, and resuming hands nothing back. A taken-over conversation stays taken over when the business resumes.

| Endpoint (under `/api/v1`) | `Idempotency-Key` | Answer |
| --- | --- | --- |
| `GET /business/automation` | — | 200 `{"paused", "pausedAt", "pausedBy", "platformPaused", "heldSends"}` (paused, pausedAt and pausedBy the business's own switch, pausedBy the member's membership ID; platformPaused whether Northstar has paused every business's automation, step 3.8d; heldSends how many actions are held, by either switch); admins and staff |
| `POST /business/automation/pause` | Required | 200 the same, as it is after the pause; 403 `admin_only` for staff |
| `POST /business/automation/resume` | Required | 200 the same, as it is after the resume; 403 `admin_only` for staff |

Neither takes a body, so a key sent again with the same operation is always a repeat (P21): it changes nothing again and answers with the switch as it is then.

**Pausing the platform's automation** (step 3.8d, decided 6 Dec 2026, the 3.8 plan; the platform-wide kill switch of build-document.md section 15)

1. **Who.** Only Northstar pauses or resumes every business's automation at once, never a business: an operator runs the audited SQL function `northstar.set_platform_automation`, which only `app_admin` may execute (`data-model.md` sections 3 and 12). Until 8.3's operator endpoint calls it, `docs/staging-runbook.md` (Pausing all automation) is the procedure: who may run it, the exact commands, and how to check that it took effect. The switch is the platform's one row (`platform_automation.paused_at`); each change records the operator, the reason, the database login and the time in the insert-only `platform_automation_changes`, from and to `running` and `paused`. Pausing a paused platform, or resuming a running one, changes nothing and records nothing.
2. **What it does.** Exactly what the business's switch does (points 2, 3 and 5 above), for every business at once: the engine goes on, and automated client sends are held at their claim and client-facing timers when they fall due, by the same checks. A business is held while either switch is paused (`AutomationSwitch.held`), and the business's own switch and audit are not touched: the platform's pause sets no business's switch, and its resume clears none.
3. **Resume.** The function changes only its own row; it queues nothing. The action sweep (every 30 seconds) releases the held actions of each business that is not paused itself, and the timer sweep (every minute) fires the held timers past their time, each as section 8 says, so everything held is on its way within a minute or two, each once (P1). A business that is still paused itself stays held until its admin resumes it.
4. **Both switches.** A business's admin may pause and resume their own switch while the platform is paused; resuming it then releases nothing, and its held sends go once the platform resumes. The answer's `platformPaused` tells admins and staff why their sends are held while their own switch is running.

## 14. Industry templates

Four templates plus Blank ship in the MVP; each is the same step types in a different order with different defaults, and the business edits its copy.

| Template | Step order | Payment defaults | Notable settings |
| --- | --- | --- | --- |
| Shoot production (Reelrr) | qualify → score → schedule check → quote → payment (advance) → invoice → assign → job (shoot, editing) → delivery → payment (balance) → invoice → review → close | Advance 50%, link expiry 24 h | Questions: event type, date, location, car, deliverables, budget; crew skills |
| Agency | qualify → score → call (discovery) → quote (proposal) → payment (first retainer) → invoice → assign (account manager) → job (onboarding) → close | Full first month | Retainer renews outside MVP; proposal validity 7 days |
| AC / home service | qualify → score → site\_visit → quote → payment (advance) → invoice → assign (technician) → job (service) → payment (balance) → invoice → review → close | Advance 30% | Location zone filter required; visit duration 60 min |
| Coaching | qualify → score → call (counselling) → quote (admission offer) → payment (fee) → invoice → batch\_assign → close | Full fee or first instalment | Batch capacity check before quote |
| Blank | qualify → close | — | Business adds steps |

The advance percentages and durations above are starting defaults, not recommendations for any specific business.

**Default shoot production template** (step 3.2, decided 28 Nov 2026 by the product owner). Northstar's fixed default for `shoot_production`, built only from the defaults this spec and `commercial-rules.md` state: no question wording, catalogue, price, service zone, minimum budget, crew skill or message text. Every business starts on its own copy, and its choices (section 18) are edits to that copy through the admin API (section 16), with no code change. The template's values are editable starting points.

- **How a business gets it.** Creating a workflow with template `shoot_production` (`POST /workflows`, section 16) stores the template's current revision as the new workflow's draft; the admin reviews it, edits it and publishes it like any draft. Nothing is created or published when a business is created: a business has no industry then, and with one workflow per business a workflow it did not want could not be replaced. The other templates start with no draft until each is written.
- **Revisions.** The template is a numbered file in the backend (`workflow-templates/shoot_production/<n>.json`, the highest number current). Every revision is checked against its own format, the one its `schema_version` names (section 15; revision 1 is format v1 and stays so), by a test and when the app starts, so none can be handed out unpublishable. A merged revision is never edited; a change is a new revision. A workflow copies the current revision once, when it is created, and later revisions never change a business's draft or versions; adopting one is the admin's own edit. A later step may add a read of the latest revision and a replacement of the draft allowed only while the draft is still exactly an earlier revision, so an edited draft is never overwritten.
- **Revision 1 holds what format v1 can express without inventing a trigger.** Every stage must be reachable from `new` (section 15), and Scored → Quoted waits for "quote sent" (`action.succeeded`, step 3.5), so the stages after Scored join in later revisions (below).

| Stage | Step and parameters | Timers | Exits | Approval |
| --- | --- | --- | --- | --- |
| `new` New | — | — | → `qualifying` on `message.received`: the first inbound message creates a lead (section 3's "lead created"); a lead entered by hand waits in New until the client writes, and the "AI enabled" guard waits for its setting (step 3.4, section 6) | No |
| `qualifying` Qualifying | `qualify`: `required_fields` service, date, time, location, budget (section 4) | `follow_up` after 4 h and 24 h, counted from the timer's start, 2 attempts (section 8) | → `scored` on `ai.fields_extracted` with `all_required_fields` (section 3) | No |
| `scored` Scored | `score`: hot 75, warm 50 (section 18's starting thresholds); `meta_lead_event` on (section 4) | — | None yet | No |
| `needs_human`, `lost` | — | — | The engine's own moves (section 3) | — |

The document sets `approval_mode` true (section 9: new businesses start in approval mode) and quiet hours 21:00–09:00 (section 8); each stage's approval is section 4's column. Since step 3.7a both approval values are ignored at run time: the business's own mode and section 9's table decide. Since step 3.6a a config's `quiet_hours` is ignored at run time: the business's own setting applies, whose default is the same 21:00–09:00. Qualifying's follow-up runs from step 3.6a; format v1 gives it no message, so its attempts send nothing, visibly (section 8).

Left out, as no value is stated: the qualifying questions' wording (this section names topics only: event type, date, location, car, deliverables, budget), `max_turns`, `language` and `tone` (the business's settings), requirement fields for car and deliverables (not required by section 4), filter rules and with them the Junk stage (minimum budget and service zone, section 18), the catalogue, crew skills and every message text. `meta_conversion_stage` waits for its stage, Payment pending; Cancelled waits for Booked, the only stages it is entered from. The cancellation policy is not part of the workflow: a new business gets `commercial-rules.md` section 7's bands as its default policy, editable (step 5.9).

**How the template grows.** Each step below adds its stages to a new revision; the values are ready now.

| Stage | Values (source) | Joins when |
| --- | --- | --- |
| `quoted` Quoted | `follow_up` after 24 h and 72 h, 2 attempts (section 8). The quote itself goes out from Scored (section 4): Scored gains the steps `schedule` (the availability check) and `quote` (`validity_days` 7, `discount_limit_pct` 10, `commercial-rules.md` section 3), and approval yes | Scored → Quoted on `action.succeeded` `send_quote` (format v2, step 3.5a), once the quote step exists (Phase 5); Accept is told apart from Request Changes by `event.button` (format v2, step 3.4c) |
| `negotiating` Negotiating | `quote` (the revised version, staff-edited) | → Quoted on its `action.succeeded` `send_quote`, once quotes exist (Phase 5) |
| `payment_pending` Payment pending | `payment`: advance, `advance_pct` 50, `link_expiry_hours` 24 (sections 8 and 14); approval yes; `meta_conversion_stage` (section 4); → `booked` on `payment.captured`, → `quoted` on `payment.link_expired` (section 3) | With Quoted; its reminder, expiry and slot-hold timers in step 3.6 |
| `booked` Booked | `invoice` on `payment_captured` (section 4); approval yes | → Scheduled once staff are assigned and calendar events created (the `assign` and `schedule` steps, step 6.6) |
| `cancelled` Cancelled | — | With Booked |
| `scheduled` Scheduled | `schedule`; no approval | → In progress on the job's start (`timer.fired`, step 3.6) or staff marking it started (`event.action` `mark_started`, step 3.4c); job reminders (step 3.6) |
| `in_progress` In progress | `job`: `overdue_after_hours` 4 (section 8); no approval | Staff marking it done (`event.action` `mark_done`) and the amount-due condition (`amount_due`, format v2, step 3.4c; known from Phase 5); `job.tasks` (the `job` step, step 3.9) |
| `balance_pending` Balance pending | `payment`: balance; approval yes; → `completed` on `payment.captured` (section 3) | The amount-due guard (`amount_due`, step 3.4c; known from Phase 5); balance reminders (step 3.6) |
| `completed` Completed | `close`: `send_purchase_event` on (section 4); no approval | With In progress |
| `junk` Junk | — | With the business's first filter rule (onboarding) |

Format v1 gives a stage one step, but section 4 runs several on some stages: the score, the availability check and the quote on Scored (the quote is sent from the stage its send moves the lead out of, section 4), the invoice and assignment on Booked, the final invoice, review request (24 h after completion, section 8) and close on Completed; and delivery (after the job, before the balance) has no stage of its own. Format v2 (step 3.4c, section 15) gives a stage an ordered list of steps, which step 3.5a runs, so the revisions that add those stages are written in format v2. None is added yet (decided 2 Dec 2026, the 3.5 plan): Quoted is entered only once the quote is sent, which waits for Phase 5's quote step, so every stage after Scored is either unreachable or would wait there. `backend-roadmap.md` step 3.5c lists what each stage waits for, and step 5.3 adds the next revision.

## 15. Workflow configuration

The whole workflow is one validated JSON document per version; this abbreviated example shows the shape the engine and the editor share, and passes format v1 (below).

```json
{
  "schema_version": 1,
  "template": "shoot_production",
  "approval_mode": true,
  "meta_conversion_stage": "payment_pending",
  "quiet_hours": {"start": "21:00", "end": "09:00"},
  "stages": [
    {
      "key": "new",
      "name": "New",
      "exits": [{"to": "qualifying", "on": "message.received"}]
    },
    {
      "key": "qualifying",
      "name": "Qualifying",
      "step": "qualify",
      "params": {
        "questions": ["What is the event?", "Date and time?", "Location?", "Which car?", "What deliverables do you need?", "Your budget?"],
        "required_fields": ["service", "date", "time", "location", "budget"],
        "max_turns": 12
      },
      "timers": [{"type": "follow_up", "after_hours": [4, 24], "max_attempts": 2}],
      "exits": [{"to": "scored", "on": "ai.fields_extracted", "if": {"all_required_fields": true}}]
    },
    {
      "key": "scored",
      "name": "Scored",
      "step": "score",
      "params": {"band_thresholds": {"hot": 75, "warm": 50}, "meta_lead_event": true},
      "exits": [{"to": "quoted", "on": "staff.action"}]
    },
    {
      "key": "quoted",
      "name": "Quoted",
      "step": "quote",
      "exits": [{"to": "payment_pending", "on": "button.clicked"}]
    },
    {
      "key": "payment_pending",
      "name": "Payment pending",
      "step": "payment",
      "params": {"kind": "advance", "advance_pct": 50, "link_expiry_hours": 24},
      "approval": true,
      "exits": [
        {"to": "booked", "on": "payment.captured"},
        {"to": "quoted", "on": "payment.link_expired"}
      ]
    },
    {"key": "booked", "name": "Booked", "step": "invoice", "params": {"on": "payment_captured"}},
    {"key": "junk"},
    {"key": "needs_human"}
  ],
  "filter_rules": [{"id": "min_budget", "if": {"lt": ["budget", 1500000]}, "then": "junk", "reason": "Below minimum budget"}]
}
```

The example is abbreviated and its triggers are illustrative. How New moves to Qualifying is step 3.4's. Scored moves on a staff action only because v1 has no way to say "when the quote is sent": format v2 does since step 3.5a, with `{"to": "quoted", "on": "action.succeeded", "action": "send_quote"}` from a Scored whose steps include `quote` (section 4; the format v2 example below), and v1 refuses both (`event_unknown`, `action_unknown`). Its values are illustrative: Northstar's default `shoot_production` template is section 14's (step 3.2).

Published as version 3 of a workflow, the stored document also carries `"workflow_id"` (the workflow's UUID) and `"version": 3`, which publishing writes (section 16); a draft never contains them.

**Format v1** (step 3.1, decided 27 Nov 2026). The backend checks every draft save and every publish with the same rules (`ConfigFormatV1` in the `workflow` module). The JSON Schema the editor validates against is generated from those rules when the editor is built, so the two cannot disagree. Every member not listed here is refused, at every level, step parameters included.

| Object | Members (✱ required) |
| --- | --- |
| Document | `schema_version`✱: the integer 1. `template`: the industry template (section 14), one of `shoot_production`, `agency`, `ac_home_service`, `coaching` and `blank`, and the workflow's own. `approval_mode`: a boolean; ignored at run time since step 3.7a, as the business's own setting is the only one (section 9). `meta_conversion_stage`: a stage key. `quiet_hours`: `{"start"✱, "end"✱}`, 24-hour `HH:MM`, start and end different; ignored at run time since step 3.6a, as the business's own setting is the only one (section 8). `stages`✱: a non-empty list. `filter_rules`, `step_conditions`: lists (section 7). `workflow_id`, `version`: written by publishing only |
| Stage | `key`✱: 1–50 lowercase letters, digits and `_`, starting with a letter; unique. `name`: 1–60 characters, not blank; required except on the reserved stages. `step`: a step type (section 5). `params`: that step's parameters (below), only with a `step`. `timers`, `exits`: lists. `approval`: a boolean; ignored at run time since step 3.7a, as the business's own `approval_mode` decides (section 9) |
| Exit | `to`✱: a declared stage, not the exit's own. `on`✱: an event of section 6 except `optout.received` (an opt-out never changes stage, section 3) and `lead.created`, `action.succeeded` and `action.failed` (added in steps 3.4a and 3.5a; format v2 accepts `lead.created` and `action.succeeded`). `if`: a condition (section 7). `action`: no action names exist in v1, so any value is refused (step 3.5) |
| Timer | `type`✱: `follow_up` (section 8's other timers arrive with their steps, step 3.6); at most one of a type per stage. `after_hours`✱: a non-empty, strictly increasing list of positive integers. `max_attempts`✱: an integer from 1 to the number of `after_hours`. The hours count from the timer's start; a follow-up starts on entering the stage and again after each client message there (section 8, step 3.6a) |
| Filter rule | `id`✱: in stage-key form; unique. `if`✱: a condition. `then`✱: `junk`, which must be a declared stage. `reason`✱: 1–200 characters, not blank. Filter rules need a stage whose step is `score`; there is no `rules` parameter (section 5's `rules[]` are these, decided 18 Dec 2026) |
| Step condition | `step`✱: a step type some stage uses, or `payment.<kind>` for a payment stage of that kind. Exactly one of `enabled_if` and `skip_if`: a condition |

**Stages.** Every config has `new`, where every lead starts (step 2.4b), and `needs_human`, where the engine can send any lead (a take over, an AI escalation, a failed action, section 16's unmappable stages). Six keys are reserved, with fixed meanings and default names used when `name` is omitted; a business may rename them: `needs_human` (Needs Human), `negotiating` (Negotiating), `junk` (Junk), `lost` (Lost), `cancelled` (Cancelled) and `completed` (Completed). `junk`, `lost`, `completed` and `cancelled` close a lead (section 3; Cancelled since step 3.3). The list order is the stage order. A stage may have no exits.

**Reachability.** Every stage must be reachable from `new`, through exits' `to`, filter rules' `then` (from the stage whose step is `score`) and the engine's own moves from any open stage to `needs_human`, `lost` and `cancelled` (section 3). Needs Human's way back to the previous stage is the engine's and is not written as an exit.

**Step parameters.** Section 5's key parameters are the complete list for v1. Every number is an integer.

| Step | Parameters |
| --- | --- |
| `qualify` | `questions`: texts of 1–500 characters. `required_fields`: distinct lead fields (section 7). `max_turns` ≥ 1. `language`: 1–35 characters. `tone`: 1–200 characters |
| `score` | `band_thresholds`: `{"hot"✱, "warm"✱}`, each 0–100, hot above warm. `meta_lead_event`: a boolean |
| `call` | `duration_min` ≥ 1. `staff_skill`: 1–50 characters. `calendar_required`: a boolean |
| `site_visit` | `duration_min` ≥ 1. `staff_skill`: 1–50 characters. `location_required`: a boolean |
| `quote` | `validity_days` ≥ 1. `discount_limit_pct`: 0–100 |
| `payment` | `kind`✱: `advance`, `full`, `balance` or `fee`. `advance_pct`: 1–100, required with `advance` and allowed only with it. `link_expiry_hours` ≥ 1 |
| `invoice` | `on`: `payment_captured` or `manual` |
| `schedule` | `duration_min` ≥ 1. `buffer_min` ≥ 0 |
| `assign` | `strategy`: `least_busy`, `round_robin` or `skill_match`. `required_skill`: 1–50 characters |
| `job` | `overdue_after_hours` ≥ 1 |
| `batch_assign` | `capacity` ≥ 1 |
| `delivery` | `requires_approval`: a boolean |
| `review_request` | `delay_hours` ≥ 0; 24 when absent (section 8, step 3.6c) |
| `close` | `send_purchase_event`: a boolean (it does nothing until step 7.3 builds the Purchase event, section 5) |

Not in v1, until the step that builds each executor defines its shape: `catalogue_filter`, `job.tasks`, `batch_assign.batches`, `invoice.template_id`, `schedule.slot_hold` and `calendars`, and `delivery.link_field`; and `approval` as a parameter, as it is the stage's. No WhatsApp message template is named in v1: format v2's `message` (step 3.5b) names one, and the timed messages of step 3.6 will, and publishing checks each against the business's `message_templates`. Text lengths count characters (Unicode code points). `review_request.review_url` is left out for good (step 3.6c): a review link is part of the step's own message.

**Format v2** (step 3.4c, decided 29 Nov 2026, the 3.4 plan; `ConfigFormatV2`, with `ConfigFormatV1`'s tables for the rest). Format v1 with three changes: a stage's steps as a list, exits on `lead.created`, and conditions that read more fields. Everything not listed here is as in v1, problems and their paths included.

| Object | Change from v1 |
| --- | --- |
| Document | `schema_version`✱: the integer 2 |
| Stage | `steps`: an ordered list of at most 10 steps (section 5), replacing `step` and `params`, which v2 does not have. A stage may have none |
| Step | `type`✱: a step type (section 5), at most once in a stage (`step_duplicate`). `params`: that type's parameters, exactly as v1's table, a payment's `kind` and an advance's `advance_pct` required as there, and on `close` and `review_request` also `message` (step 3.5b, below), and on `job` also `tasks` (step 3.9c, below) |
| Timer | also `message`, `after_last`, `after_last_hours` and `after_last_task` on a `follow_up` (steps 3.6b and 3.9c, below) |
| Exit | `on`✱: also `lead.created` and `action.succeeded` (section 6); `action.failed` is `event_not_allowed`. `if`: a condition of format v2 (section 7): it may also read `amount_due` and its own event's fields. `action` (step 3.5a): required with `on` `action.succeeded` and allowed only with it (`value_invalid`), naming an action of a step in the exit's own stage (section 5's action names; any other is `action_unknown`), as the action runs in the stage it moves the lead out of (section 4) |

- **Steps.** Steps run in list order (section 5; step 3.5). A list of more than 10 is `value_invalid` at the list, and its steps are still checked one by one.
- **What reads a stage's step reads its steps.** Filter rules need a stage with a `score` step, and lead to Junk from every such stage (reachability as v1); `all_required_fields` is allowed in an exit of a stage whose `qualify` step has `required_fields`; a step condition's `step` names a type some stage's steps use, or `payment.<kind>` for a payment step of that kind.
- **Conditions** outside exits (filter rules, step conditions) may read `amount_due` but no event field.
- **Exits on a step's action.** `{"to": "quoted", "on": "action.succeeded", "action": "send_quote"}` in Scored, whose steps include `quote`: the quote exit section 15's format v1 example could not write.
- **A follow-up's message and what follows its last attempt** (step 3.6b, decided 3 Dec 2026; section 8 says how they run). A `follow_up` timer may have `message`, with exactly a step message's shape, limits and template lookup (below; its template's path is under the timer). `after_last`: `none`, `lost`, `needs_human` or (step 3.9c) `task`; `none` when absent. `after_last_hours`: an integer, required with `lost`, `needs_human` and `task` (`field_required`) and allowed only with them (`value_invalid`), greater than the hours of the follow-up's last attempt, `after_hours[max_attempts]` (`value_invalid`), and counted from its start like them. `lost` needs the config's `lost` stage (`stage_unknown` at `after_last`). Format v1 has none of the three (`field_unknown`).
- **A job's tasks and a follow-up's task** (step 3.9c, decided 8 and 9 Dec 2026; sections 3, 5 and 8 say how they run). `tasks` on a `job` step: a list of 1 to 20 tasks (an empty list, or more than 20, is `value_invalid` at the list, and its tasks are still checked one by one). `after_last_task` on a `follow_up`: one task, required with `after_last` `task` (`field_required`) and allowed only with it (`value_invalid`). A task is `{"title"✱, "due_after_hours"}`: `title` 1 to 200 characters with no control characters, a line break included (`value_invalid`), the business's own words, as a member's task title is (section 3); `due_after_hours` an integer from 0 to 8,760 (a year), counted from the job step's start or the final firing; absent, the task has no due time and is never overdue. A task with any other member is `field_unknown`. Since step 3.9c the `job` step creates no action, so an exit's `action` `open_tasks` is `action_unknown`. Format v1 has none of these (`field_unknown`), and its `job` step opens no task.
- **Notices** (step 3.6b, decided 3 Dec 2026). What publishing accepts but the admin should know about is a notice, `{"path", "code"}` like a problem, and never refuses anything. Saving a draft, validating and publishing answer with them (section 16). In format v2, `quiet_hours` is `quiet_hours_ignored` at `$.quiet_hours`: it is valid, and ignored at run time, as the business's own setting applies (section 8). Likewise (step 3.7a) `approval_mode` is `approval_ignored` at `$.approval_mode`, and each stage's `approval` at its own path (`$.stages[n].approval`), as the business's own mode and section 9's table decide (section 9). Notices come in document order. Format v1 reports nothing, so the default template's revision 1 stays as it is.
- **A step's message** (step 3.5b, decided 2 Dec 2026; section 5 says how it is sent). `message` on a `close` or `review_request` step: `{"text", "template": {"name"✱, "language"✱, "values" | "named_values"}}`, with at least one of `text` and `template` (neither is `field_required` at `text`). `text`: 1–4,096 characters, Meta's limit for a text message. `name`: 1–512 characters and `language`: 1–16, as `message_templates` stores them. `values`: a list of at most 100 texts of 1–4,096 characters, for `{{1}}` ... `{{n}}` in order; `named_values`: an object of at most 100 members, each named 1–64 lowercase letters and underscores (Meta's rule for a named parameter) with a text of 1–4,096 characters; at most one of the two (both is `value_invalid` at the template), and neither for a template without variables. Every value is literal text the business wrote: nothing is filled in from the lead yet. Draft saves, validation and publishing also look up each template among the business's own: one of that name and language that the business does not have, or that Meta deleted, is `message_template_unknown` at the template (warnings on a draft, refusing a publish, like every problem). Its status is not checked then, as Meta may approve it later: the send reads it when it runs (W34). Whether the values match the template's variables is checked when the message is queued, as Meta may change a template's body after publishing (section 5).

**Which format applies.** Each document is checked against the format its own `schema_version` names, at every draft save and publish, and is run by it: a version in format v1 stays valid and runnable after the business publishes one in format v2, and its leads keep its rules (W36). A document whose `schema_version` is missing or not 1 or 2 is reported as such and the rest is checked as format v1. Northstar's default templates are checked the same way (section 14). The engine runs versions in format v1 and v2; any other is unsupported (section 3).

```json
{
  "schema_version": 2,
  "template": "shoot_production",
  "stages": [
    {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "lead.created"}, {"to": "qualifying", "on": "message.received"}]},
    {
      "key": "qualifying",
      "name": "Qualifying",
      "steps": [{"type": "qualify", "params": {"required_fields": ["service", "date", "time", "location", "budget"]}}],
      "exits": [{"to": "scored", "on": "ai.fields_extracted", "if": {"all_required_fields": true}}]
    },
    {
      "key": "scored",
      "name": "Scored",
      "steps": [{"type": "score"}, {"type": "schedule"}, {"type": "quote", "params": {"validity_days": 7}}],
      "approval": true,
      "exits": [{"to": "quoted", "on": "action.succeeded", "action": "send_quote"}]
    },
    {
      "key": "quoted",
      "name": "Quoted",
      "exits": [
        {"to": "payment_pending", "on": "button.clicked", "if": {"eq": ["event.button", "accept"]}},
        {"to": "negotiating", "on": "button.clicked", "if": {"eq": ["event.button", "request_changes"]}}
      ]
    },
    {"key": "negotiating", "exits": [{"to": "quoted", "on": "staff.action"}]},
    {
      "key": "payment_pending",
      "name": "Payment pending",
      "steps": [{"type": "payment", "params": {"kind": "advance", "advance_pct": 50, "link_expiry_hours": 24}}],
      "exits": [{"to": "booked", "on": "payment.captured"}]
    },
    {"key": "booked", "name": "Booked", "steps": [{"type": "invoice", "params": {"on": "payment_captured"}}, {"type": "assign"}]},
    {"key": "needs_human"}
  ]
}
```

Like the format v1 example, it is abbreviated and its triggers are illustrative, and it passes format v2. Scored runs the score, the availability check and the quote, and moves to Quoted when the quote is sent (section 4). Its values are section 14's and `commercial-rules.md`'s defaults.

**Problems.** Validation reports every problem at once, each as `{"path", "code"}`, in document order: at most 500, then one `too_many_problems` at `$`. The path starts at `$`, the document, with `.name` for a member whose name is letters, digits and `_` not starting with a digit, `['name']` for any other (with `\` and `'` escaped), and `[n]` for a list item, counted from 0; a missing member's path names it. At publish the document is the stored draft, whose members the database keeps in its own order.

| Code | Meaning |
| --- | --- |
| `json_invalid` | Not JSON, or JSON the database cannot store: U+0000, a lone surrogate, a number of more than 1,000 digits |
| `json_member_duplicate` | An object names a member twice |
| `config_too_large` | More than 256 KB (262,144 bytes) of UTF-8 text |
| `config_not_object` | The document is not a JSON object |
| `schema_version_unsupported` | `schema_version` is an integer other than 1 or 2 |
| `field_required` | A required member is missing |
| `field_unknown` | A member the format does not have (also `params` without a `step`; `steps` in v1; `step` and `params` on a stage in v2) |
| `field_server_set` | `workflow_id` or `version` in a draft |
| `type_invalid` | The wrong JSON type: null included, and a fraction where an integer belongs |
| `value_invalid` | The right type but not allowed: its form, length or range; an order (`after_hours`, hot above warm); an exit to its own stage; a filter rule's `then` other than `junk`; filter rules without a score stage; both `enabled_if` and `skip_if`; a `template` other than the workflow's; more than 10 steps in a stage (v2) |
| `stage_new_missing` | No stage `new` |
| `stage_needs_human_missing` | No stage `needs_human` |
| `stage_key_duplicate` | A stage key used by an earlier stage |
| `stage_unknown` | A reference to an undeclared stage: an exit's `to`, a filter rule's `then`, `meta_conversion_stage` |
| `stage_unreachable` | A stage `new` cannot reach (not checked when `new` is missing) |
| `step_unknown` | Not a step type, or a step condition naming a step no stage uses |
| `step_duplicate` | A step type the stage already has (v2) |
| `event_unknown` | Not an event of section 6 (in v1, `lead.created`, `action.succeeded` and `action.failed` too) |
| `event_not_allowed` | `optout.received` as an exit's trigger, and in v2 `action.failed` |
| `action_unknown` | An exit's `action`: any in v1; in v2 one that no step of the exit's own stage creates |
| `template_unknown` | Not one of the five industry templates |
| `message_template_unknown` | A step message's WhatsApp template: no template of the business has that name and language, or Meta deleted it (v2, step 3.5b) |
| `timer_type_unknown` | Not `follow_up` |
| `timer_duplicate` | A second timer of one type in a stage |
| `condition_operator_unknown` | Not an operator of section 7 |
| `condition_field_unknown` | Not a field of section 7 in the config's format (`amount_due` and `event.<field>` in v1), an event field outside an exit or one its `on` event does not carry, or a workspace setting (none exist yet) |
| `condition_invalid` | Malformed: not exactly one operator, the wrong operands or values (an event field's value not in its list), deeper than 10 levels, `all_required_fields` outside an exit of a stage with `required_fields` |
| `filter_rule_id_duplicate` | A filter rule ID used by an earlier rule |

**Drafts may be incomplete.** An admin builds a workflow a stage at a time, so saving a draft stores it and returns its problems as warnings; only the first four codes refuse a save. Publishing refuses on any problem. Validation is not retroactive: a version published before step 3.1 stays as it is, and its leads keep it (W36).

## 16. Versioning and migration

Publishing creates a new immutable version; existing leads stay on their version unless an admin migrates them explicitly.

- **Draft → Publish:** edits happen on a draft; publish validates the schema, creates version n+1 and makes it the default for new leads.
- **Existing leads:** keep running on the version they started with, including its timers. Approval follows the business's own setting, whatever the version says (section 9, step 3.7a).
- **Migration:** admin selects leads (or all leads in given stages) and a target version; the engine maps each lead's stage by stage key; any lead whose stage no longer exists goes to Needs Human with a note. Migration is logged per lead. Since step 3.11 a lead whose stage the target does not declare is refused and left untouched, never sent to Needs Human or any guessed stage (decided 10 Dec 2026, the 3.11 plan; below).
- **Rollback:** an older version can be re-published as the newest version; nothing is deleted.
- **Setting changes outside the workflow** (catalogue prices, GST details, staff list) apply immediately and are not versioned, except that a quote already sent keeps its own prices.

How step 3.1 builds publishing (decided 27 Nov 2026; the format is section 15):

- **One workflow per business** for MVP (`data-model.md` section 15). Creating a second is refused (409 `workflow_exists`), and so is publishing while another workflow of the business is published (409 `another_workflow_published`, for rows made outside the service). The workflow service enforces both under a per-business transaction advisory lock; there is no database constraint, so allowing several later is a service change. A new workflow names its industry template (section 14), and its name is 1–100 characters. One created from `shoot_production` starts with that template's current revision as its draft (step 3.2, section 14); the others start with none.
- **Only admins and the system actor** create, edit and publish workflows (staff: 403 `admin_only`); the database's restrictive policies back it (`data-model.md` section 12). Another business's workflow is a 404.
- **Drafts** live in `workflows.draft_config`. Saving one stores it as sent and returns its problems as warnings, with the draft's hash (SHA-256 of the stored JSON text).
- **Publish** takes the hash of the draft the admin reviewed: a different one is 409 `draft_changed`, no draft 409 `draft_missing`. It validates the stored draft, and any problem is 422 `workflow_config_invalid` with every problem (`details.problems`). Then, in one transaction: version n+1 is inserted with `workflow_id` and `version` written into its document, published by the admin's own membership (none for the system actor); the workflow's current version moves to it; and the audit entry `workflow.published` is written. Leads are not touched: new leads take the new current version, existing ones keep theirs (W36). The draft stays as the starting point for the next edit, and publishing an unchanged draft again makes another version.
- **Immutable in the database**, for every role, the owner included: a published version is never updated, deleted or truncated (NSW01); a workflow's current version, once set, never becomes null again and moves only to that workflow's newest version (NSW02), so a rollback is always a re-publish; and a lead's `workflow_version_id` never changes (NSL01) until migration (step 3.11) allows an admin's explicit move; since step 3.11 it changes only by an admin's migration to its workflow's current version (below).

The admin API (step 3.1b, decided 27 Nov 2026), under `/api/v1`, for admins only: staff get 403 `admin_only` before the Idempotency-Key or a config is looked at (a JSON request body that does not parse is a 400 first, as on every endpoint), and another business's workflow is a 404, exactly like a missing one (P9).

| Method and path | Idempotency-Key | Body | Answer |
| --- | --- | --- | --- |
| `GET /workflows` | — | — | 200 `{"items": [...]}`: the business's workflows (at most one in MVP), each without its draft |
| `POST /workflows` | Required | `{"name", "template"}` | 201 the workflow, with `Location` (for `shoot_production` its draft is the template's current revision, step 3.2; for the others there is none); 409 `workflow_exists`; 422 `workflow_name_invalid`, `template_unknown` |
| `GET /workflows/{workflowId}` | — | — | 200 the workflow with its draft |
| `PUT /workflows/{workflowId}/draft` | Required | The config itself | 200 `{"draftHash", "warnings", "notices"}`; 422 `workflow_config_invalid` for a draft that cannot be stored |
| `POST /workflows/{workflowId}/validate` | — | The config itself | 200 `{"problems", "notices"}`, even for text that is not JSON; nothing is stored |
| `POST /workflows/{workflowId}/publish` | Required | `{"draftHash"}` | 201 the version, with `Location`; 409 `draft_changed`, `draft_missing`, `another_workflow_published`; 422 `workflow_config_invalid` with every problem |
| `GET /workflows/{workflowId}/versions/{version}` | — | — | 200 the published version |
| `POST /workflows/{workflowId}/versions/{version}/republish` | Required | — | 201 the new version, with `Location` (step 3.11: a rollback); 409 `another_workflow_published`; 422 `workflow_config_invalid` with every problem |
| `POST /workflows/{workflowId}/migrations` | Required | `{"targetVersion", "leadIds"}` or `{"targetVersion", "stages"}` | 200 the migration's answer (step 3.11, below); 409 `target_not_current` |

- **A workflow** is `id`, `name`, `template`, `currentVersionId`, `currentVersion`, `draft`, `draftHash`, `createdAt` and `updatedAt`; **a version** is `id`, `workflowId`, `version`, `config`, `publishedBy`, `publishedAt` and `notices` (step 3.6b: its config's, also when a version is read). Drafts and configs are the JSON exactly as stored; problems, warnings and notices are `[{"path", "code"}]` (section 15), and a refusal carries the problems in `details.problems`. Notices never refuse anything (section 15).
- **Config bodies** are the config itself, read as sent and never by the app's strict mapper, so a member named twice is reported rather than silently dropped. They are JSON (else 415), at most 256 KB, read no further (more is 422 `workflow_config_invalid` with `config_too_large`), and UTF-8 (else `json_invalid`); those two answers depend only on the bytes, so they are the same for every workflow ID. Every other problem comes after the workflow is found.
- **Idempotency-Key** on the writes (P21; a migration's is below): required (400 `idempotency_key_required` or `idempotency_key_invalid`, after the admin check) and stored in `request_keys` (`data-model.md` section 3), per member and operation, in the transaction that does the write, so a write that fails keeps no key. A repeat answers 200: a create with the workflow as it is now, a publish with the version it made (never a second one), and a draft save with its first answer recomputed from the same body, without saving it again, so a late retry never overwrites a newer draft. The same key with another request is 422 `idempotency_key_reused`.

How step 3.11 builds migration and rollback (decided 10 Dec 2026, the 3.11 plan; W36):

- **Leads keep their version.** Publishing touches no lead. A lead's `workflow_version_id` changes only by an admin's migration, only for an open lead that is not deleted, and only to the current version of the lead's own workflow; the database refuses any other change, through every role, the owner included (`data-model.md` section 6, NSL01).
- **A migration** is `POST /workflows/{workflowId}/migrations`, for admins only (staff: 403 `admin_only`, before the key; another business's workflow is a 404). Its body names `targetVersion`, the version number of the workflow's current version (any other, or a workflow never published, is 409 `target_not_current`, so a publish meanwhile never changes the target silently), and exactly one of `leadIds`, 1 to 100 distinct lead IDs, and `stages`, 1 to 20 distinct stage keys, which selects the open leads in those stages that are not on the target, at most 100, in ID order (else 400 `validation_failed`). Only open leads of this workflow move; closed and deleted leads keep their version as history.
- **Each lead on its own.** Every lead is migrated in its own transaction, under the engine's per-lead processing lock and section 6's lock order (the lead's contact shared, its conversation, the lead, then its old stage entry's timers and actions), so a lead's failure never undoes another's and the request never holds more than one lead's locks. Each lead's outcome is one of: `migrated`; `already_on_target`; `not_found` (missing, deleted, on another workflow, or another business's: the same answer, P9); `lead_closed`; `in_needs_human` (its hand back would restore a stage entry of the old version: a member hands it back or moves it first); `stage_missing` (the target does not declare the lead's stage: the lead is left untouched, never sent to a guessed stage); and `failed` (anything unexpected: that lead's transaction is rolled back, the lead is untouched and the failure is logged, and the next lead goes on).
- **A migrated lead** moves to the target version and its `version` goes up (P7). It gets a new stage entry in the same stage (`stage_entered_at` is the migration's time), with a `stage_changed` timeline row of kind `migrated` (from and to the same stage; data adds `from_workflow_version_id`; the admin as actor; trigger `staff.action`, referencing its event) and the audit entry `lead.migrated` (from the old version ID to the new one). In the same transaction its old entry's timers are cancelled (`migrated`) and its actions waiting for review are cancelled (`migrated`); sends already queued or running finish, and their results belong to the old entry (`stale_entry`, section 6). The target stage's steps are recorded as skipped (`migrated`, section 5) and never run for the new entry, so a migration never messages the client by itself. Open tasks and their overdue timers stay as they are: they belong to the task, not the stage entry. A `staff.action` event `migrate` (outcome `member_move`) lets the engine start the new entry's timers, so a follow-up starts again from the migration. Later stages run on the target version.
- **The answer** is 200 `{"migrationId", "targetVersion", "leads", "remaining"}`: `leads` is each lead's `{"leadId", "outcome"}`, in the order sent (`leadIds`) or in ID order (`stages`), and `remaining` the open leads in the named stages still not on the target afterwards (0 for `leadIds`), so the admin sends the request again for the rest.
- **Idempotency-Key** (P21): required (400 `idempotency_key_required` or `idempotency_key_invalid`, after the admin check), and looked at first: a repeat of the same request answers 200 with its stored answer, without migrating anything again, and the same key with another request is 422 `idempotency_key_reused`. The key is stored with the final answer (`workflow_migrations`, `data-model.md` section 6) once every lead is done, so a request that stops midway stores nothing: sent again, it runs again, and the leads it already moved answer `already_on_target`.
- **A rollback** is `POST /workflows/{workflowId}/versions/{version}/republish`, for admins only, with an Idempotency-Key (P21, as a publish's: a repeat answers 200 with the version it made). It publishes the older version's document as the workflow's newest version n+1, with its `workflow_id` and `version` written again, validated as any publish is (422 `workflow_config_invalid` with every problem, as the rules may have changed since), and makes it current, in one transaction, under the same checks as a publish (409 `another_workflow_published`). The draft is left as it is. The audit entry is `workflow.published` with the reason `republished`, its from and to the IDs of the version re-published from and the version made. No lead moves: leads keep their version until an admin migrates them (W36).

## 17. Test scenarios

Each scenario becomes an automated end-to-end test on staging with a test WhatsApp number and Razorpay test mode. Most need Phases 4–7 and the frontend, so those staging runs wait for them, and Phase 3's backend gate is `backend-roadmap.md`'s (decided 11 Dec 2026, step 3.12).

Since step 3.12 the backend runs what Phase 3 can of these on the default template's revision 1 (section 14) with fake providers, in `ShootProductionEndToEndTests`: STOP received; Workflow v2 published; Two businesses run the same scenario; and in part No reply in Qualifying (two follow-ups; revision 1 has no message and no `after_last`, and a staff task after the last has no field) and AI low confidence (a take over and its hand back; the AI's own hand off on its third unclear answer is `ConversationTurnsTests`' W6, step 4.4c). Since step 4.4c the AI is no longer stood in for: the test scripts its turns on the AI's fake (`FakeAiService`), and the `qualify` step and its turns drive Qualifying → Scored. Since step 4.6a it also runs Lead fails budget rule → Junk with rule ID and reason; staff restores it, on the template with a test minimum budget added as an admin's edit.

- [ ] Happy path: new lead → all 10 stages → Completed, with 50% advance and balance
- [ ] Full payment upfront: Balance pending skipped
- [ ] Lead fails budget rule → Junk with rule ID and reason; staff restores it
- [ ] AI low confidence → Needs Human; staff hands back; flow resumes at the same stage
- [ ] No reply in Qualifying: 2 follow-ups, then staff task
- [ ] Request Changes → Negotiating → v2 sent → v1 can no longer be accepted
- [ ] Discount above limit blocked until admin approves
- [ ] Payment link expires → slot released → fresh link → paid → Booked
- [ ] Payment on expired link after slot taken → Needs Human
- [ ] Same Razorpay webhook sent 3 times → one ledger entry, one invoice
- [ ] Overpayment → refund-due flag
- [ ] No staff free at requested slot → Needs Human, no quote sent
- [ ] Assigned staff marked on leave → appointment flagged and reassigned
- [ ] Cancellation after payment → refund per policy with owner approval → credit note
- [ ] Reschedule → calendars and reminders move; stage unchanged
- [ ] STOP received → all pending timers cancelled; no further automated sends
- [ ] Message due outside 24-hour window → template used
- [ ] Approval mode: quote waits in Needs Review; approve, edit and reject paths
- [ ] Step switched off (site visit) → workflow skips it cleanly
- [ ] Workflow v2 published → in-flight leads stay on v1; migration moves selected leads
- [ ] Google Calendar down → booking still recorded; events created after reconnect
- [ ] Two businesses run the same scenario in parallel → no data crosses tenants

## 18. What each business sets

Northstar is a general product, so none of these is a question for one client or a value in the code. Each business sets them for itself during onboarding and changes them later. The starting values are editable starting points, and a business that changes nothing runs on them.

| Setting | Where it is set | Starting value (editable) |
| --- | --- | --- |
| Qualifying questions, and which fields are required | `qualify` step | Required: service, date, time, location, budget; no question wording |
| Filter rules, such as a minimum budget or a service zone | Workflow | None |
| Score thresholds for Hot and Warm | `score` step | 75 and 50 |
| Advance percentage and payment link expiry | `payment` step | 50% and 24 h in the shoot production template; section 14 has the others |
| Duration, crew, buffer, notice, booking horizon and reminder times | `schedule`, `call` or `site_visit` step | Section 5, Scheduling settings |
| Working hours, slot hold, slot interval, alternatives offered, whole or short crew | Business | Section 5, Scheduling settings |
| Skills | Each member | None |
| Tasks of a job, each with its own due time | `job` step | None |
| Whether delivery waits for the balance | Workflow | Not built: decided with delivery (Phase 5), as a setting |
| Quiet hours | Business | 21:00–09:00 |
| Cancellation and refund policy | Business | `commercial-rules.md` section 7 |
| Approval mode | Business | On. Which actions wait is section 9's table, the same for every business today |
