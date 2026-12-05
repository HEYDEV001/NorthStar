package com.northstar.crm.internal;

import com.northstar.workflow.ActionDrafts;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.LeadMoves;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The approvals API's bodies (step 3.7b, workflow-spec.md section 9). Times are UTC instants; every code is a fixed
 * one. A draft holds the client's message text: it is shown, never logged (toString shows its kind only).
 */
final class ApprovalResponses {

    private ApprovalResponses() {}

    /** A page of waiting actions, oldest first, and the cursor of the next page (null on the last). */
    record ApprovalPageResponse(List<ApprovalItemResponse> items, String nextCursor) {

        static ApprovalPageResponse of(Approvals.Page page) {
            return new ApprovalPageResponse(
                    page.items().stream().map(ApprovalItemResponse::of).toList(), ApprovalCursor.encode(page.next()));
        }
    }

    /**
     * A waiting action: its lead (null for an admin's lead-less one) and the lead's stage, the step action's name (null
     * for one no step created), its type, who may approve it, its mode, when it was created, its draft (null when it
     * sends nothing the caller may read), and its reminders (step 3.7d), by attempt.
     */
    record ApprovalItemResponse(
            UUID id,
            UUID leadId,
            String stage,
            String stageName,
            String action,
            String type,
            String approval,
            String mode,
            Instant createdAt,
            DraftResponse draft,
            List<ReminderResponse> reminders) {

        static ApprovalItemResponse of(Approvals.Waiting waiting) {
            return new ApprovalItemResponse(
                    waiting.actionId(),
                    waiting.leadId(),
                    waiting.stage(),
                    waiting.stageName(),
                    waiting.action(),
                    waiting.type(),
                    waiting.approval(),
                    waiting.mode(),
                    waiting.createdAt(),
                    waiting.draft() == null ? null : DraftResponse.of(waiting.draft()),
                    waiting.reminders().stream().map(ReminderResponse::of).toList());
        }
    }

    /**
     * A reminder of a waiting action (step 3.7d, W35): its attempt, who it goes to ({@code assignee} with the
     * membership, or {@code admins}), when it fires or fired, its status, and when it fired (null until then).
     */
    record ReminderResponse(int attempt, String to, UUID membershipId, Instant fireAt, String status, Instant firedAt) {

        static ReminderResponse of(Approvals.Reminder reminder) {
            return new ReminderResponse(
                    reminder.attempt(),
                    reminder.to(),
                    reminder.membershipId(),
                    reminder.fireAt(),
                    reminder.status(),
                    reminder.firedAt());
        }
    }

    /**
     * A send's draft: {@code text} or {@code template}, its text, and a template's name, language and values (step
     * 3.7c: positional or named, the other null).
     */
    record DraftResponse(String kind, String text, TemplateResponse template) {

        static DraftResponse of(ActionDrafts.Draft draft) {
            return new DraftResponse(
                    draft.kind(),
                    draft.text(),
                    draft.templateName() == null
                            ? null
                            : new TemplateResponse(
                                    draft.templateName(),
                                    draft.templateLanguage(),
                                    draft.values(),
                                    draft.namedValues()));
        }

        @Override
        public String toString() {
            return "DraftResponse[kind=" + kind + "]";
        }
    }

    record TemplateResponse(String name, String language, List<String> values, Map<String, String> namedValues) {

        @Override
        public String toString() {
            return "TemplateResponse[name=" + name + ", language=" + language + "]";
        }
    }

    /**
     * A decision's answer: the action as decided (or as it now is, for a repeat), its lead's stage (or null), and the
     * action that replaces it in its step (an edit's new send, step 3.7c; or null).
     */
    record DecisionResponse(ActionResponse action, LeadStageResponse lead, ActionResponse replacement) {

        static DecisionResponse of(Approvals.Decided decided) {
            return new DecisionResponse(
                    ActionResponse.of(decided.action()),
                    decided.lead() == null ? null : LeadStageResponse.of(decided.lead()),
                    decided.replacement() == null ? null : ActionResponse.of(decided.replacement()));
        }
    }

    /** An action's state after a decision; reviewDecision, approverMembershipId and decidedAt are set together. */
    record ActionResponse(
            UUID id,
            UUID leadId,
            String type,
            String status,
            String mode,
            String approval,
            String reviewDecision,
            UUID approverMembershipId,
            Instant decidedAt,
            String cancelReason,
            Instant createdAt) {

        static ActionResponse of(ActionView action) {
            return new ActionResponse(
                    action.id(),
                    action.leadId(),
                    action.type(),
                    action.status(),
                    action.mode(),
                    action.approval(),
                    action.reviewDecision(),
                    action.approverMembershipId(),
                    action.approvedAt(),
                    action.cancelReason(),
                    action.createdAt());
        }
    }

    /** The lead's stage after a decision (Needs Human after a rejection that moved it), and its version (P7). */
    record LeadStageResponse(
            UUID id, String stage, String previousStage, Instant stageEnteredAt, Instant closedAt, int version) {

        static LeadStageResponse of(LeadMoves.LeadStage lead) {
            return new LeadStageResponse(
                    lead.id(),
                    lead.stage(),
                    lead.previousStage(),
                    lead.stageEnteredAt(),
                    lead.closedAt(),
                    lead.version());
        }
    }
}
