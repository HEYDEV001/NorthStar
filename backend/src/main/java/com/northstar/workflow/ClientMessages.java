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
 */
public interface ClientMessages {

    /** Automation is paused for the lead's conversation (a take over, or Needs Human). */
    String AUTOMATION_PAUSED = "automation_paused";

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

    /** What to queue: chosen by the window now (text first inside it, the template outside it), or the template. */
    enum Choice {
        BY_WINDOW,
        TEMPLATE
    }

    /**
     * The send: the lead and its own conversation, the action's idempotency key, mode and approval, and the stage entry
     * and step that send it (a step's {@link NewAction.Step}, with the failed send it replaces for W33).
     */
    record Send(
            UUID leadId,
            UUID conversationId,
            UUID stageEntryId,
            NewAction.Step step,
            String idempotencyKey,
            ActionMode mode,
            ActionApproval approval,
            UUID timerId) {

        public Send {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(conversationId, "conversationId");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(mode, "mode");
            if (approval == null) approval = ActionApproval.NONE;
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
     * variables now; its status is read when the send runs (W34). Queueing the same key again queues nothing more and
     * returns the first send (P1).
     *
     * @throws IllegalArgumentException for {@link Choice#TEMPLATE} on a message without one
     */
    Result queue(Send send, Message message, Choice choice);
}
