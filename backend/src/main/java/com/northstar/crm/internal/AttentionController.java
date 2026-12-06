package com.northstar.crm.internal;

import com.northstar.crm.internal.AttentionResponses.AcknowledgedResponse;
import com.northstar.crm.internal.AttentionResponses.AttentionPageResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.workflow.Attention;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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
 * {@code already_acknowledged}, {@code already_handled} ({@link Attention}). Retry and Skip are step 3.8b's.
 */
@RestController
class AttentionController {

    private static final String DEFAULT_LIMIT = "50";

    private final Attention attention;
    private final AttentionAcknowledgements acknowledgements;

    AttentionController(Attention attention, AttentionAcknowledgements acknowledgements) {
        this.attention = attention;
        this.acknowledgements = acknowledgements;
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
}
