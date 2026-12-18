package com.northstar.workflow.internal;

import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import org.springframework.stereotype.Component;

/**
 * The {@code score} step (step 4.6, workflow-spec.md section 5): the business's filter rules, then the AI's score on a
 * lead that passes. The filter rules are the engine's own ({@link StepRunner} evaluates them before this executor
 * starts, and a true one sends the lead to Junk instead, step 4.6a), so this executor starts only for a lead that
 * passed them, or that a member restored from Junk.
 *
 * <p>Until step 4.6b builds the AI's score (its {@code score_lead} action) it creates nothing and the step finishes at
 * once. Its {@code send_lead_event}, Meta's Lead event when {@code meta_lead_event} is on, waits for step 7.3.
 */
@Component
class ScoreStep implements StepExecutor {

    static final String TYPE = ConfigFormatV1.SCORE;

    @Override
    public String stepType() {
        return TYPE;
    }

    @Override
    public void start(StepRun run) {
        // Nothing yet: step 4.6b creates the score_lead action here.
    }
}
