package com.northstar.workflow;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A lead's AI score (step 4.6b, workflow-spec.md section 11, How step 4.6b scores a lead): what the {@code score} step's
 * {@value #ACTION_NAME} action carries, and the score's use. Runs only inside the caller's transaction, as the system
 * actor, in the lead's tenant. The AI proposes a score and its reasons; this decides whether they are used, and the band
 * by the step's thresholds. The score, band and reasons are never sent to the client: logs carry IDs and the band only.
 */
public interface LeadScores {

    /** The {@code score} step's action name (workflow-spec.md section 5), which an exit may wait for. */
    String ACTION_NAME = "score_lead";

    /** Its action type, whose handler is the ai module's. */
    String ACTION_TYPE = "ai.score";

    /** The lead has left the step's stage entry, other than for Needs Human: the score is dropped. */
    String STALE_ENTRY = "stale_entry";

    /** No such lead in the business, or a deleted one. */
    String NOT_FOUND = "not_found";

    /** This action's score is already used (P1). */
    String ALREADY_SCORED = "already_scored";

    /**
     * Why the lead is not scored by this action now ({@link #STALE_ENTRY}, {@link #NOT_FOUND} or {@link #ALREADY_SCORED}),
     * or empty when it is. A plain read that takes no lock: {@link #save} checks again under the lead's lock.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Optional<String> check(UUID leadId, UUID stageEntryId, UUID actionId);

    /**
     * Uses a score, after the caller has locked the lead's contact and conversation (section 6's order); it locks the
     * lead's row itself. While the lead is in the score's stage entry, or in Needs Human having left from it: the lead's
     * score, band and reasons in one update that checks the version it read and raises it by one (P7), and one history
     * row (P1). Otherwise, or when this action's score is already used, nothing is written.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Outcome save(Score score);

    /** A band (data-model.md section 6), {@code junk} aside: that one follows the stage, never a score. */
    enum Band {
        HOT,
        WARM,
        COLD;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Why the model scored a lead as it did (workflow-spec.md section 11): fixed codes from the scoring prompt's list,
     * never the model's own text.
     */
    enum Reason {
        CLEAR_NEEDS,
        VAGUE_NEEDS,
        READY_TO_BOOK,
        JUST_BROWSING,
        ENGAGED,
        DISENGAGED,
        COMPARING_PROVIDERS,
        SUSPICIOUS_CONTENT,
        NOT_A_REAL_ENQUIRY;

        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** The reason with this code; an adapter treats an unknown code as output that fails the schema. */
        public static Reason fromCode(String code) {
            for (Reason reason : values()) {
                if (reason.code().equals(code)) return reason;
            }
            throw new IllegalArgumentException("Unknown score reason");
        }
    }

    /**
     * A {@code score} step's {@code band_thresholds} (sections 5 and 15): a score at or above {@code hot} is Hot, at or
     * above {@code warm} Warm, else Cold.
     */
    record Thresholds(int hot, int warm) {

        /** A step without {@code band_thresholds} (section 14's template values). */
        public static final Thresholds DEFAULT = new Thresholds(75, 50);

        public Thresholds {
            if (hot < 0 || hot > 100 || warm < 0 || warm > 100 || hot <= warm) {
                throw new IllegalArgumentException("Thresholds are 0 to 100, hot above warm");
            }
        }

        public Band band(int score) {
            requireScore(score);
            if (score >= hot) return Band.HOT;
            return score >= warm ? Band.WARM : Band.COLD;
        }
    }

    /**
     * The {@value #ACTION_NAME} action's payload (IDs and the step's thresholds only): the lead, the stage entry the step
     * runs in, and the band thresholds from the lead's own version.
     */
    record Order(UUID leadId, UUID stageEntryId, Thresholds thresholds) {

        private static final JsonMapper JSON = JsonMapper.builder().build();

        public Order {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(thresholds, "thresholds");
        }

        public String json() {
            ObjectNode payload = JSON.createObjectNode();
            payload.put("lead_id", leadId.toString());
            payload.put("stage_entry_id", stageEntryId.toString());
            payload.put("hot", thresholds.hot());
            payload.put("warm", thresholds.warm());
            return JSON.writeValueAsString(payload);
        }

        /** @throws IllegalArgumentException for a payload of another shape */
        public static Order parse(String json) {
            JsonNode payload = JSON.readTree(json);
            if (payload == null || !payload.isObject()) throw new IllegalArgumentException("Not a score's payload");
            return new Order(
                    id(payload, "lead_id"),
                    id(payload, "stage_entry_id"),
                    new Thresholds(integer(payload, "hot"), integer(payload, "warm")));
        }

        private static UUID id(JsonNode payload, String member) {
            JsonNode value = payload.get(member);
            if (value == null || !value.isString()) throw new IllegalArgumentException("Not a score's payload");
            return UUID.fromString(value.stringValue());
        }

        private static int integer(JsonNode payload, String member) {
            JsonNode value = payload.get(member);
            if (value == null || !value.isInt()) throw new IllegalArgumentException("Not a score's payload");
            return value.intValue();
        }
    }

    /**
     * A score to use: the order it answers, the action that made it, the score (0 to 100), its reasons (1 to 5, each
     * once, most important first), and the model and prompt version that gave it. toString shows IDs only.
     */
    record Score(Order order, UUID actionId, int score, List<Reason> reasons, String model, String promptVersion) {

        public Score {
            Objects.requireNonNull(order, "order");
            Objects.requireNonNull(actionId, "actionId");
            requireScore(score);
            reasons = List.copyOf(reasons);
            if (reasons.isEmpty() || reasons.size() > 5 || new HashSet<>(reasons).size() != reasons.size()) {
                throw new IllegalArgumentException("A score has 1 to 5 reasons, each once");
            }
            Objects.requireNonNull(model, "model");
            if (model.isBlank() || model.length() > 200) throw new IllegalArgumentException("A model's name");
            Objects.requireNonNull(promptVersion, "promptVersion");
        }

        @Override
        public String toString() {
            return "LeadScores.Score[leadId=" + order.leadId() + ", actionId=" + actionId + "]";
        }
    }

    /** What {@link #save} came to. */
    sealed interface Outcome {}

    /** The score is the lead's now, in this band, at this version. */
    record Saved(Band band, int leadVersion) implements Outcome {

        public Saved {
            Objects.requireNonNull(band, "band");
        }
    }

    /** Nothing was written, for this reason ({@link #STALE_ENTRY}, {@link #NOT_FOUND} or {@link #ALREADY_SCORED}). */
    record Skipped(String code) implements Outcome {

        public Skipped {
            Objects.requireNonNull(code, "code");
        }
    }

    private static void requireScore(int score) {
        if (score < 0 || score > 100) throw new IllegalArgumentException("A score is 0 to 100");
    }
}
