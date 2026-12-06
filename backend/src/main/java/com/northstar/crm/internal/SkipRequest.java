package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.workflow.MoveReason;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * A Skip of a stopped step on the needs-attention list (step 3.8b, workflow-spec.md section 10).
 *
 * <pre>
 * {"reason": "handled_offline"}
 * </pre>
 *
 * {@code reason} is why the member skips the step: one of the fixed reason codes of a stage move ({@link MoveReason};
 * anything else is 400 {@value MoveStageRequest#REASON_INVALID}). No field holds free text.
 */
record SkipRequest(@NotNull @Size(max = 64) String reason) {

    /** The reason, or 400 {@value MoveStageRequest#REASON_INVALID}. */
    MoveReason moveReason() {
        return MoveReason.fromCode(reason)
                .orElseThrow(() -> new BadRequestException(
                        MoveStageRequest.REASON_INVALID, "The reason must be one of the fixed reason codes"));
    }
}
