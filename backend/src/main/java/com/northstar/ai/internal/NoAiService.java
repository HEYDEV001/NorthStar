package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import com.northstar.workflow.ActionOutcome;

/**
 * The {@code none} provider (step 4.4b, integration-specs.md section 6): it calls nothing, and answers every turn as a
 * permanent failure, so the turn fails at once and its lead goes to a person rather than wait for an answer that cannot
 * come.
 */
final class NoAiService implements AiService {

    /** Why every turn fails. */
    static final String NOT_CONFIGURED = "ai_not_configured";

    @Override
    public Result turn(TurnRequest request) {
        return new Failed((ActionOutcome.Failed) ActionOutcome.permanent(NOT_CONFIGURED));
    }

    /** Every score fails the same way, so the score step stops for Retry or Skip (step 4.6b). */
    @Override
    public ScoreResult score(ScoreRequest request) {
        return new Failed((ActionOutcome.Failed) ActionOutcome.permanent(NOT_CONFIGURED));
    }
}
