package com.northstar.workflow.internal;

import com.northstar.workflow.LeadScores;
import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code score} step (step 4.6, workflow-spec.md section 5): the business's filter rules, then the AI's score on a
 * lead that passes. The filter rules are the engine's own ({@link StepRunner} evaluates them before this executor
 * starts, and a true one sends the lead to Junk instead, step 4.6a), so this executor starts only for a lead that
 * passed them, or that a member restored from Junk.
 *
 * <p>It creates the step's {@value LeadScores#ACTION_NAME} action (step 4.6b, section 11), which the step waits for:
 * the lead, the stage entry and the step's band thresholds from the lead's own version (hot 75 and warm 50 when it sets
 * none). The action messages no one, so it has no recipient. Its {@code send_lead_event}, Meta's Lead event when
 * {@code meta_lead_event} is on, waits for step 7.3.
 */
@Component
class ScoreStep implements StepExecutor {

    static final String TYPE = ConfigFormatV1.SCORE;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public String stepType() {
        return TYPE;
    }

    @Override
    public void start(StepRun run) {
        LeadScores.Order order = new LeadScores.Order(run.leadId(), run.stageEntryId(), thresholds(run.paramsJson()));
        run.actions().create(LeadScores.ACTION_NAME, LeadScores.ACTION_TYPE, order.json(), false);
    }

    /** The step's {@code band_thresholds}, which the version's check has made whole numbers 0 to 100, hot above warm. */
    static LeadScores.Thresholds thresholds(String paramsJson) {
        JsonNode bands = JSON.readTree(paramsJson).get("band_thresholds");
        if (bands == null || bands.isNull()) return LeadScores.Thresholds.DEFAULT;
        return new LeadScores.Thresholds(
                bands.get("hot").intValue(), bands.get("warm").intValue());
    }
}
