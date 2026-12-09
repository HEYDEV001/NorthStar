package com.northstar.workflow;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The engine's stage moves (step 3.3, workflow-spec.md section 3), for the system actor only, inside the caller's
 * transaction. A lead always runs on its own workflow version (W36): every move is checked against that version's
 * config, never the current one, and the lead's stage must be declared there. A version the engine cannot read (no
 * {@code schema_version}, or one it does not know) is never run: the lead stays, and it is logged once per version.
 *
 * <p>Each move reads the lead, checks it, and changes it in one update that checks the version it read (P7). When
 * another writer changed the lead in between, it reads it again and checks the move again, at most
 * {@value #MAX_ATTEMPTS} times, then throws {@link LeadChangedConcurrentlyException} (retryable). Every change writes a
 * {@code stage_changed} timeline row naming the trigger and its actor.
 *
 * <p>Re-opening a closed lead (an exit out of a closing stage) is refused while the contact has another open lead; if
 * one appears meanwhile, the one-open-lead index fails the update and the caller's transaction, which a retry settles.
 */
public interface EngineMoves {

    int MAX_ATTEMPTS = 3;

    /**
     * Moves the lead along the first exit of its current stage, in list order, whose {@code on} is the trigger's event
     * and whose {@code if} is true or absent (step 3.4, workflow-spec.md section 6). The exit is chosen again on every
     * attempt, from the lead as it then is, and its condition is evaluated on the lead as read and on the trigger's event
     * fields (workflow-spec.md section 7, steps 3.4b and 3.4c). At the first exit whose {@code if} is unknown (format
     * v2's amount due, until Phase 5) the engine stops ({@link Result#CONDITION_UNKNOWN}): a later exit never wins past
     * a value it cannot know. When the chosen exit cannot be followed (its stage is not declared, or it re-opens a lead
     * whose contact has another open lead) the move is not allowed; a later exit is not tried.
     */
    Result followExit(UUID leadId, Trigger trigger);

    /** Moves an open lead to Needs Human, remembering the stage it came from. A lead already there: unchanged. */
    Result toNeedsHuman(UUID leadId, Trigger trigger, String reason);

    /** Moves a lead in Needs Human back to the stage it entered from. A lead not in Needs Human: unchanged. */
    Result handBack(UUID leadId, Trigger trigger);

    /** Moves an open lead to Lost, recording the reason as its lost_reason. A lead already Lost: unchanged. */
    Result toLost(UUID leadId, Trigger trigger, String reason);

    /**
     * Moves a lead in the stage whose step is {@code score} to Junk, for a filter rule of its version whose
     * {@code then} is {@code junk}, recording the rule as its junk_rule_id. A lead already in Junk: unchanged.
     */
    Result toJunkByFilterRule(UUID leadId, String ruleId, Trigger trigger);

    /**
     * Moves a returning contact's lead from New to Qualifying (step 3.10, W2, workflow-spec.md section 3), once: only
     * while it is in New in {@code firstEntry}, the stage entry it was created in; a lead that has moved since is
     * unchanged, and a version that does not declare Qualifying does not allow it. The caller decides the lead is a
     * returning contact's, not entered by hand, that has never left New, on a client's message.
     */
    Result returning(UUID leadId, Trigger trigger, UUID firstEntry);

    /** What a move did. */
    enum Result {
        /** The lead moved. */
        MOVED,
        /** The lead was already where the move leads (or, for a hand back, not in Needs Human). */
        UNCHANGED,
        /** The lead's version does not allow the move from where the lead is. */
        NOT_ALLOWED,
        /** The lead's version has no schema_version, or one the engine does not know. */
        VERSION_UNSUPPORTED,
        /** No such lead in the tenant, or a deleted one. */
        NOT_FOUND,
        /** No exit of the lead's stage is on the trigger's event (step 3.4). */
        NO_EXIT,
        /** Exits of the lead's stage are on the trigger's event, and no {@code if} is true (step 3.4). */
        CONDITION_FALSE,
        /**
         * The first exit on the trigger's event whose {@code if} is not false read a value the engine cannot know yet
         * (format v2's amount_due until Phase 5, step 3.4c): no move.
         */
        CONDITION_UNKNOWN;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Who caused a move the engine makes: the AI, the system (timers, actions), the client (a message, a tap), or a
     * member whose action the engine acts on (a take over or hand back, a lead they entered; step 3.4a).
     */
    enum Actor {
        AI,
        SYSTEM,
        CONTACT,
        STAFF;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * The event behind a move: its type (workflow-spec.md section 6), its {@code events} row when it has one (the
     * timeline row references it), its actor, for a {@link Actor#STAFF} actor, and only for one, the member's
     * membership, which the timeline row names, and the event's fields that exits' conditions read (format v2,
     * workflow-spec.md section 6's event fields, step 3.4c): fixed codes by field name, none for most events.
     */
    record Trigger(String eventType, UUID eventId, Actor actor, UUID membershipId, Map<String, String> eventFields) {

        private static final Pattern EVENT_TYPE = Pattern.compile("[a-z]+(\\.[a-z_]+)+");
        private static final Pattern FIELD_NAME = Pattern.compile("[a-z][a-z_]{0,31}");

        /** What an event field's value is: a fixed code, never text. */
        public static final Pattern FIELD_VALUE = Pattern.compile("[a-z][a-z0-9_]{0,63}");

        public Trigger {
            Objects.requireNonNull(actor, "actor");
            if (eventType == null || !EVENT_TYPE.matcher(eventType).matches()) {
                throw new IllegalArgumentException("eventType must be an event type of workflow-spec.md section 6");
            }
            if ((actor == Actor.STAFF) != (membershipId != null)) {
                throw new IllegalArgumentException("A staff actor, and only one, names its membership");
            }
            eventFields = Map.copyOf(Objects.requireNonNull(eventFields, "eventFields"));
            eventFields.forEach((name, value) -> {
                if (!FIELD_NAME.matcher(name).matches()
                        || !FIELD_VALUE.matcher(value).matches()) {
                    throw new IllegalArgumentException("An event field is a name and a fixed code");
                }
            });
        }

        /** A trigger whose event carries no field a condition reads. */
        public Trigger(String eventType, UUID eventId, Actor actor, UUID membershipId) {
            this(eventType, eventId, actor, membershipId, Map.of());
        }

        /** A trigger whose actor is not a member, and whose event carries no field a condition reads. */
        public Trigger(String eventType, UUID eventId, Actor actor) {
            this(eventType, eventId, actor, null, Map.of());
        }
    }

    /** A reason the engine gives: a fixed code, never text (the timeline is insert-only). */
    Pattern REASON = Pattern.compile("[a-z][a-z0-9_]{0,63}");
}
