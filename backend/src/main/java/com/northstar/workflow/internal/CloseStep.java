package com.northstar.workflow.internal;

import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import org.springframework.stereotype.Component;

/**
 * The {@code close} step (step 3.5c, workflow-spec.md section 5), the first executor built: it queues the step's
 * thank-you, its own {@code message}, to the lead's client as {@value #SEND_THANK_YOU}, through the engine's
 * {@code ClientMessages} port, which chooses text or template by the window (step 3.5b). A step with no message creates
 * nothing and finishes at once: the thank-you is the business's own words, and Northstar writes none.
 *
 * <p>Marking the lead complete is entering Completed, which closes it (section 3), so the step moves nothing. Its
 * {@code send_purchase_event} switch does nothing until step 7.3 builds Meta's Purchase event as the step's
 * {@code send_purchase_event} action.
 */
@Component
class CloseStep implements StepExecutor {

    static final String TYPE = "close";
    static final String SEND_THANK_YOU = "send_thank_you";

    @Override
    public String stepType() {
        return TYPE;
    }

    @Override
    public void start(StepRun run) {
        if (run.message() == null) return;
        // A send that cannot be queued stops the step with its reason once this returns; nothing is sent.
        run.actions().send(SEND_THANK_YOU);
    }
}
