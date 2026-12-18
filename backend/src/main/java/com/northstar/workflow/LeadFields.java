package com.northstar.workflow;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Saves the fields an AI turn extracted (step 4.4a, workflow-spec.md section 11): each as one {@code lead_fields} row
 * with its provenance, and the ones the engine uses onto the lead. Runs only inside the caller's transaction, as the
 * system actor, in the lead's tenant, after the turn's answer passed its check and after the caller has locked the
 * lead's contact and conversation (section 6's order); it locks the lead's row itself. The AI proposes a value and a
 * confidence; this decides whether the value is used.
 */
public interface LeadFields {

    /** The least confidence with which an extracted value is used (section 11's default). */
    BigDecimal CONFIDENCE_THRESHOLD = new BigDecimal("0.80");

    /**
     * Saves a turn's fields, in one update of the lead that checks the version it read and raises it by one (P7), or none
     * when no value changes. Saving the same turn again writes nothing and returns what was recorded (P1), even if the
     * lead has moved on since. Empty, with nothing written, when there is no such lead in the business, it is deleted,
     * or it has left the stage entry the turn was made for.
     *
     * @throws IllegalStateException for any caller but the system actor
     * @throws IllegalArgumentException for a value that is not its field's, which the turn's check refuses before this
     */
    Optional<Saved> save(Turn turn);

    /**
     * For W6 (step 4.4c, workflow-spec.md section 11): for each field, how many of the AI's answers for it in the stage
     * entry were {@link Outcome#UNCLEAR} since the lead last entered its stage (a hand back returns it to the entry it
     * left, and starts the count again) and since the field was last {@link Outcome#ACCEPTED} (by the AI or a member).
     * Fields with none are left out. A plain read: call it after {@link #save}, under the same locks.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Map<String, Integer> unclearCounts(UUID leadId, UUID stageEntryId);

    /** What became of an extracted value (data-model.md section 6). */
    enum Outcome {
        /** Used: it is the lead's value now. */
        ACCEPTED,
        /** Below {@link #CONFIDENCE_THRESHOLD}: never used. */
        UNCLEAR,
        /** A member set this field, so the AI's value is not used. */
        STAFF_VALUE_KEPT;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * A field as a turn extracted it: its name ({@code service}, {@code date}, {@code time}, {@code location},
     * {@code budget} in paise, or {@code requirements.<key>}), its value as JSON, the model's confidence (0.00 to 1.00,
     * at most two decimals) and the client's message it came from. The value is the client's words: never logged.
     */
    record Extracted(String field, JsonNode value, BigDecimal confidence, UUID sourceMessageId) {

        private static final Pattern FIELD =
                Pattern.compile("service|date|time|location|budget|requirements\\.[a-z][a-z0-9_]{0,49}");

        public Extracted {
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(sourceMessageId, "sourceMessageId");
            if (field == null || !FIELD.matcher(field).matches()) {
                throw new IllegalArgumentException("Not a field the AI may set");
            }
            if (confidence == null
                    || confidence.signum() < 0
                    || confidence.compareTo(BigDecimal.ONE) > 0
                    || confidence.stripTrailingZeros().scale() > 2) {
                throw new IllegalArgumentException("A confidence is 0.00 to 1.00, with at most two decimals");
            }
        }

        @Override
        public String toString() {
            return "LeadFields.Extracted[field=" + field + ", confidence=" + confidence + "]";
        }
    }

    /** A turn's fields: its lead, the stage entry it was made for, the action that ran it, and each field once. */
    record Turn(UUID leadId, UUID stageEntryId, UUID actionId, List<Extracted> fields) {

        public Turn {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(actionId, "actionId");
            fields = List.copyOf(fields);
            Set<String> names = new HashSet<>();
            for (Extracted each : fields) {
                if (!names.add(each.field())) throw new IllegalArgumentException("A turn sets a field once");
            }
        }
    }

    /** The lead's version after the save, and each field's outcome by its name. */
    record Saved(int leadVersion, Map<String, Outcome> outcomes) {

        public Saved {
            outcomes = Collections.unmodifiableMap(new LinkedHashMap<>(outcomes));
        }
    }
}
