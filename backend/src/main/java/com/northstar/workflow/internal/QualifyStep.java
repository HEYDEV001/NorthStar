package com.northstar.workflow.internal;

import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import org.springframework.stereotype.Component;

/**
 * The {@code qualify} step (step 4.4c, workflow-spec.md section 5): it opens the AI's conversation in its stage and
 * finishes at once, creating nothing and sending nothing itself. The conversation is the AI's turns, one {@code ai.turn}
 * action per client message while the lead is in the stage entry, which the engine starts after each such message
 * through {@link com.northstar.workflow.ConversationTurns} ({@link EventDispatcher}); they belong to no step, so a turn
 * that fails never stops the stage's steps. Its settings ({@code questions}, {@code required_fields},
 * {@code max_turns}, {@code language}, {@code tone}) are read by each turn ({@link com.northstar.workflow.LeadQualification}).
 */
@Component
class QualifyStep implements StepExecutor {

    static final String TYPE = ConfigFormatV1.QUALIFY;

    @Override
    public String stepType() {
        return TYPE;
    }

    @Override
    public void start(StepRun run) {
        // Nothing to start: the client's next message starts the first turn.
    }
}
