package com.northstar.ai.internal;

import com.northstar.ai.MediaUnderstanding;
import com.northstar.workflow.ActionOutcome;

/**
 * The {@code none} adapter (step 4.5b, integration-specs.md section 6), the only one until step 4.1b: it calls nothing
 * and answers every file as a permanent failure, so the turn goes on without its text and the AI asks the client to type.
 */
final class NoMediaUnderstanding implements MediaUnderstanding {

    /** Why no file has a text. */
    static final String NOT_CONFIGURED = "media_understanding_not_configured";

    @Override
    public Result transcribe(Audio audio) {
        return notConfigured();
    }

    @Override
    public Result describe(Image image) {
        return notConfigured();
    }

    private static Failed notConfigured() {
        return new Failed((ActionOutcome.Failed) ActionOutcome.permanent(NOT_CONFIGURED));
    }
}
