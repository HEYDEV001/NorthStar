package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.workflow.MoveReason;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * A rejection of an action waiting for review (step 3.7b, workflow-spec.md section 9).
 *
 * <pre>
 * {"reason": "price_too_high"}
 * </pre>
 *
 * {@code reason} is the lead's move to Needs Human's reason: one of the fixed reason codes of a stage move
 * ({@link MoveReason}; anything else is 400 {@value MoveStageRequest#REASON_INVALID}). No field holds free text.
 */
record RejectRequest(@NotNull @Size(max = 64) String reason) {

    /** The reason, or 400 {@value MoveStageRequest#REASON_INVALID}. */
    MoveReason moveReason() {
        return MoveReason.fromCode(reason)
                .orElseThrow(() -> new BadRequestException(
                        MoveStageRequest.REASON_INVALID, "The reason must be one of the fixed reason codes"));
    }
}
