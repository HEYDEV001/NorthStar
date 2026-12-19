package com.northstar.reporting.internal;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * The score dashboard (step 4.8, workflow-spec.md section 11, The score dashboard): counts, IDs and averages only, never
 * a lead's field values or any text. {@code from} and {@code to} are the dates used, in the business's timezone.
 */
record ScoreDashboardResponse(
        String from,
        String to,
        String timezone,
        long leads,
        BandsResponse bands,
        List<SourceResponse> sources,
        NotContactedResponse notContacted) {

    /** How many of the range's leads have each band; unscored: none. */
    record BandsResponse(long hot, long warm, long cold, long junk, long unscored) {}

    /** An origin's leads in the range: how many, how many are scored, and their mean score (null: none scored). */
    record SourceResponse(String source, long leads, long scored, BigDecimal averageScore) {}

    /** The Hot leads no member has contacted, whatever the range: how many, and the first of them by creation. */
    record NotContactedResponse(long count, List<UUID> leadIds) {}
}
