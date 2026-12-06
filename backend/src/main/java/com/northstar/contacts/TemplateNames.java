package com.northstar.contacts;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The business's WhatsApp templates by name and language (step 3.5b), as a workflow names them in a step's message
 * (workflow-spec.md sections 5 and 15): a template Meta has deleted counts as one the business does not have. Every
 * call runs inside the caller's transaction, in the current tenant; another tenant's templates are never seen (P9).
 * Names, languages and values are the business's text: never logged.
 */
public interface TemplateNames {

    /** A template's identity: its name and language, as Meta and {@code message_templates} have them. */
    record Name(String name, String language) {

        public Name {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(language, "language");
        }

        @Override
        public String toString() {
            return "TemplateNames.Name[redacted]";
        }
    }

    /**
     * The names of the business's templates Meta has not deleted, whatever their status: a draft or a rejected one may
     * be approved later, and its status is read when a send runs (W34). For checking a workflow's messages when an admin
     * saves, validates or publishes it, so admins and the system actor may call it.
     */
    Set<Name> available();

    /** What a step's message's template is, for queueing it (step 3.5b). */
    sealed interface ForSend {}

    /** The template to send, its values matching its variables. */
    record Usable(UUID templateId) implements ForSend {}

    /**
     * Not sendable with these values: {@code message_template_unknown} (none of that name and language, or deleted),
     * {@code template_values_mismatch} (the values do not match its variables) or {@code template_values_too_large}
     * (more than the 8 KB a message stores).
     */
    record Refused(String code) implements ForSend {}

    String MESSAGE_TEMPLATE_UNKNOWN = "message_template_unknown";
    String TEMPLATE_VALUES_MISMATCH = "template_values_mismatch";
    String TEMPLATE_VALUES_TOO_LARGE = "template_values_too_large";

    /**
     * The template of this name and language that Meta has not deleted, if these values fit it as
     * {@link OutboundMessages#queue} requires (one for each variable, in its format; a template Meta has given no body
     * yet takes any), so queueing it cannot fail on them. As the system actor, or (step 3.8b) an admin or a staff member
     * retrying a step's send; locks nothing.
     */
    ForSend forSend(Name name, TemplateParameters values);
}
