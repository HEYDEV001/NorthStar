package com.northstar.crm.internal;

import com.northstar.contacts.ManualContacts.ContactView;
import com.northstar.workflow.LeadEntry;
import com.northstar.workflow.LeadEntry.LeadView;
import com.northstar.workflow.LeadScoreReads;
import com.northstar.workflow.LeadTasks;
import com.northstar.workflow.LeadTimers;
import com.northstar.workflow.Timeline;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON shapes of the leads API (steps 2.10 and 3.3b). Every field is always present, null when it has no value. toString
 * shows IDs and codes only, never the contact's phone, name or email.
 */
final class LeadResponses {

    private LeadResponses() {}

    /**
     * A lead and its contact (steps 2.10 and 3.3b). conversationId stays null until the client writes (step 2.4b links
     * it then); previousStage is set only in Needs Human, closedAt only in a closing stage; the stage names come from the
     * lead's own version, null for a version the engine cannot run. openTimers are its scheduled timers, by fire time
     * (step 3.9a); openTasks its open tasks, by due time with none last (step 3.9b). returning is true for a returning
     * contact's lead, and earlierLeads are the contact's other leads the caller can see, newest first (step 3.10, W2):
     * never the ID of a lead the caller cannot see. junkRule is the filter rule that sent the lead to Junk, with its
     * reason from the lead's own version (step 4.6a, W9), null unless it is there for a filter rule. score, band and
     * scoreReasons are the AI's latest score, its band ({@code junk} while in Junk) and its reasons' codes, most important
     * first (step 4.6b); null until scored, the {@code junk} band aside.
     */
    record LeadResponse(
            UUID id,
            String stage,
            String stageName,
            String previousStage,
            String previousStageName,
            Instant stageEnteredAt,
            Instant closedAt,
            int version,
            String origin,
            UUID workflowVersionId,
            UUID assignedMembershipId,
            UUID conversationId,
            Instant createdAt,
            ContactResponse contact,
            List<OpenTimerResponse> openTimers,
            List<NoteTaskResponses.TaskResponse> openTasks,
            boolean returning,
            List<EarlierLeadResponse> earlierLeads,
            JunkRuleResponse junkRule,
            Integer score,
            String band,
            List<String> scoreReasons) {

        static LeadResponse of(
                LeadView lead,
                ContactView contact,
                List<LeadTimers.OpenTimer> timers,
                List<LeadTasks.Task> tasks,
                List<LeadEntry.EarlierLead> earlier) {
            return new LeadResponse(
                    lead.id(),
                    lead.stage(),
                    lead.stageName(),
                    lead.previousStage(),
                    lead.previousStageName(),
                    lead.stageEnteredAt(),
                    lead.closedAt(),
                    lead.version(),
                    lead.origin(),
                    lead.workflowVersionId(),
                    lead.assignedMembershipId(),
                    lead.conversationId(),
                    lead.createdAt(),
                    ContactResponse.of(contact),
                    timers.stream().map(OpenTimerResponse::of).toList(),
                    tasks.stream().map(NoteTaskResponses.TaskResponse::of).toList(),
                    lead.returning(),
                    earlier.stream().map(EarlierLeadResponse::of).toList(),
                    lead.junkRuleId() == null ? null : new JunkRuleResponse(lead.junkRuleId(), lead.junkReason()),
                    lead.score(),
                    lead.band(),
                    lead.scoreReasons());
        }
    }

    /**
     * The filter rule that sent a lead to Junk (step 4.6a, W9): its ID and its reason, the business's own text from the
     * lead's version (null for a version the engine cannot run). toString leaves the reason out.
     */
    record JunkRuleResponse(String id, String reason) {

        @Override
        public String toString() {
            return "JunkRuleResponse[id=" + id + "]";
        }
    }

    /** Another lead of the same contact that the caller can see (step 3.10, W2). */
    record EarlierLeadResponse(UUID id, String stage, String stageName, Instant createdAt, Instant closedAt) {

        static EarlierLeadResponse of(LeadEntry.EarlierLead lead) {
            return new EarlierLeadResponse(
                    lead.id(), lead.stage(), lead.stageName(), lead.createdAt(), lead.closedAt());
        }
    }

    /**
     * A timer of the lead still to fire (step 3.9a): its type and attempt, when it is due and when it will fire, and
     * since when the business's paused automation has held it (null unless held).
     */
    record OpenTimerResponse(UUID id, String type, int attempt, Instant dueAt, Instant fireAt, Instant heldSince) {

        static OpenTimerResponse of(LeadTimers.OpenTimer timer) {
            return new OpenTimerResponse(
                    timer.id(), timer.type(), timer.attempt(), timer.dueAt(), timer.fireAt(), timer.heldSince());
        }
    }

    /**
     * A page of a lead's timeline (step 3.3b), newest first, with the names of its version's stages for the rows'
     * stage keys.
     */
    record TimelinePageResponse(List<TimelineItemResponse> items, String nextCursor, Map<String, String> stageNames) {}

    /** One timeline row; data is the stored JSON object (IDs, stage keys, codes, numbers and times, never text). */
    record TimelineItemResponse(
            UUID id,
            String type,
            String actorType,
            UUID actorMembershipId,
            String refTable,
            UUID refId,
            String summary,
            JsonNode data,
            Instant occurredAt) {

        static TimelineItemResponse of(Timeline.Entry entry, JsonMapper json) {
            return new TimelineItemResponse(
                    entry.id(),
                    entry.type(),
                    entry.actorType(),
                    entry.actorMembershipId(),
                    entry.refTable(),
                    entry.refId(),
                    entry.summary(),
                    json.readTree(entry.data()),
                    entry.occurredAt());
        }
    }

    record ContactResponse(UUID id, String phone, String name, String email, String consentState, Instant optedOutAt) {

        static ContactResponse of(ContactView contact) {
            return new ContactResponse(
                    contact.id(),
                    contact.phone(),
                    contact.name(),
                    contact.email(),
                    contact.consentState(),
                    contact.optedOutAt());
        }

        @Override
        public String toString() {
            return "ContactResponse[id=" + id + ", consentState=" + consentState + "]";
        }
    }

    /** A page of the lead's AI scores, newest first (step 4.8, workflow-spec.md section 11). */
    record ScoreHistoryPageResponse(List<ScoreHistoryItemResponse> items, String nextCursor) {}

    /** One AI score: never its model or prompt version. */
    record ScoreHistoryItemResponse(UUID id, int score, String band, List<String> reasons, Instant createdAt) {

        static ScoreHistoryItemResponse of(LeadScoreReads.HistoryEntry entry) {
            return new ScoreHistoryItemResponse(
                    entry.id(), entry.score(), entry.band(), entry.reasons(), entry.createdAt());
        }
    }
}
