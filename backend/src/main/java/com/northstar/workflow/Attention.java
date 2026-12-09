package com.northstar.workflow;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What needs a person (step 3.8a, workflow-spec.md section 10, the Failed Actions screen of build-document.md): one
 * list, newest first, of failed actions, stopped steps, follow-up attempts that sent nothing, sends Meta later reported
 * failed, engine events that failed for good, templates whose category Meta changed, and (step 3.9c) unowned tasks
 * found overdue. For people only: an admin sees
 * every item of the business; a staff member the items of leads assigned to them; an item with no lead (and every
 * template and overdue task) only admins. Each method runs in the caller's tenant scope, in its own transaction, or in the caller's when
 * there is one (the API's, which claims the request's key in it).
 *
 * <p>Each item says how it is resolved: {@link Resolution#RETRY_OR_SKIP} (step 3.8b) for a failed action whose step
 * stopped in the lead's current stage entry (Needs Human keeps the entry it left) and for every stopped step listed;
 * {@link Resolution#ACKNOWLEDGE} for the rest. An item leaves the list once acknowledged, replaced in its step (a
 * failed action), or skipped; a stopped step also once its lead leaves the entry.
 *
 * <p>Refusals of Acknowledge (API exceptions, nothing changed): 404 for an item the caller may not see (another member's
 * lead's, an unassigned or lead-less one for staff, another business's: P9, P11) or a record that is not an item of that
 * kind; 403 {@code no_active_membership}; 409 {@code retry_or_skip} (resolved by Retry or Skip, not acknowledged),
 * {@code already_acknowledged}, {@code already_handled} (no longer listed: replaced, skipped, or a stopped step of an
 * entry the lead has left).
 *
 * <p>Retry and Skip (step 3.8b) act on an item resolved by them: its step (the failed action's, or the stopped one).
 * Refusals (API exceptions, nothing changed): 404 as for Acknowledge, and for a staff member's lead whose conversation
 * is another member's (P11); 403 {@code no_active_membership}; 409 {@code acknowledge_only}, {@code already_handled}
 * (the step no longer stops there), {@code lead_closed}, {@code step_stale} (the lead has left the step's entry),
 * {@code lead_changed} (the lead was given its first conversation meanwhile); and for Retry 409
 * {@code automation_paused}, {@code contact_opted_out}, {@code step_refused} (with {@code details.reason}, a section 5
 * code) and, for an edited send, {@code window_closed}.
 */
public interface Attention {

    /** The most items a page may ask for. */
    int MAX_PAGE = 100;

    /**
     * Up to {@code limit} (1 to {@value #MAX_PAGE}) items the caller may see, newest first, after {@code after} (null:
     * from the newest).
     */
    Page items(Position after, int limit);

    /**
     * Acknowledges an item that is not retried: records the caller and the time under {@code acknowledgementId} (the ID
     * the caller claimed its request key with), with an audit entry, and the item leaves the list. A template's item
     * is the change of category it shows now.
     */
    Acknowledged acknowledge(Kind kind, UUID id, UUID acknowledgementId);

    /** An acknowledgement as the caller may see it (an admin: any; staff: their own leads'). */
    Optional<Acknowledged> acknowledgement(UUID acknowledgementId);

    /**
     * Retries the item's step (step 3.8b, workflow-spec.md section 10): a new action in place of the one that failed or
     * was cancelled (or the step's send, for a step stopped with none), which waits for review unless the caller may
     * approve it, and the step started again; recorded as the {@code staff.action} event {@code resolutionId} (the ID
     * the caller claimed its request key with), an audit entry and a timeline row.
     */
    Resolved retry(Kind kind, UUID id, UUID resolutionId);

    /**
     * Skips the item's step (step 3.8b) with the caller's reason: its open actions skipped, the step ended as skipped
     * ({@code staff_skipped}) and the run going on; recorded as {@link #retry} is.
     */
    Resolved skip(Kind kind, UUID id, MoveReason reason, UUID resolutionId);

    /** A Retry or Skip as the caller may see it (an admin: any; staff: their own leads'), by its event's ID. */
    Optional<Resolved> resolution(UUID resolutionId);

    /** An item's kind, as its fixed code; the item's ID is its row in the table the kind names. */
    enum Kind {
        /** An action that failed for good ({@code actions}). */
        FAILED_ACTION("failed_action"),
        /** A step that stopped without a failed action ({@code step_runs}). */
        STOPPED_STEP("stopped_step"),
        /** A follow-up attempt that sent nothing ({@code timers}). */
        UNSENT_FOLLOW_UP("unsent_follow_up"),
        /** A send Meta accepted and later reported failed ({@code events}, its {@code message.status}). */
        DELIVERY_FAILED("delivery_failed"),
        /** An engine event that failed for good ({@code events}). */
        EVENT_FAILED("event_failed"),
        /** A template whose category Meta changed ({@code message_templates}); admins only. */
        TEMPLATE_CATEGORY_CHANGED("template_category_changed"),
        /** An unowned task found overdue (step 3.9c, {@code tasks}); admins only. */
        OVERDUE_TASK("overdue_task");

        private final String code;

        Kind(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }

        /** The kind with this code, or empty for any other text. */
        public static Optional<Kind> of(String code) {
            return Arrays.stream(values())
                    .filter(kind -> kind.code.equals(code))
                    .findFirst();
        }
    }

    /** How an item is resolved. */
    enum Resolution {
        /** By Retry or Skip (step 3.8b); never acknowledged. */
        RETRY_OR_SKIP("retry_or_skip"),
        /** By Acknowledge. */
        ACKNOWLEDGE("acknowledge");

        private final String code;

        Resolution(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** Where a page ends: the last item's time (as stored, to the microsecond), kind and ID, which break ties. */
    record Position(Instant at, Kind kind, UUID id) {

        public Position {
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
        }
    }

    /** A page of items, and where the next one starts (null when this is the last). */
    record Page(List<Item> items, Position next) {

        public Page {
            items = List.copyOf(items);
        }
    }

    /**
     * An item: its kind and ID, when it became an item (an action's or a step's last change, a follow-up's end, a
     * status's or a failed event's processing, Meta's time for a category change), how it is resolved, its lead (null
     * for a lead-less item), and what its kind shows.
     */
    record Item(Kind kind, UUID id, Instant at, Resolution resolution, Lead lead, Detail detail) {

        public Item {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(resolution, "resolution");
            Objects.requireNonNull(detail, "detail");
        }
    }

    /** An item's lead, with its stage key now and that stage's name (null when its version names none). */
    record Lead(UUID id, String stage, String stageName) {

        public Lead {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(stage, "stage");
        }
    }

    /** What an item's kind shows: IDs, fixed codes, counts and times only. */
    sealed interface Detail
            permits FailedAction,
                    StoppedStep,
                    UnsentFollowUp,
                    DeliveryFailed,
                    EventFailed,
                    TemplateCategoryChanged,
                    OverdueTask {}

    /**
     * A failed action: its type; its step action's name, step index, step type and stage entry (null for an action no
     * step created); its attempts, last try, and last error class and code.
     */
    record FailedAction(
            String type,
            String action,
            Integer stepIndex,
            String stepType,
            UUID stageEntryId,
            int attempts,
            Instant lastAttemptAt,
            String errorClass,
            String errorCode)
            implements Detail {

        public FailedAction {
            Objects.requireNonNull(type, "type");
        }
    }

    /** A stopped step: its stage entry, the stage it belongs to, its index and type, and why it stopped. */
    record StoppedStep(UUID stageEntryId, String stage, int stepIndex, String stepType, String reason)
            implements Detail {

        public StoppedStep {
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(stage, "stage");
            Objects.requireNonNull(stepType, "stepType");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** A follow-up attempt that sent nothing: its stage entry, its attempt, and why nothing was sent. */
    record UnsentFollowUp(UUID stageEntryId, int attempt, String reason) implements Detail {

        public UnsentFollowUp {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** A send Meta later reported failed: its message, the message's conversation, and the failure's code. */
    record DeliveryFailed(UUID messageId, UUID conversationId, String errorCode) implements Detail {}

    /** An engine event that failed for good: its type, its failed attempts, and the last one's code. */
    record EventFailed(String type, int attempts, String errorCode) implements Detail {

        public EventFailed {
            Objects.requireNonNull(type, "type");
        }
    }

    /**
     * A template whose category Meta changed: its name and language, its category now and before, and Meta's time for
     * the change.
     */
    record TemplateCategoryChanged(
            String name, String language, String category, String previousCategory, Instant changedAt)
            implements Detail {

        public TemplateCategoryChanged {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(language, "language");
            Objects.requireNonNull(changedAt, "changedAt");
        }
    }

    /** An unowned task found overdue (step 3.9c): its due time. Never its title. */
    record OverdueTask(Instant dueAt) implements Detail {

        public OverdueTask {
            Objects.requireNonNull(dueAt, "dueAt");
        }
    }

    /** What a Retry or Skip did (step 3.8b). */
    enum Outcome {
        RETRIED,
        SKIPPED;

        /** The code as sent, e.g. {@code retried}. */
        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * A Retry or Skip (step 3.8b): its ID (its {@code staff.action} event's), the item, what it did, the lead and the
     * step (its stage entry and index), for a Retry the new action, the one it replaced (null for a step stopped with
     * none) and the new action's status then ({@code pending}, or {@code needs_review}), for a Skip the reason, and the
     * member and the time.
     */
    record Resolved(
            UUID resolutionId,
            Kind kind,
            UUID id,
            Outcome outcome,
            UUID leadId,
            UUID stageEntryId,
            int stepIndex,
            UUID actionId,
            UUID replacesActionId,
            String actionStatus,
            MoveReason reason,
            UUID membershipId,
            Instant at) {

        public Resolved {
            Objects.requireNonNull(resolutionId, "resolutionId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(membershipId, "membershipId");
            Objects.requireNonNull(at, "at");
        }
    }

    /** An acknowledgement: its ID, the item's kind and ID, the member who acknowledged it, and when. */
    record Acknowledged(UUID acknowledgementId, Kind kind, UUID id, UUID membershipId, Instant at) {

        public Acknowledged {
            Objects.requireNonNull(acknowledgementId, "acknowledgementId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(membershipId, "membershipId");
            Objects.requireNonNull(at, "at");
        }
    }
}
