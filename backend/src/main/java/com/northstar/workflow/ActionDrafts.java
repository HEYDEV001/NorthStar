package com.northstar.workflow;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The port through which the list of actions waiting for review shows what a send would say (step 3.7b,
 * workflow-spec.md section 9). An action's payload belongs to its handler's module, so the module that owns the send
 * (integrations) implements it, reading the drafted message from contacts. Runs inside the caller's transaction, under
 * the caller's own access: a draft the caller may not read is empty.
 */
public interface ActionDrafts {

    /** What the action of this type and payload would send, if it sends a message the caller may read. */
    Optional<Draft> draft(UUID actionId, String type, String payloadJson);

    /**
     * A drafted message: its kind ({@code text} or {@code template}), its text as the client would read it (a template's
     * rendered body), and for a template its name, language and values (step 3.7c): positional ({@code values}, in
     * order) or named ({@code namedValues}), one of them, an empty list for a template without variables. The text and
     * values are the client's to read, so they are never logged: toString shows the kind only.
     */
    record Draft(
            String kind,
            String text,
            String templateName,
            String templateLanguage,
            List<String> values,
            Map<String, String> namedValues) {

        public Draft {
            Objects.requireNonNull(kind, "kind");
            if (!kind.equals("text") && !kind.equals("template")) {
                throw new IllegalArgumentException("A draft is a text or a template");
            }
            if (kind.equals("template") != (templateName != null && templateLanguage != null)) {
                throw new IllegalArgumentException("A template draft, and only one, names its template");
            }
            if (kind.equals("template") == (values == null && namedValues == null)
                    || (values != null && namedValues != null)) {
                throw new IllegalArgumentException("A template draft, and only one, has positional or named values");
            }
            values = values == null ? null : List.copyOf(values);
            namedValues = namedValues == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(namedValues));
        }

        @Override
        public String toString() {
            return "Draft[kind=" + kind + "]";
        }
    }
}
