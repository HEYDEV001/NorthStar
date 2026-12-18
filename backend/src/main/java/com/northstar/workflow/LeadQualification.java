package com.northstar.workflow;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * What qualifying a lead needs to know (step 4.3b, workflow-spec.md section 11): what is known of it so far, and the
 * settings of its own workflow version's {@code qualify} step (W36). Runs only inside the caller's transaction, as the
 * system actor, in the lead's tenant. A plain read that takes no lock.
 */
public interface LeadQualification {

    /**
     * The lead, with the settings that apply in this stage: the stage's {@code qualify} step's or, when it has none,
     * the version's first one's ({@link Settings#NONE} when the version has no such step, or the engine cannot run it).
     * Empty for no such lead in the current business, or a deleted one.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Optional<Qualification> read(UUID leadId, String stage);

    /**
     * A lead: when it was created, whether the engine can run its workflow version, its fields that have a value, by
     * the names a config uses (section 7: {@code service}, {@code date}, {@code time}, {@code location},
     * {@code budget} in paise and {@code requirements.<key>}; never its score, band or source), and the settings. The
     * values are the client's words: never logged.
     */
    record Qualification(Instant createdAt, boolean versionSupported, Map<String, JsonNode> fields, Settings settings) {

        public Qualification {
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(settings, "settings");
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }

        @Override
        public String toString() {
            return "LeadQualification.Qualification[versionSupported=" + versionSupported + ", fields="
                    + fields.keySet() + "]";
        }
    }

    /** The AI's turns in a stage entry when the {@code qualify} step sets no {@code max_turns} (step 4.4c). */
    int DEFAULT_MAX_TURNS = 20;

    /**
     * A {@code qualify} step's settings (section 15): its questions, its required fields, its language and tone (null:
     * not set), and since step 4.4c its {@code max_turns} ({@value #DEFAULT_MAX_TURNS} when not set). The business's own
     * text: never logged.
     */
    record Settings(List<String> questions, List<String> requiredFields, String language, String tone, int maxTurns) {

        /** No {@code qualify} step, or one with no settings. */
        public static final Settings NONE = new Settings(List.of(), List.of(), null, null);

        public Settings {
            questions = List.copyOf(questions);
            requiredFields = List.copyOf(requiredFields);
            if (maxTurns < 1) throw new IllegalArgumentException("max_turns is at least 1");
        }

        /** Settings with the default {@code max_turns}. */
        public Settings(List<String> questions, List<String> requiredFields, String language, String tone) {
            this(questions, requiredFields, language, tone, DEFAULT_MAX_TURNS);
        }

        @Override
        public String toString() {
            return "LeadQualification.Settings[questions=" + questions.size() + ", requiredFields=" + requiredFields
                    + ", maxTurns=" + maxTurns + "]";
        }
    }
}
