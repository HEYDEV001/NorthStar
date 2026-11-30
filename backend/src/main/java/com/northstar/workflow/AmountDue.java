package com.northstar.workflow;

import java.util.OptionalLong;
import java.util.UUID;

/**
 * The port through which exit conditions read a lead's amount due (format v2's {@code amount_due}, step 3.4c,
 * workflow-spec.md section 7). The amount due is calculated from the accepted quote version and the ledger
 * (commercial-rules.md), never typed and never read from {@code leads.amount_due_paise}; quotes and the ledger belong to
 * the commercial module, which implements this, as integrations implements {@link ContactFacts}. Runs inside the
 * caller's transaction and tenant scope: the engine's, as the system actor, or a member's move.
 */
public interface AmountDue {

    /**
     * The lead's amount due in paise, or empty while it cannot be known, which makes a condition reading it unknown: the
     * engine stops at that exit, and a member's move counts it as not met. Until Phase 5 builds quotes and the ledger,
     * always empty.
     */
    OptionalLong paise(UUID leadId);
}
