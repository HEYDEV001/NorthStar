package com.northstar.crm.internal;

import com.northstar.crm.internal.AttentionResponses.AcknowledgedResponse;
import com.northstar.crm.internal.AttentionResponses.AttentionPageResponse;
import com.northstar.crm.internal.AttentionResponses.ResolvedResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.workflow.Attention;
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
 * What needs a person (step 3.8a, workflow-spec.md section 10; build-document.md section 3, the Failed Actions screen):
 * an admin lists every item of the business, a staff member the items of leads assigned to them; another member's
 * lead's item, an unassigned or lead-less one (for staff) and another business's are the same 404 as a missing one (P9,
 * P11).
 *
 * <p>The list is newest first and paged by an opaque cursor: {@code limit} 1 to {@value Attention#MAX_PAGE} (50 by
 * default), {@code cursor} the previous page's {@code nextCursor}. Acknowledge needs an
 * {@value IdempotencyKeyHeader#NAME} header (P21): 200 with the acknowledgement, the same one for a repeat; 422
 * {@code idempotency_key_reused} when the key comes with another request. Refusals: 409 {@code retry_or_skip},
 * {@code already_acknowledged}, {@code already_handled} ({@link Attention}).
 *
 * <p>Retry and Skip (step 3.8b) need the same header: 200 with what was done ({@code retried} or {@code skipped}), the
 * same answer for a repeat, 422 {@code idempotency_key_reused} for the key with another request. Skip takes a body,
 * {@code {"reason": "<a fixed move reason>"}}. Refusals: 409 {@code acknowledge_only}, {@code already_handled},
 * {@code lead_closed}, {@code step_stale}, {@code lead_changed}, and for Retry {@code automation_paused},
 * {@code contact_opted_out}, {@code step_refused} (with {@code details.reason}) and {@code window_closed}.
 */
@RestController
class AttentionController {

    private static final String DEFAULT_LIMIT = "50";

    private final Attention attention;
    private final AttentionAcknowledgements acknowledgements;

    private final AttentionResolutions resolutions;

    AttentionController(
            Attention attention, AttentionAcknowledgements acknowledgements, AttentionResolutions resolutions) {
        this.attention = attention;
        this.acknowledgements = acknowledgements;
        this.resolutions = resolutions;
    }

    @GetMapping("/attention")
    AttentionPageResponse items(
            @RequestParam(required = false) @Size(min = 1, max = 200) String cursor,
            @RequestParam(defaultValue = DEFAULT_LIMIT) @Min(1) @Max(Attention.MAX_PAGE) int limit) {
        return AttentionPageResponse.of(attention.items(AttentionCursor.decode(cursor), limit));
    }

    @PostMapping("/attention/{kind}/{itemId}/acknowledge")
    AcknowledgedResponse acknowledge(
            @PathVariable @Size(max = 40) String kind,
            @PathVariable UUID itemId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        return AcknowledgedResponse.of(acknowledgements.acknowledge(kind, itemId, idempotencyKey));
    }

    @PostMapping("/attention/{kind}/{itemId}/retry")
    ResolvedResponse retry(
            @PathVariable @Size(max = 40) String kind,
            @PathVariable UUID itemId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        return ResolvedResponse.of(resolutions.retry(kind, itemId, idempotencyKey));
    }

    @PostMapping("/attention/{kind}/{itemId}/skip")
    ResolvedResponse skip(
            @PathVariable @Size(max = 40) String kind,
            @PathVariable UUID itemId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody SkipRequest request) {
        return ResolvedResponse.of(resolutions.skip(kind, itemId, request, idempotencyKey));
    }
}
