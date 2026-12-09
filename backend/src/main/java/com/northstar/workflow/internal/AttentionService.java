package com.northstar.workflow.internal;

import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.Attention;
import com.northstar.workflow.MoveReason;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link Attention} (step 3.8a, workflow-spec.md section 10). The list reads each kind's open items as the caller sees
 * them ({@link AttentionRows}) and names each lead's stage from its own version.
 *
 * <p>Acknowledge, in one transaction (the caller's, when there is one): the item read as the caller sees it (404 when
 * there is none of that kind); then, in order, 409 {@code already_acknowledged}, {@code already_handled} and
 * {@code retry_or_skip}; then the acknowledgement, in the caller's name, and its audit entry. Retry and Skip (step
 * 3.8b) are {@link StepResolutionService}'s. Two members acknowledging
 * one item at once store one acknowledgement: the second waits on the first's insert, then finds it (409
 * {@code already_acknowledged}). It locks nothing else, as acknowledging changes no other row, so it takes no part in
 * the engine's lock order.
 *
 * <p>Logs carry IDs and codes only.
 */
@Service
class AttentionService implements Attention {

    private static final Logger log = LoggerFactory.getLogger(AttentionService.class);

    static final String ACKNOWLEDGED = "attention.acknowledged";

    private final AttentionRows rows;
    private final StepResolutionService resolutions;
    private final WorkflowGraphs graphs;
    private final TenantDirectory tenants;
    private final AuditTrail audit;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;

    AttentionService(
            AttentionRows rows,
            StepResolutionService resolutions,
            WorkflowGraphs graphs,
            TenantDirectory tenants,
            AuditTrail audit,
            PlatformTransactionManager transactionManager) {
        this.rows = rows;
        this.resolutions = resolutions;
        this.graphs = graphs;
        this.tenants = tenants;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    @Override
    public Page items(Position after, int limit) {
        TenantContext context = member();
        if (limit < 1 || limit > MAX_PAGE) throw new IllegalArgumentException("limit must be 1 to " + MAX_PAGE);
        UUID tenant = context.tenantId();
        return readOnly.execute(status -> {
            // One more than asked, to know whether a next page starts after this one.
            List<AttentionRows.Row> found = rows.items(tenant, context.role() == Role.ADMIN, after, limit + 1);
            List<AttentionRows.Row> page = found.subList(0, Math.min(limit, found.size()));
            Map<UUID, Map<String, String>> names = new HashMap<>();
            List<Item> items = new ArrayList<>(page.size());
            for (AttentionRows.Row row : page) {
                Lead lead = null;
                if (row.leadId() != null) {
                    String stageName = names.computeIfAbsent(
                                    row.workflowVersionId(),
                                    version -> graphs.stageNames(tenant, version, row.leadId()))
                            .get(row.stage());
                    lead = new Lead(row.leadId(), row.stage(), stageName);
                }
                items.add(new Item(
                        row.kind(),
                        row.id(),
                        row.at(),
                        row.retryOrSkip() ? Resolution.RETRY_OR_SKIP : Resolution.ACKNOWLEDGE,
                        lead,
                        detail(row)));
            }
            AttentionRows.Row last = page.isEmpty() ? null : page.getLast();
            Position next = found.size() > limit ? new Position(last.at(), last.kind(), last.id()) : null;
            return new Page(items, next);
        });
    }

    @Override
    public Acknowledged acknowledge(Kind kind, UUID id, UUID acknowledgementId) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(acknowledgementId, "acknowledgementId");
        TenantContext context = member();
        UUID tenant = context.tenantId();
        return transactions.execute(status -> {
            AttentionRows.Row item = rows.probe(tenant, context.role() == Role.ADMIN, kind, id)
                    .orElseThrow(() -> new NotFoundException("attention_item", id));
            if (item.acknowledged()) throw alreadyAcknowledged(kind, id);
            if (item.handled()) {
                log.info("attention.refused kind={} id={} reason=already_handled", kind.code(), id);
                throw new ConflictException("already_handled", "This item no longer needs attention");
            }
            if (item.retryOrSkip()) {
                log.info("attention.refused kind={} id={} reason=retry_or_skip", kind.code(), id);
                throw new ConflictException("retry_or_skip", "This item is resolved by Retry or Skip");
            }
            UUID membership = tenants.currentMembershipId()
                    .orElseThrow(
                            () -> new ForbiddenException("no_active_membership", "This account has no membership"));
            Instant at = rows.acknowledge(tenant, acknowledgementId, item, membership)
                    .orElseThrow(() -> alreadyAcknowledged(kind, id));
            audit.record(ACKNOWLEDGED, "attention_acknowledgements", acknowledgementId);
            log.info(
                    "attention.acknowledged kind={} id={} lead_id={} acknowledgement_id={}",
                    kind.code(),
                    id,
                    item.leadId(),
                    acknowledgementId);
            return new Acknowledged(acknowledgementId, kind, id, membership, at);
        });
    }

    @Override
    public Optional<Acknowledged> acknowledgement(UUID acknowledgementId) {
        Objects.requireNonNull(acknowledgementId, "acknowledgementId");
        UUID tenant = member().tenantId();
        return readOnly.execute(status -> rows.acknowledgement(tenant, acknowledgementId));
    }

    @Override
    public Resolved retry(Kind kind, UUID id, UUID resolutionId) {
        return resolutions.retry(kind, id, resolutionId);
    }

    @Override
    public Resolved skip(Kind kind, UUID id, MoveReason reason, UUID resolutionId) {
        return resolutions.skip(kind, id, reason, resolutionId);
    }

    @Override
    public Optional<Resolved> resolution(UUID resolutionId) {
        return resolutions.resolution(resolutionId);
    }

    private static Detail detail(AttentionRows.Row row) {
        return switch (row.kind()) {
            case FAILED_ACTION ->
                new FailedAction(
                        row.type(),
                        row.stepAction(),
                        row.stepIndex(),
                        row.stepType(),
                        row.stageEntryId(),
                        row.attempts(),
                        row.lastAttemptAt(),
                        row.errorClass(),
                        row.code());
            case STOPPED_STEP ->
                new StoppedStep(row.stageEntryId(), row.stepStage(), row.stepIndex(), row.stepType(), row.code());
            case UNSENT_FOLLOW_UP -> new UnsentFollowUp(row.stageEntryId(), row.attempt(), row.code());
            case DELIVERY_FAILED -> new DeliveryFailed(row.messageId(), row.conversationId(), row.code());
            case EVENT_FAILED -> new EventFailed(row.type(), row.attempts(), row.code());
            case TEMPLATE_CATEGORY_CHANGED ->
                new TemplateCategoryChanged(
                        row.name(), row.language(), row.category(), row.previousCategory(), row.changedAt());
            case OVERDUE_TASK -> new OverdueTask(row.dueAt());
        };
    }

    private static ConflictException alreadyAcknowledged(Kind kind, UUID id) {
        log.info("attention.refused kind={} id={} reason=already_acknowledged", kind.code(), id);
        return new ConflictException("already_acknowledged", "This item was already acknowledged");
    }

    private static TenantContext member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("The needs-attention list is for admins and staff only");
        }
        return context;
    }
}
