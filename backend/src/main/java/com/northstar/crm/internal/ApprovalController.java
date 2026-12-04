package com.northstar.crm.internal;

import com.northstar.crm.internal.ApprovalResponses.ApprovalPageResponse;
import com.northstar.crm.internal.ApprovalResponses.DecisionResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.workflow.Approvals;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Actions waiting for review (step 3.7b, workflow-spec.md section 9; build-document.md section 3): an admin lists and
 * decides every one of the business, a staff member the {@code staff} ones of their own leads; another member's lead's
 * action, an unassigned or lead-less one (for staff) and another business's are the same 404 as a missing one (P9,
 * P11).
 *
 * <p>The list is oldest first and paged by an opaque cursor: {@code limit} 1 to {@value Approvals#MAX_PAGE} (50 by
 * default), {@code cursor} the previous page's {@code nextCursor}. Approve, reject and edit (step 3.7c) need an
 * {@value IdempotencyKeyHeader#NAME} header (P21): 200 with the action as decided, its lead's stage and (for an edit)
 * its replacement, and with the action as it is now for a repeat; 422 {@code idempotency_key_reused} when the key comes
 * with another request. Refusals: 400 {@code reason_invalid}, {@code edit_invalid}, {@code text_too_long},
 * {@code template_values_mismatch}, {@code template_values_too_large}; 403 {@code admin_only}; 409
 * {@code already_decided}, {@code lead_closed}, {@code action_stale}, {@code window_closed}, {@code contact_opted_out};
 * 422 {@code action_not_editable}, {@code edit_shape_invalid} ({@link Approvals}).
 */
@RestController
class ApprovalController {

    private static final String DEFAULT_LIMIT = "50";

    private final Approvals approvals;
    private final ApprovalDecisions decisions;

    ApprovalController(Approvals approvals, ApprovalDecisions decisions) {
        this.approvals = approvals;
        this.decisions = decisions;
    }

    @GetMapping("/approvals")
    ApprovalPageResponse waiting(
            @RequestParam(required = false) @Size(min = 1, max = 200) String cursor,
            @RequestParam(defaultValue = DEFAULT_LIMIT) @Min(1) @Max(Approvals.MAX_PAGE) int limit) {
        return ApprovalPageResponse.of(approvals.waiting(ApprovalCursor.decode(cursor), limit));
    }

    @PostMapping("/approvals/{actionId}/approve")
    DecisionResponse approve(
            @PathVariable UUID actionId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        return DecisionResponse.of(decisions.approve(actionId, idempotencyKey));
    }

    @PostMapping("/approvals/{actionId}/reject")
    DecisionResponse reject(
            @PathVariable UUID actionId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody RejectRequest request) {
        return DecisionResponse.of(decisions.reject(actionId, request, idempotencyKey));
    }

    @PostMapping("/approvals/{actionId}/edit")
    DecisionResponse edit(
            @PathVariable UUID actionId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody EditRequest request) {
        return DecisionResponse.of(decisions.edit(actionId, request, idempotencyKey));
    }
}
