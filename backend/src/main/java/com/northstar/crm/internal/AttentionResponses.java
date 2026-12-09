package com.northstar.crm.internal;

import com.northstar.workflow.Attention;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The needs-attention API's bodies (step 3.8a, workflow-spec.md section 10). Times are UTC instants; kinds,
 * resolutions, reasons and error codes are fixed codes. Each item carries its kind's {@code detail}, an object whose
 * fields depend on the kind.
 */
final class AttentionResponses {

    private AttentionResponses() {}

    /** A page of items, newest first, and the cursor of the next page (null on the last). */
    record AttentionPageResponse(List<AttentionItemResponse> items, String nextCursor) {

        static AttentionPageResponse of(Attention.Page page) {
            return new AttentionPageResponse(
                    page.items().stream().map(AttentionItemResponse::of).toList(), AttentionCursor.encode(page.next()));
        }
    }

    /**
     * An item: its kind and ID (the row the kind names), when it became an item, how it is resolved
     * ({@code retry_or_skip} or {@code acknowledge}), its lead (null for a lead-less item), and its kind's detail.
     */
    record AttentionItemResponse(
            String kind, UUID id, Instant at, String resolution, LeadResponse lead, Object detail) {

        static AttentionItemResponse of(Attention.Item item) {
            return new AttentionItemResponse(
                    item.kind().code(),
                    item.id(),
                    item.at(),
                    item.resolution().code(),
                    item.lead() == null ? null : LeadResponse.of(item.lead()),
                    detailOf(item.detail()));
        }
    }

    /** An item's lead: its ID, its stage key now and that stage's name (null when its version names none). */
    record LeadResponse(UUID id, String stage, String stageName) {

        static LeadResponse of(Attention.Lead lead) {
            return new LeadResponse(lead.id(), lead.stage(), lead.stageName());
        }
    }

    /** {@code failed_action}: the action's type, its step (all null for an action no step created), and its failure. */
    record FailedActionDetail(
            String type,
            String action,
            Integer stepIndex,
            String stepType,
            UUID stageEntryId,
            int attempts,
            Instant lastAttemptAt,
            String errorClass,
            String errorCode) {}

    /** {@code stopped_step}: the step's stage entry, the stage it belongs to, its index and type, and why it stopped. */
    record StoppedStepDetail(UUID stageEntryId, String stage, int stepIndex, String stepType, String reason) {}

    /** {@code unsent_follow_up}: the follow-up's stage entry, its attempt, and why it sent nothing. */
    record UnsentFollowUpDetail(UUID stageEntryId, int attempt, String reason) {}

    /** {@code delivery_failed}: the message, its conversation, and the failure's code. */
    record DeliveryFailedDetail(UUID messageId, UUID conversationId, String errorCode) {}

    /** {@code event_failed}: the event's type, its failed attempts, and the last one's code. */
    record EventFailedDetail(String eventType, int attempts, String errorCode) {}

    /** {@code template_category_changed}: the template's name and language, its category now and before, and when. */
    record TemplateCategoryChangedDetail(
            String name, String language, String category, String previousCategory, Instant changedAt) {}

    /** {@code overdue_task} (step 3.9c): the unowned task's due time. */
    record OverdueTaskDetail(Instant dueAt) {}

    /** An acknowledgement: its ID, the item's kind and ID, the member who acknowledged it, and when. */
    record AcknowledgedResponse(
            UUID acknowledgementId, String kind, UUID id, UUID acknowledgedBy, Instant acknowledgedAt) {

        static AcknowledgedResponse of(Attention.Acknowledged acknowledged) {
            return new AcknowledgedResponse(
                    acknowledged.acknowledgementId(),
                    acknowledged.kind().code(),
                    acknowledged.id(),
                    acknowledged.membershipId(),
                    acknowledged.at());
        }
    }

    /**
     * A Retry or Skip (step 3.8b): its ID, the item, what it did ({@code retried} or {@code skipped}), the lead and the
     * step; for a Retry the new action, the one it replaced (null for a step stopped with none) and the new action's
     * status then ({@code pending}, or {@code needs_review}); for a Skip the reason; the member and the time.
     */
    record ResolvedResponse(
            UUID resolutionId,
            String kind,
            UUID id,
            String outcome,
            UUID leadId,
            UUID stageEntryId,
            int stepIndex,
            UUID actionId,
            UUID replacesActionId,
            String actionStatus,
            String reason,
            UUID resolvedBy,
            Instant resolvedAt) {

        static ResolvedResponse of(Attention.Resolved resolved) {
            return new ResolvedResponse(
                    resolved.resolutionId(),
                    resolved.kind().code(),
                    resolved.id(),
                    resolved.outcome().code(),
                    resolved.leadId(),
                    resolved.stageEntryId(),
                    resolved.stepIndex(),
                    resolved.actionId(),
                    resolved.replacesActionId(),
                    resolved.actionStatus(),
                    resolved.reason() == null ? null : resolved.reason().code(),
                    resolved.membershipId(),
                    resolved.at());
        }
    }

    private static Object detailOf(Attention.Detail detail) {
        return switch (detail) {
            case Attention.FailedAction failed ->
                new FailedActionDetail(
                        failed.type(),
                        failed.action(),
                        failed.stepIndex(),
                        failed.stepType(),
                        failed.stageEntryId(),
                        failed.attempts(),
                        failed.lastAttemptAt(),
                        failed.errorClass(),
                        failed.errorCode());
            case Attention.StoppedStep stopped ->
                new StoppedStepDetail(
                        stopped.stageEntryId(),
                        stopped.stage(),
                        stopped.stepIndex(),
                        stopped.stepType(),
                        stopped.reason());
            case Attention.UnsentFollowUp unsent ->
                new UnsentFollowUpDetail(unsent.stageEntryId(), unsent.attempt(), unsent.reason());
            case Attention.DeliveryFailed delivery ->
                new DeliveryFailedDetail(delivery.messageId(), delivery.conversationId(), delivery.errorCode());
            case Attention.EventFailed event ->
                new EventFailedDetail(event.type(), event.attempts(), event.errorCode());
            case Attention.TemplateCategoryChanged template ->
                new TemplateCategoryChangedDetail(
                        template.name(),
                        template.language(),
                        template.category(),
                        template.previousCategory(),
                        template.changedAt());
            case Attention.OverdueTask overdue -> new OverdueTaskDetail(overdue.dueAt());
        };
    }
}
