package com.northstar.workflow.internal;

import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import java.time.Duration;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code review_request} step (step 3.6c, workflow-spec.md sections 5 and 8): one message, the step's own
 * {@code message}, sent {@code delay_hours} hours (default {@value #DEFAULT_DELAY_HOURS}) after the step starts, through
 * a timer of the step's own, so the business's quiet hours apply. When the timer fires the engine queues it as
 * {@value #SEND_REVIEW_REQUEST}, text or template by the window then; no reminder follows. A step with no message
 * schedules nothing and finishes at once: the request is the business's own words, and Northstar writes none. There is
 * no {@code review_url}: a link to the business's review page is part of its message.
 */
@Component
class ReviewRequestStep implements StepExecutor {

    static final String TYPE = "review_request";
    static final String SEND_REVIEW_REQUEST = "send_review_request";
    static final String DELAY_HOURS = "delay_hours";

    /** workflow-spec.md section 8: the review request goes 24 h after completion. */
    static final int DEFAULT_DELAY_HOURS = 24;

    private final JsonMapper json;

    ReviewRequestStep(JsonMapper json) {
        this.json = json;
    }

    @Override
    public String stepType() {
        return TYPE;
    }

    @Override
    public void start(StepRun run) {
        if (run.message() == null) return;
        run.actions().sendAfter(SEND_REVIEW_REQUEST, Duration.ofHours(delayHours(run.paramsJson())));
    }

    /** The step's delay_hours, which publishing checked is a whole number of at least 0; the default when absent. */
    private int delayHours(String paramsJson) {
        JsonNode delay = json.readTree(paramsJson).get(DELAY_HOURS);
        if (delay == null) return DEFAULT_DELAY_HOURS;
        if (!delay.isIntegralNumber() || !delay.canConvertToInt() || delay.intValue() < 0) {
            throw new IllegalStateException("A published review request's delay_hours is not a whole number of hours");
        }
        return delay.intValue();
    }
}
