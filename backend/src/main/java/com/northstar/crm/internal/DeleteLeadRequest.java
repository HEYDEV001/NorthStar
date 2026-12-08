package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.workflow.DeleteReason;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * An admin's deletion of a lead (step 3.9a, workflow-spec.md section 3).
 *
 * <pre>
 * {"reason": "duplicate_lead"}
 * </pre>
 *
 * {@code reason} is one of the fixed codes ({@link DeleteReason}; anything else is 400
 * {@value MoveStageRequest#REASON_INVALID}). No field holds free text.
 */
record DeleteLeadRequest(@NotNull @Size(max = 64) String reason) {

    /** The reason, or 400 {@value MoveStageRequest#REASON_INVALID}. */
    DeleteReason deleteReason() {
        return DeleteReason.fromCode(reason)
                .orElseThrow(() -> new BadRequestException(
                        MoveStageRequest.REASON_INVALID,
                        "The reason must be one of the fixed reason codes for a deletion"));
    }
}
