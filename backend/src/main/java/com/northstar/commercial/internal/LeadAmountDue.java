package com.northstar.commercial.internal;

import com.northstar.workflow.AmountDue;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * The engine's {@link AmountDue} port (step 3.4c), answered by the module that will own quotes and the ledger. No quote
 * or ledger entry exists before Phase 5, so a lead's amount due cannot be known yet and every answer is empty: a
 * condition reading {@code amount_due} is unknown, the engine stops at it and a member's move counts it as not met.
 * Phase 5 calculates it here from the accepted quote version and the ledger (commercial-rules.md), never from
 * {@code leads.amount_due_paise}.
 */
@Component
class LeadAmountDue implements AmountDue {

    @Override
    public OptionalLong paise(UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        return OptionalLong.empty();
    }
}
