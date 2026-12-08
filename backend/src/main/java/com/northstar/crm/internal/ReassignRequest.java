package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.workflow.ReassignReason;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * An admin's reassignment of a lead (step 3.9a, workflow-spec.md section 3).
 *
 * <pre>
 * {"membershipId": "…", "reason": "member_left"}
 * </pre>
 *
 * {@code membershipId} is the new assignee, an active member of the business; {@code reason} one of the fixed codes
 * ({@link ReassignReason}; anything else is 400 {@value MoveStageRequest#REASON_INVALID}). No field holds free text.
 */
record ReassignRequest(
        @NotNull UUID membershipId, @NotNull @Size(max = 64) String reason) {

    /** The reason, or 400 {@value MoveStageRequest#REASON_INVALID}. */
    ReassignReason reassignReason() {
        return ReassignReason.fromCode(reason)
                .orElseThrow(() -> new BadRequestException(
                        MoveStageRequest.REASON_INVALID,
                        "The reason must be one of the fixed reason codes for a reassignment"));
    }
}
