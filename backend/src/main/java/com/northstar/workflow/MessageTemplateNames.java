package com.northstar.workflow;

import java.util.Objects;
import java.util.Set;

/**
 * The port through which saving, validating and publishing a workflow check the WhatsApp templates its steps' messages
 * name (step 3.5b, workflow-spec.md section 15, {@code message_template_unknown}). Templates belong to the contacts
 * module, which this module does not depend on; integrations implements it. Runs in the caller's transaction and tenant
 * scope, as an admin or the system actor.
 */
public interface MessageTemplateNames {

    /** A template's name and language. The business's text: toString shows neither. */
    record Name(String name, String language) {

        public Name {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(language, "language");
        }

        @Override
        public String toString() {
            return "MessageTemplateNames.Name[redacted]";
        }
    }

    /**
     * The names and languages of the business's templates that Meta has not deleted, whatever their status (one not
     * approved yet may be by the time a send runs, which reads it then, W34).
     */
    Set<Name> available();
}
