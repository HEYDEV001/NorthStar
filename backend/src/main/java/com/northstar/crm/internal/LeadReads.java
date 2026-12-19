package com.northstar.crm.internal;

import com.northstar.crm.internal.LeadResponses.LeadResponse;
import com.northstar.crm.internal.LeadResponses.ScoreHistoryItemResponse;
import com.northstar.crm.internal.LeadResponses.ScoreHistoryPageResponse;
import com.northstar.crm.internal.LeadResponses.TimelineItemResponse;
import com.northstar.crm.internal.LeadResponses.TimelinePageResponse;
import com.northstar.crm.internal.NoteTaskResponses.NoteResponse;
import com.northstar.crm.internal.NoteTaskResponses.NotesPageResponse;
import com.northstar.workflow.LeadNotes;
import com.northstar.workflow.LeadScoreReads;
import com.northstar.workflow.Timeline;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * The leads API's reads (step 3.3b): a lead, a page of its timeline, a page of its notes (step 3.9b) and a page of its
 * AI scores (step 4.8), each in its own read-only transaction, as the caller may see them (RLS: a staff member only their own leads). Empty for a lead
 * they cannot see, a deleted one or none, which the controller answers with the same 404 (P9, P11).
 */
@Service
class LeadReads {

    private final LeadViews views;
    private final Timeline timeline;
    private final LeadNotes notes;
    private final LeadScoreReads scores;
    private final JsonMapper json;
    private final TransactionTemplate readOnly;

    LeadReads(
            LeadViews views,
            Timeline timeline,
            LeadNotes notes,
            LeadScoreReads scores,
            JsonMapper json,
            PlatformTransactionManager transactionManager) {
        this.views = views;
        this.timeline = timeline;
        this.notes = notes;
        this.scores = scores;
        this.json = json;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    Optional<LeadResponse> lead(UUID leadId) {
        return readOnly.execute(status -> views.lead(leadId));
    }

    Optional<TimelinePageResponse> timeline(UUID leadId, Timeline.Position after, int limit) {
        return readOnly.execute(status -> timeline.page(leadId, after, limit)
                .map(page -> new TimelinePageResponse(
                        page.entries().stream()
                                .map(entry -> TimelineItemResponse.of(entry, json))
                                .toList(),
                        TimelineCursor.encode(leadId, page.next()),
                        page.stageNames())));
    }

    /** A page of the lead's notes, newest first (step 3.9b). */
    Optional<NotesPageResponse> notes(UUID leadId, LeadNotes.Position after, int limit) {
        return readOnly.execute(status -> notes.page(leadId, after, limit)
                .map(page -> new NotesPageResponse(
                        page.notes().stream().map(NoteResponse::of).toList(),
                        NotesCursor.encode(leadId, page.next()))));
    }

    /** A page of the lead's AI scores, newest first (step 4.8). */
    Optional<ScoreHistoryPageResponse> scoreHistory(UUID leadId, LeadScoreReads.Position after, int limit) {
        return readOnly.execute(status -> scores.history(leadId, after, limit)
                .map(page -> new ScoreHistoryPageResponse(
                        page.entries().stream()
                                .map(ScoreHistoryItemResponse::of)
                                .toList(),
                        ScoreHistoryCursor.encode(leadId, page.next()))));
    }
}
