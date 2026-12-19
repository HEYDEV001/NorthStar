package com.northstar.workflow;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The port through which the engine messages a lead's client (step 3.5b, workflow-spec.md section 5): a step's
 * {@code message}, queued as one WhatsApp send for the lead. Messages belong to the contacts module and sending to
 * integrations, which this module does not depend on; integrations implements it, as it does {@link ContactFacts}.
 * Runs inside the engine's transaction for the lead, as the system actor, after the engine has locked the lead's contact
 * and conversation (section 6), so the window and the pause it reads hold until the transaction commits.
 *
 * <p>Nothing here throws for a business's mistake or a paused conversation: those are {@link Refused} answers, and
 * nothing is queued, because an exception inside the engine's transaction would roll back the event's processing.
 *
 * <p>An edit (step 3.7c, section 9) is the exception: {@link #lockForEdit} and {@link #queueEdited} run as the admin
 * or staff member editing a send that waits for review, inside their decision's transaction, and refuse by throwing
 * the API's exceptions, which roll it back. So do a member's Retry and Skip of a stopped step (step 3.8b, section 10):
 * {@link #lockConversation} and {@link #retry}, as the admin or staff member, in their own transaction.
 */
public interface ClientMessages {

    /** Automation is paused for the lead's conversation (a take over, or Needs Human). */
    String AUTOMATION_PAUSED = "automation_paused";

    /** The step names no message (section 5). */
    String MESSAGE_MISSING = "message_missing";

    /** No template of the business has the message's name and language, or Meta deleted it. */
    String MESSAGE_TEMPLATE_UNKNOWN = "message_template_unknown";

    /** The message's values do not match its template's variables. */
    String TEMPLATE_VALUES_MISMATCH = "template_values_mismatch";

    /** The message's values are larger than the 8 KB a message stores. */
    String TEMPLATE_VALUES_TOO_LARGE = "template_values_too_large";

    /**
     * The code a text send fails with when it runs outside the 24-hour window (W33, step 2.6a), after which the engine
     * sends the step's template instead, if it has one (section 5).
     */
    String WINDOW_CLOSED_NO_TEMPLATE = "window_closed_no_template";

    /**
     * {@link Choice#TEXT_IN_WINDOW} found the 24-hour window closed (2 minutes or less left): nothing is queued (step
     * 4.7's holding message).
     */
    String WINDOW_CLOSED = "window_closed";

    /**
     * A step's message as its config writes it (format v2's {@code message}, section 15): the business's own text, one
     * of its templates, or both. Message text: never logged, so toString shows none of it.
     */
    record Message(String text, Template template) {

        public Message {
            if (text == null && template == null)
                throw new IllegalArgumentException("A message has text or a template");
        }

        @Override
        public String toString() {
            return "ClientMessages.Message[text=" + (text != null) + ", template=" + (template != null) + "]";
        }
    }

    /**
     * One of the business's WhatsApp templates by name and language, with the values the business wrote for it:
     * positional ({{1}} ... in order), named, or neither for a template without variables.
     */
    record Template(String name, String language, List<String> values, Map<String, String> namedValues) {

        public Template {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(language, "language");
            if (values != null && namedValues != null) {
                throw new IllegalArgumentException("A template takes positional or named values, not both");
            }
            values = values == null ? null : List.copyOf(values);
            namedValues = namedValues == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(namedValues));
        }

        @Override
        public String toString() {
            return "ClientMessages.Template[redacted]";
        }
    }

    /**
     * What to queue: chosen by the window now (text first inside it, the template outside it), the template, or (step
     * 4.7) the text only while the window is open, else nothing.
     */
    enum Choice {
        BY_WINDOW,
        TEMPLATE,
        TEXT_IN_WINDOW
    }

    /** Who a send is from: the message's sender_type (step 4.4b). */
    enum Sender {
        /** The business's automation: every step's and timer's message. */
        SYSTEM,
        /** The AI: the reply of one of its turns (workflow-spec.md section 11). It never waits for approval. */
        AI
    }

    /**
     * The send: the lead and its own conversation, the action's idempotency key, mode and approval, the stage entry and
     * step that send it (a step's {@link NewAction.Step}, with the failed send it replaces for W33), and who it is from.
     * One from the AI takes no approval (section 9).
     */
    record Send(
            UUID leadId,
            UUID conversationId,
            UUID stageEntryId,
            NewAction.Step step,
            String idempotencyKey,
            ActionMode mode,
            ActionApproval approval,
            UUID timerId,
            Sender sender) {

        public Send {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(conversationId, "conversationId");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(sender, "sender");
            if (approval == null) approval = ActionApproval.NONE;
            if (sender == Sender.AI && approval.needsReview()) {
                throw new IllegalArgumentException("The AI's messages never wait for approval");
            }
        }

        /** The business's automation's send: a timer's (step 3.6b), or with no timer a step's. */
        public Send(
                UUID leadId,
                UUID conversationId,
                UUID stageEntryId,
                NewAction.Step step,
                String idempotencyKey,
                ActionMode mode,
                ActionApproval approval,
                UUID timerId) {
            this(leadId, conversationId, stageEntryId, step, idempotencyKey, mode, approval, timerId, Sender.SYSTEM);
        }

        /** A send no timer queued: a step's (step 3.5b). */
        public Send(
                UUID leadId,
                UUID conversationId,
                UUID stageEntryId,
                NewAction.Step step,
                String idempotencyKey,
                ActionMode mode,
                ActionApproval approval) {
            this(leadId, conversationId, stageEntryId, step, idempotencyKey, mode, approval, null);
        }

        /** The AI's reply to a lead in a stage entry (step 4.4b): no step, no timer and no approval. */
        public static Send fromAi(
                UUID leadId, UUID conversationId, UUID stageEntryId, String idempotencyKey, ActionMode mode) {
            return new Send(
                    leadId,
                    conversationId,
                    stageEntryId,
                    null,
                    idempotencyKey,
                    mode,
                    ActionApproval.NONE,
                    null,
                    Sender.AI);
        }
    }

    /**
     * A member's new wording for a send waiting for review (step 3.7c): new text for a text send, or new values for a
     * template send (positional, in order, or named), which keeps its template and language. Message text: never
     * logged, so toString shows none of it.
     */
    sealed interface Edit {

        /** New text. */
        record Text(String text) implements Edit {

            public Text {
                Objects.requireNonNull(text, "text");
            }

            @Override
            public String toString() {
                return "Edit.Text[redacted]";
            }
        }

        /** New positional values, {{1}} ... in order. */
        record Values(List<String> values) implements Edit {

            public Values {
                values = List.copyOf(values);
            }

            @Override
            public String toString() {
                return "Edit.Values[" + values.size() + " redacted]";
            }
        }

        /** New named values. */
        record NamedValues(Map<String, String> values) implements Edit {

            public NamedValues {
                values = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(values, "values")));
            }

            @Override
            public String toString() {
                return "Edit.NamedValues[" + values.size() + " redacted]";
            }
        }
    }

    /** What {@link #lockForEdit} or {@link #lockConversation} found. */
    enum EditLock {
        /** The action sends no message: nothing to edit, nothing locked. */
        NOT_A_MESSAGE,
        /** The caller may not read the send's message (P9, P11): nothing locked. */
        HIDDEN,
        /** The send's contact (shared) and conversation are locked until the caller's transaction ends. */
        LOCKED
    }

    /**
     * The send that replaces an edited one in its step: its lead, stage entry and step (naming the action it replaces),
     * its key and its mode.
     */
    record Replacement(UUID leadId, UUID stageEntryId, NewAction.Step step, String idempotencyKey, ActionMode mode) {

        public Replacement {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(step, "step");
            Objects.requireNonNull(step.replaces(), "step.replaces");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(mode, "mode");
        }
    }

    /** What queueing did. */
    sealed interface Result {}

    /** The send's action (created now, or found under its key), and whether it sends the template. */
    record Queued(ActionView action, boolean template, boolean created) implements Result {}

    /** Nothing was queued, for this reason (a fixed code above). */
    record Refused(String code) implements Result {}

    /**
     * Queues the message as one send to the lead's client, unless automation is paused for its conversation. By the
     * window ({@link Choice#BY_WINDOW}): inside it (more than 2 minutes left on the database's clock, as the send reads
     * it) the text, or the template if there is no text; outside it the template, or the text if there is no template,
     * which then fails as {@code window_closed_no_template} when it runs. {@link Choice#TEMPLATE} queues the template
     * whatever the window (W33). The template is looked up by name and language and its values checked against its
     * variables now; its status is read when the send runs (W34). {@link Choice#TEXT_IN_WINDOW} queues the text inside
     * the window, as {@link Choice#BY_WINDOW} reads it, and outside it nothing ({@value #WINDOW_CLOSED}), never a
     * template (step 4.7). Queueing the same key again queues nothing more and returns the first send (P1). The message
     * is from the send's {@link Sender} (step 4.4b).
     *
     * @throws IllegalArgumentException for {@link Choice#TEMPLATE} on a message without one, or
     *     {@link Choice#TEXT_IN_WINDOW} on one without text
     */
    Result queue(Send send, Message message, Choice choice);

    /**
     * Locks, for the caller's edit of an action of this type and payload (step 3.7c), its message's contact (shared)
     * then its conversation: section 6's order, before the caller locks the lead and the action. Runs as an admin or a
     * staff member inside their transaction, under their own access.
     */
    EditLock lockForEdit(String type, String payloadJson);

    /**
     * Queues the caller's edit of the send with this payload as a new staff message from the caller, for the
     * replacement's lead, step and key, pending at once with no approval (step 3.7c, section 9). Runs as an admin or a
     * staff member inside their transaction, after {@link #lockForEdit}; queueing the same key again queues nothing
     * more and returns the first send.
     *
     * @throws com.northstar.api.UnprocessableException {@code edit_shape_invalid}
     * @throws com.northstar.api.ConflictException {@code window_closed}, {@code contact_opted_out}
     * @throws com.northstar.api.BadRequestException {@code template_values_mismatch}, {@code template_values_too_large}
     */
    Queued queueEdited(String payloadJson, Replacement replacement, Edit edit);

    /**
     * Locks, for the caller's Retry or Skip of a step of the conversation's lead (step 3.8b), the conversation's contact
     * (shared) then the conversation: section 6's order, before the caller locks the lead. Runs as an admin or a staff
     * member inside their transaction, under their own access: {@link EditLock#HIDDEN}, with nothing locked, for a
     * conversation they may not see (P9, P11), else {@link EditLock#LOCKED}.
     */
    EditLock lockConversation(UUID conversationId);

    /** Whether automation is paused for the conversation (a take over, or Needs Human), read in the caller's scope. */
    boolean automationPaused(UUID conversationId);

    /**
     * Queues a member's Retry of a step's send (step 3.8b, section 10) for the send's lead, step and key, as an admin or
     * a staff member inside their transaction, after {@link #lockForEdit} or {@link #lockConversation}.
     * {@code replacedPayloadJson} is the payload of the send it replaces (null when the step stopped with none). When
     * that send's message was a staff message (an edit, step 3.7c), it is resent as it was, from the member who wrote
     * it, never the step's message; otherwise the step's message is queued as {@link #queue} does by the window, an
     * automated message. Refusals answer as {@link #queue}'s do ({@value #AUTOMATION_PAUSED}, {@value #MESSAGE_MISSING}
     * for a null message, the template's codes), except an edit's resend, whose refusals throw. Queueing the same key
     * again queues nothing more and returns the first send. Never a send from the AI: a step's messages are the system's.
     *
     * @throws IllegalArgumentException for a send from {@link Sender#AI}
     * @throws com.northstar.api.ConflictException {@code window_closed} or {@code contact_opted_out} for an edit's resend
     * @throws com.northstar.api.NotFoundException for a conversation or message the caller may not see (P9, P11)
     */
    Result retry(Send send, String replacedPayloadJson, Message message);
}
