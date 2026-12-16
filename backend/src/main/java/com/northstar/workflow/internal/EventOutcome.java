package com.northstar.workflow.internal;

import com.northstar.workflow.EngineMoves;
import java.util.Locale;

/**
 * What processing an engine event did ({@code events.outcome}, step 3.4a, workflow-spec.md section 6): one fixed code
 * per event, set with processed_at. {@code recorded_before_engine} is the migration's own, so it is not here.
 */
enum EventOutcome {
    NO_LEAD,
    NOT_FOUND,
    VERSION_UNSUPPORTED,
    OPTED_OUT,
    MEMBER_MOVE,
    /** A member's Retry or Skip of a stopped step (step 3.8b), already done: nothing moves, then the steps run. */
    MEMBER_STEP,
    AUTOMATION_PAUSED,
    MOVED,
    UNCHANGED,
    NOT_ALLOWED,
    NO_EXIT,
    CONDITION_FALSE,
    CONDITION_UNKNOWN,
    /** A step action's result (step 3.5a) or an AI turn's event (step 4.4a) for an earlier stage entry. */
    STALE_ENTRY,
    /** timer.fired for a timer cancelled before the engine processed it (step 3.6a). */
    TIMER_CANCELLED,
    FAILED;

    String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The outcome of an event whose work was one of the engine's moves. */
    static EventOutcome of(EngineMoves.Result result) {
        return switch (result) {
            case MOVED -> MOVED;
            case UNCHANGED -> UNCHANGED;
            case NOT_ALLOWED -> NOT_ALLOWED;
            case VERSION_UNSUPPORTED -> VERSION_UNSUPPORTED;
            case NOT_FOUND -> NOT_FOUND;
            case NO_EXIT -> NO_EXIT;
            case CONDITION_FALSE -> CONDITION_FALSE;
            case CONDITION_UNKNOWN -> CONDITION_UNKNOWN;
        };
    }
}
