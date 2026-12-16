package com.northstar.workflow;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * An action to create. An approval other than {@link ActionApproval#NONE} creates it as needs_review, naming who may
 * approve it: it runs only after an approver approves it (workflow-spec.md section 9, step 3.7a). One staff approve names
 * its lead, whose assignee approves it. Null means none. The idempotency key is unique per tenant; creating the same key again returns the
 * existing action. payloadJson is the drafted content; leadId and stageEntryId may be null. step names the step of the
 * stage entry that created it (step 3.5a: its index and the action's name), only with a lead and a stage entry; null for
 * an action no step created. timerId (step 3.6b) is the timer whose firing created it (a follow-up attempt's send), only
 * with a lead; null for most. startAt (step 4.4b, workflow-spec.md section 10, A later start) is the time it first runs,
 * never before; null, or a time that is not after now, runs it at once. An action that waits for review takes none: its
 * approval runs it.
 *
 * <p>recipientContactId is the contact the action sends something to: required for a type whose handler's recipient is
 * {@link ActionRecipient#CONTACT}, and refused for any other (step 2.5). An action for a contact who has opted out is
 * created cancelled, with reason {@value OutboundCancellation#CONTACT_OPTED_OUT}, and never runs (W32), unless
 * {@link RecipientConsent} allows it as the one exception (step 2.9b, a staff member's reply after the client wrote
 * again).
 */
public record NewAction(
        String type,
        String idempotencyKey,
        ActionMode mode,
        ActionApproval approval,
        String payloadJson,
        UUID leadId,
        UUID stageEntryId,
        UUID recipientContactId,
        Step step,
        UUID timerId,
        Instant startAt) {

    private static final Pattern ACTION_NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");

    public NewAction {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        Objects.requireNonNull(mode, "mode");
        if (payloadJson == null) payloadJson = "{}";
        if (approval == null) approval = ActionApproval.NONE;
        if (approval == ActionApproval.STAFF && leadId == null) {
            throw new IllegalArgumentException("An action staff approve names its lead, whose assignee approves it");
        }
        if (step != null && (leadId == null || stageEntryId == null)) {
            throw new IllegalArgumentException("A step's action names its lead and stage entry");
        }
        if (timerId != null && leadId == null) throw new IllegalArgumentException("A timer's action names its lead");
        if (startAt != null && approval.needsReview()) {
            throw new IllegalArgumentException("An action that waits for review takes no start time");
        }
    }

    /** An action that runs at once. */
    public NewAction(
            String type,
            String idempotencyKey,
            ActionMode mode,
            ActionApproval approval,
            String payloadJson,
            UUID leadId,
            UUID stageEntryId,
            UUID recipientContactId,
            Step step,
            UUID timerId) {
        this(
                type,
                idempotencyKey,
                mode,
                approval,
                payloadJson,
                leadId,
                stageEntryId,
                recipientContactId,
                step,
                timerId,
                null);
    }

    /** An action no timer created. */
    public NewAction(
            String type,
            String idempotencyKey,
            ActionMode mode,
            ActionApproval approval,
            String payloadJson,
            UUID leadId,
            UUID stageEntryId,
            UUID recipientContactId,
            Step step) {
        this(type, idempotencyKey, mode, approval, payloadJson, leadId, stageEntryId, recipientContactId, step, null);
    }

    /** An action no step created. */
    public NewAction(
            String type,
            String idempotencyKey,
            ActionMode mode,
            ActionApproval approval,
            String payloadJson,
            UUID leadId,
            UUID stageEntryId,
            UUID recipientContactId) {
        this(type, idempotencyKey, mode, approval, payloadJson, leadId, stageEntryId, recipientContactId, null, null);
    }

    /**
     * Which step of a stage entry created an action: its index in the stage's steps, and the action's name. replaces
     * (step 3.5b) is the failed action of the same step it takes the place of, so the step waits for it instead (W33's
     * template send after a text send the window refused); null for most.
     */
    public record Step(int index, String action, UUID replaces) {

        public Step {
            if (index < 0 || index > 9) throw new IllegalArgumentException("A stage has at most 10 steps");
            if (action == null || !ACTION_NAME.matcher(action).matches()) {
                throw new IllegalArgumentException("An action's name is a fixed code");
            }
        }

        /** A step's action that replaces none. */
        public Step(int index, String action) {
            this(index, action, null);
        }
    }
}
