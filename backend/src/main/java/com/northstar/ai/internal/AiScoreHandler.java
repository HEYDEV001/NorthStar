package com.northstar.ai.internal;

import com.northstar.workflow.ActionHandler;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRecipient;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.LeadScores;
import com.northstar.workflow.RetryPolicy;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The {@value #TYPE} action (step 4.6b, workflow-spec.md sections 5, 9, 10 and 11): the {@code score} step's
 * {@value LeadScores#ACTION_NAME}, one model call that scores a lead. The work is {@link AiScoreRunner}'s, looked up when
 * a score runs, as a turn's is.
 *
 * <p>It messages no one, so it has no recipient: an opt-out or a take over never cancels it. It is not automated, so a
 * paused business or platform does not hold it (section 13), as it reaches no client, and it never waits for review
 * (section 9). Its retries are a turn's (section 10); a final failure stops the step, which the needs-attention list
 * offers to retry or skip.
 */
@Component
class AiScoreHandler implements ActionHandler {

    static final String TYPE = LeadScores.ACTION_TYPE;

    private final ObjectProvider<AiScoreRunner> runner;

    AiScoreHandler(ObjectProvider<AiScoreRunner> runner) {
        this.runner = runner;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public ActionRecipient recipient() {
        return ActionRecipient.NONE;
    }

    /** A score reaches no client: a paused business or platform does not hold it. */
    @Override
    public boolean automated(String payloadJson) {
        return false;
    }

    @Override
    public RetryPolicy retryPolicy() {
        return AiTurnHandler.RETRY_POLICY;
    }

    @Override
    public Duration timeout() {
        return AiTurnHandler.TIMEOUT;
    }

    @Override
    public ActionOutcome execute(ActionRequest request) {
        return runner.getObject().execute(request, LeadScores.Order.parse(request.payloadJson()));
    }
}
