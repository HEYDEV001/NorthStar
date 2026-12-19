package com.northstar.workflow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The score dashboard's reads (step 4.8, workflow-spec.md section 11, The score dashboard): the leads created in a range
 * counted by band and by origin, the open Hot leads with no logged call, and a lead's score history. Runs only inside
 * the caller's transaction (none is opened here), as an admin or a staff member, in the current tenant. RLS decides
 * which leads count: the queries name no assignee, so a staff member's figures are their assigned leads' (P11).
 *
 * <p>Counts, IDs, scores, bands and the fixed reason codes only: never a lead's field values or any text.
 */
public interface LeadScoreReads {

    /** The origins ({@code leads.origin}, data-model.md section 6), in the order the dashboard lists them. */
    List<String> ORIGINS = List.of("meta_ad", "chat_link", "direct", "manual");

    /** A history page's most rows. */
    int MAX_HISTORY_PAGE = 100;

    /**
     * The leads created from {@code from} (included) to {@code until} (excluded), deleted ones left out: how many have
     * each band, and per origin how many there are and their scores.
     *
     * @throws IllegalStateException for any caller but an admin or a staff member
     */
    Summary summary(Instant from, Instant until);

    /**
     * The open, not deleted Hot leads with no logged call on them (a {@code call} note not deleted), those created first
     * first. Whether a member has written to them is the conversation's, so the caller asks contacts.
     *
     * @throws IllegalStateException for any caller but an admin or a staff member
     */
    List<HotLead> hotLeadsWithoutCall();

    /**
     * Up to {@code limit} (1 to {@value #MAX_HISTORY_PAGE}) of the lead's scores, newest first, after {@code after}
     * (null: from the newest). Empty when the caller cannot see the lead: another member's (for staff), a deleted one,
     * another tenant's or none (P9, P11).
     *
     * @throws IllegalStateException for any caller but an admin or a staff member
     */
    Optional<HistoryPage> history(UUID leadId, Position after, int limit);

    /** The counts of a range's leads by band (unscored: no band) and by origin, every origin listed. */
    record Summary(long hot, long warm, long cold, long junk, long unscored, List<SourceStats> sources) {

        public Summary {
            sources = List.copyOf(sources);
        }

        public long leads() {
            return hot + warm + cold + junk + unscored;
        }
    }

    /** An origin's leads: how many, how many have a score, and the sum of those scores. */
    record SourceStats(String source, long leads, long scored, long scoreSum) {

        public SourceStats {
            Objects.requireNonNull(source, "source");
            if (scored < 0 || scored > leads) throw new IllegalArgumentException("scored is between 0 and leads");
        }

        /** The mean score, half-up to one decimal; null when no lead has a score. */
        public BigDecimal averageScore() {
            return scored == 0
                    ? null
                    : BigDecimal.valueOf(scoreSum).divide(BigDecimal.valueOf(scored), 1, RoundingMode.HALF_UP);
        }
    }

    /** An open Hot lead: its ID, its conversation (null when it has none) and when it was created. */
    record HotLead(UUID leadId, UUID conversationId, Instant createdAt) {

        public HotLead {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }

    /** Where a history page ends: the last row's creation time (to the microsecond, as stored) and ID. */
    record Position(Instant createdAt, UUID id) {

        public Position {
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(id, "id");
        }
    }

    /** A page of a lead's scores and where the next one starts (null when this is the last). */
    record HistoryPage(List<HistoryEntry> entries, Position next) {

        public HistoryPage {
            entries = List.copyOf(entries);
        }
    }

    /** One AI score of the lead: its band and reason codes as stored. Never its model or prompt version. */
    record HistoryEntry(UUID id, int score, String band, List<String> reasons, Instant createdAt) {

        public HistoryEntry {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(band, "band");
            Objects.requireNonNull(createdAt, "createdAt");
            reasons = List.copyOf(reasons);
        }
    }
}
