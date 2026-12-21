package com.northstar.workflow;

import java.time.Instant;
import java.util.Collection;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The engine's input log ({@code events}, data-model.md section 6, workflow-spec.md section 6). Each event is recorded
 * once per dedupe key, so recording it again has no effect (P1). Recording one queues the engine's job for its lead once
 * the caller's transaction commits (step 3.4a), which processes it once, in order with the lead's other events. Every
 * method runs only inside the caller's transaction, in the current tenant, and as the system actor, except
 * {@link #recordStaffAction}, {@link #recordStageMove}, {@link #recordRejection} and {@link #recordLeadCreated}, which
 * only an admin or a staff member records (steps 2.9c, 3.3, 3.7b and 3.4a).
 *
 * <p>Payloads hold IDs, fixed codes and timestamps only, never message text, names or phone numbers: each event type
 * is a record of exactly those, so free text has nowhere to go.
 */
public interface EngineEvents {

    /**
     * Records {@code message.received} for an inbound message, under the dedupe key
     * {@code message.received:<wamid>}. Returns false if it was already recorded.
     */
    boolean recordMessageReceived(MessageReceived event);

    /** What a client's voice note's or image's download is keyed by, with the message's ID ({@link #mediaPending}). */
    String MEDIA_DOWNLOAD_KEY = "media:";

    /**
     * Records {@code message.media} once the download of a client's voice note or image has ended (step 4.5b,
     * workflow-spec.md section 6), its file stored or not, under the dedupe key {@code message.media:<message ID>}: on
     * the lead the message's own {@code message.received} was recorded on, or with none. In the transaction that stores
     * the message's file or closes the download, so an ended download always has its event. Returns false if it was
     * already recorded.
     */
    boolean recordMediaEnded(MediaEnded event);

    /**
     * Whether the download of any of these messages is still to end (step 4.5b): its action, keyed
     * {@value #MEDIA_DOWNLOAD_KEY}{@code <message ID>}, is open and its {@code message.media} is not recorded. False for
     * a message with no download. The system actor only.
     */
    boolean mediaPending(Collection<UUID> messageIds);

    /** A client's voice note or image whose download has ended (IDs and fixed codes only). */
    record MediaEnded(String providerMessageId, UUID messageId, String messageType, MediaOutcome outcome) {

        private static final Pattern TYPE = Pattern.compile("audio|image");

        public MediaEnded {
            Objects.requireNonNull(providerMessageId, "providerMessageId");
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(outcome, "outcome");
            if (messageType == null || !TYPE.matcher(messageType).matches()) {
                throw new IllegalArgumentException("Only a voice note or an image is downloaded");
            }
        }

        /** The provider ID only finds the message's own event; it is left out here so it never reaches a log. */
        @Override
        public String toString() {
            return "MediaEnded[messageId=" + messageId + ", messageType=" + messageType + ", outcome=" + outcome.code()
                    + "]";
        }
    }

    /** How a download ended (step 4.5b). */
    enum MediaOutcome {
        STORED,
        FAILED;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Whether an AI turn's event, {@code ai.fields_extracted} or {@code ai.escalation}, is recorded for one client
     * message in the stage entry (step 4.4c): every turn whose answer was used records exactly one, so a repeat of the
     * turn finds it and does nothing more (P1). Its turns are the actions with this key, or, since step 4.5b, with this
     * key and a suffix ({@code <key>:<media message ID>}, a further turn started once a download ended), so a message is
     * answered once whichever of them does it. The system actor only.
     */
    boolean turnRecorded(UUID leadId, UUID stageEntryId, String turnKey);

    /**
     * How many AI turns' events are recorded on the lead for the stage entry (step 4.4c: the turns whose answer was used,
     * which {@code max_turns} counts). The system actor only.
     */
    int turnsRecorded(UUID leadId, UUID stageEntryId);

    /**
     * Records {@code optout.received} for an inbound message that opted its sender out (step 2.5, W32), under the dedupe
     * key {@code optout.received:<wamid>}. Such a message records this event instead of {@code message.received}, so
     * the engine and the AI never treat it as conversation. Returns false if it was already recorded.
     */
    boolean recordOptOutReceived(OptOutReceived event);

    /**
     * Records {@code message.status} for a delivery status Meta reported for an outbound message (step 2.7), under the
     * dedupe key {@code message.status:<wamid>:<status>}: every status that matched a message and was not ignored
     * (sent, delivered, read, failed; a late delivered after read included). Since step 3.5b it is recorded on the lead
     * the message was queued for, so the engine processes it with the lead's other events; a message with no lead
     * records it with none. Returns false if it was already recorded.
     */
    boolean recordMessageStatus(MessageStatus event);

    /**
     * Records {@code staff.action} for a member's take over or hand back of a conversation (step 2.9c,
     * workflow-spec.md section 6), on the open lead of the conversation's contact, when there is one the caller can
     * see: the engine acts on leads only (Phase 3 treats a take over as a global trigger and cancels the lead's timers).
     * Without such a lead nothing is recorded, and the caller's audit entry is the record. The dedupe key is
     * {@code staff.action:<action>:<conversation>:<take over time in microseconds>}, unique for each take over and the
     * hand back that ends it. Returns false if nothing was recorded (no lead, or recorded before).
     */
    boolean recordStaffAction(StaffAction event);

    /**
     * Records {@code staff.action} for a member's stage move (step 3.3, workflow-spec.md section 6), forced ones included,
     * on the lead, under the dedupe key {@code staff.action:move_stage:<lead>:<the lead's version after the move>},
     * unique for each move. Only an admin or a staff member records one, for a lead they can see. Returns the event's ID.
     * The engine (step 3.4) reads it for what follows the move, never to move the lead again.
     */
    UUID recordStageMove(StageMove event);

    /**
     * Records {@code staff.action} for a member's rejection of an action waiting for review that moved its lead to Needs
     * Human (step 3.7b, workflow-spec.md section 9), on the lead, under the dedupe key
     * {@code staff.action:reject:<action>}, as an action is decided once. The payload is a stage move's, with the action
     * {@code reject} and the action's ID; the engine treats it as one, never moving the lead again. Only an admin or a
     * staff member records one, for a lead they can see. Returns the event's ID.
     */
    UUID recordRejection(UUID actionId, StageMove move);

    /**
     * Records {@code staff.action} for a member's Retry or Skip of a stopped step (step 3.8b, workflow-spec.md section
     * 10), on the lead, with this ID, under the dedupe key {@code staff.action:<retry_step or skip_step>:<the ID>}: each
     * is its member's own request, which its Idempotency-Key answers when repeated. The engine processes it as
     * {@code member_step}: already done, it moves nothing, then runs the lead's steps. Only an admin or a staff member
     * records one, for a lead they can see.
     */
    void recordStepResolution(UUID eventId, StepResolution event);

    /**
     * A member's Retry or Skip of a stopped step (step 3.8b): what they did, the needs-attention item they did it on
     * (its kind's code and ID), the lead, the step (its stage entry and index), the member and the time; for a Retry the
     * new action, the one it replaces (null for a step stopped with none) and the new action's status then; for a Skip
     * the reason, a fixed move reason.
     */
    record StepResolution(
            StepResolutionKind kind,
            String itemKind,
            UUID itemId,
            UUID leadId,
            UUID stageEntryId,
            int stepIndex,
            UUID membershipId,
            Instant at,
            UUID actionId,
            UUID replacesActionId,
            String actionStatus,
            MoveReason reason) {

        private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_]{0,63}");

        public StepResolution {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(itemId, "itemId");
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(membershipId, "membershipId");
            Objects.requireNonNull(at, "at");
            if (itemKind == null || !CODE.matcher(itemKind).matches()) {
                throw new IllegalArgumentException("An item's kind is a fixed code");
            }
            if (stepIndex < 0 || stepIndex > 9) throw new IllegalArgumentException("A stage has at most 10 steps");
            boolean retry = kind == StepResolutionKind.RETRY_STEP;
            if (retry != (actionId != null) || retry != (actionStatus != null) || retry == (reason != null)) {
                throw new IllegalArgumentException("A Retry names its new action and its status, a Skip its reason");
            }
            if (!retry && replacesActionId != null) throw new IllegalArgumentException("A Skip replaces no action");
            if (actionStatus != null && !CODE.matcher(actionStatus).matches()) {
                throw new IllegalArgumentException("An action's status is a fixed code");
            }
        }
    }

    /** What a member did to a stopped step (step 3.8b): the {@code staff.action} event's action. */
    enum StepResolutionKind {
        RETRY_STEP,
        SKIP_STEP;

        /** The action as recorded, e.g. {@code retry_step}. */
        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Records {@code lead.created} for a lead a member entered by hand (step 3.4a, workflow-spec.md section 6), in the
     * transaction that enters it, under the dedupe key {@code lead.created:<lead>}, so the engine sees it. An inbound
     * lead records none: its first {@code message.received} says it opened. Only an admin or a staff member records
     * one. Returns false if it was already recorded.
     */
    boolean recordLeadCreated(LeadCreated event);

    /** A lead entered by hand (step 2.10): the lead, the member who entered it, and when it was created. */
    record LeadCreated(UUID leadId, UUID membershipId, Instant at) {

        public LeadCreated {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(membershipId, "membershipId");
            Objects.requireNonNull(at, "at");
        }
    }

    /**
     * A member's stage move (step 3.3): the lead, its stage before and after (stage keys), the kind of move and its
     * reason (fixed codes), whether it was forced, the member, the lead's version after the move, and its time.
     */
    record StageMove(
            UUID leadId,
            String from,
            String to,
            String move,
            String reason,
            boolean forced,
            UUID membershipId,
            int leadVersion,
            Instant at) {

        private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_]{0,63}");

        public StageMove {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(membershipId, "membershipId");
            Objects.requireNonNull(at, "at");
            for (String code : new String[] {from, to, move, reason}) {
                if (code == null || !CODE.matcher(code).matches()) {
                    throw new IllegalArgumentException("Stages, the move and the reason are fixed codes");
                }
            }
        }
    }

    /** What a member did to a conversation's automation (step 2.9c). */
    enum StaffActionKind {
        TAKE_OVER("take_over", "conversation_taken_over"),
        HAND_BACK("hand_back", "conversation_handed_back");

        private final String code;
        private final String reason;

        StaffActionKind(String code, String reason) {
            this.code = code;
            this.reason = reason;
        }

        public String code() {
            return code;
        }

        /** The fixed reason recorded with it: there is no other (decided 22 Nov 2026, the 2.9 plan). */
        public String reason() {
            return reason;
        }
    }

    /**
     * A take over or hand back (step 2.9c): the conversation, its contact, the member who did it, how many automated
     * sends it cancelled (always 0 for a hand back), when it happened, and when the take over it began or ended began,
     * which names it in the dedupe key.
     */
    record StaffAction(
            StaffActionKind kind,
            UUID conversationId,
            UUID contactId,
            UUID membershipId,
            int cancelledSends,
            Instant at,
            Instant takeOverAt) {

        public StaffAction {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(conversationId, "conversationId");
            Objects.requireNonNull(contactId, "contactId");
            Objects.requireNonNull(membershipId, "membershipId");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(takeOverAt, "takeOverAt");
            if (cancelledSends < 0 || (kind == StaffActionKind.HAND_BACK && cancelledSends != 0)) {
                throw new IllegalArgumentException("Only a take over cancels sends");
            }
        }
    }

    /**
     * A delivery status of an outbound message (step 2.7). status is sent, delivered, read or failed; errorCode is the
     * fixed code of a failed one, and only of one. statusAt is Meta's timestamp. leadId is the lead the message was
     * queued for (step 3.5b), null for a message that names none (a staff reply, a send from before step 3.5b).
     */
    record MessageStatus(
            String providerMessageId,
            UUID webhookEventId,
            UUID contactId,
            UUID conversationId,
            UUID messageId,
            UUID leadId,
            String status,
            String errorCode,
            Instant statusAt) {

        private static final Pattern STATUS = Pattern.compile("sent|delivered|read|failed");
        private static final Pattern ERROR_CODE = Pattern.compile("[a-z0-9_]{1,64}");

        public MessageStatus {
            Objects.requireNonNull(providerMessageId, "providerMessageId");
            Objects.requireNonNull(webhookEventId, "webhookEventId");
            Objects.requireNonNull(contactId, "contactId");
            Objects.requireNonNull(conversationId, "conversationId");
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(statusAt, "statusAt");
            if (status == null || !STATUS.matcher(status).matches()) {
                throw new IllegalArgumentException("status must be sent, delivered, read or failed");
            }
            if (("failed".equals(status)) != (errorCode != null)
                    || (errorCode != null && !ERROR_CODE.matcher(errorCode).matches())) {
                throw new IllegalArgumentException("A failed status, and only one, carries a fixed error code");
            }
        }

        /** The provider ID is in the dedupe key only; it is left out here so it never reaches a log. */
        @Override
        public String toString() {
            return "MessageStatus[messageId=" + messageId + ", status=" + status + "]";
        }
    }

    /**
     * An inbound opt-out message stored by step 2.5. It never opens a lead: lead is {@code joined} (leadId the open
     * lead) or {@code none} (leadId null). The keyword it matched is not recorded.
     */
    record OptOutReceived(
            String providerMessageId,
            UUID leadId,
            LeadOutcome lead,
            UUID webhookEventId,
            UUID contactId,
            UUID conversationId,
            UUID messageId,
            Instant sentAt) {

        public OptOutReceived {
            Objects.requireNonNull(providerMessageId, "providerMessageId");
            Objects.requireNonNull(lead, "lead");
            Objects.requireNonNull(webhookEventId, "webhookEventId");
            Objects.requireNonNull(contactId, "contactId");
            Objects.requireNonNull(conversationId, "conversationId");
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(sentAt, "sentAt");
            if (lead == LeadOutcome.OPENED) throw new IllegalArgumentException("An opt-out message never opens a lead");
            if ((leadId == null) != (lead == LeadOutcome.NONE)) {
                throw new IllegalArgumentException("A message has a lead exactly when it joined one");
            }
        }

        /** The provider ID is in the dedupe key only; it is left out here so it never reaches a log. */
        @Override
        public String toString() {
            return "OptOutReceived[messageId=" + messageId + ", lead=" + lead.code() + "]";
        }
    }

    /**
     * Records {@code ai.fields_extracted} for an AI turn whose fields were saved (step 4.4a, workflow-spec.md section 6),
     * on its lead, under the dedupe key {@code ai.fields_extracted:<lead>:<the turn's action>}: the engine then follows
     * the stage's exits on it. Returns false if it was already recorded.
     */
    boolean recordFieldsExtracted(FieldsExtracted event);

    /**
     * Records {@code ai.escalation} for an AI turn that hands its lead to a person, or that failed for good (step 4.4a,
     * workflow-spec.md section 6), on its lead, under the dedupe key {@code ai.escalation:<lead>:<the turn's action>}:
     * the engine then moves the lead to Needs Human. Returns false if it was already recorded.
     */
    boolean recordEscalation(Escalation event);

    /** An AI turn's extracted fields, saved: the lead, the stage entry the turn was made for and its action. */
    record FieldsExtracted(UUID leadId, UUID stageEntryId, UUID actionId) {

        public FieldsExtracted {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(actionId, "actionId");
        }
    }

    /**
     * An AI turn's hand-over: the lead, the stage entry the turn was made for, its action, and the reason, a fixed code:
     * one the model gave (integration-specs.md section 6) or the platform's own. Never the model's words.
     */
    record Escalation(UUID leadId, UUID stageEntryId, UUID actionId, String reason) {

        public Escalation {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(actionId, "actionId");
            if (reason == null || !EngineMoves.REASON.matcher(reason).matches()) {
                throw new IllegalArgumentException("An escalation's reason is a fixed code");
            }
        }
    }

    /** An inbound message stored by step 2.4b. leadId is null when the message joined or opened no lead. */
    record MessageReceived(
            String providerMessageId,
            UUID leadId,
            LeadOutcome lead,
            UUID webhookEventId,
            UUID contactId,
            UUID conversationId,
            UUID messageId,
            String messageType,
            Instant sentAt) {

        private static final Pattern CODE = Pattern.compile("[a-z][a-z_]{0,31}");

        public MessageReceived {
            Objects.requireNonNull(providerMessageId, "providerMessageId");
            Objects.requireNonNull(lead, "lead");
            Objects.requireNonNull(webhookEventId, "webhookEventId");
            Objects.requireNonNull(contactId, "contactId");
            Objects.requireNonNull(conversationId, "conversationId");
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(sentAt, "sentAt");
            if (messageType == null || !CODE.matcher(messageType).matches()) {
                throw new IllegalArgumentException("messageType must be a fixed code");
            }
            if ((leadId == null) != (lead == LeadOutcome.NONE)) {
                throw new IllegalArgumentException("A message has a lead exactly when it opened or joined one");
            }
        }

        /** The provider ID is in the dedupe key only; it is left out here so it never reaches a log. */
        @Override
        public String toString() {
            return "MessageReceived[messageId=" + messageId + ", lead=" + lead.code() + "]";
        }
    }

    /** What an inbound message did about a lead: opened a new one, joined the open one, or neither. */
    enum LeadOutcome {
        OPENED,
        JOINED,
        NONE;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
