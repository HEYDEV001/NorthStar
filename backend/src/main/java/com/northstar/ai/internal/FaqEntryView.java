package com.northstar.ai.internal;

import java.time.Instant;
import java.util.UUID;

/**
 * An entry of the business's FAQ as its admins see it (step 4.3a). {@code updatedByMembershipId} is the admin who saved
 * it last. The text is the business's: toString leaves it out.
 */
record FaqEntryView(
        UUID id,
        String question,
        String answer,
        boolean isActive,
        UUID updatedByMembershipId,
        Instant createdAt,
        Instant updatedAt) {

    @Override
    public String toString() {
        return "FaqEntryView[id=" + id + ", isActive=" + isActive + "]";
    }
}
