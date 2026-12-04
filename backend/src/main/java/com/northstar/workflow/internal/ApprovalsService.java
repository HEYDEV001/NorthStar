package com.northstar.workflow.internal;

import static com.northstar.workflow.internal.ConfigFormatV1.NEEDS_HUMAN;

import com.northstar.api.ApiException;
import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.jobs.Jobs;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionDrafts;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.internal.StageChanges.Actor;
import com.northstar.workflow.internal.StageChanges.Applied;
import com.northstar.workflow.internal.StageChanges.Cause;
import com.northstar.workflow.internal.StageChanges.LeadRow;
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
 * {@link Approvals} (step 3.7b, workflow-spec.md section 9). A decision, in one transaction (the caller's, when there
 * is one): the action's lead read as a plain value; the lead locked as the caller sees it (404 otherwise, and for a
 * staff member's lead-less action); the action locked (404 if gone); then, in order, 403 {@code admin_only} for a staff
 * member and an {@code admin} action, 409 {@code already_decided}, {@code lead_closed} and {@code action_stale}; then
 * the decision itself, its audit entry and its timeline row. The lead before the action, then (through the closing
 * hook) a send's message: the tail of the engine's lock order, so a decision never deadlocks with it.
 *
 * <p>Approve makes the action pending and queues it. Reject cancels it as {@value Action#REVIEW_REJECTED}, reports that
 * to its handler (a send's message is failed with the same code), and moves its lead to Needs Human as the member's own
 * move, with a {@code staff.action} {@code reject} event that the engine treats as a move already made; a lead already
 * in Needs Human stays.
 *
 * <p>Logs carry IDs and codes only.
 */
@Service
class ApprovalsService implements Approvals {

    private static final Logger log = LoggerFactory.getLogger(ApprovalsService.class);

    static final String ACTION_APPROVED = "action.approved";
    static final String ACTION_REJECTED = "action.rejected";

    private final ActionRepository actions;
    private final ApprovalRows rows;
    private final StageChanges changes;
    private final WorkflowGraphs graphs;
    private final EngineEvents events;
    private final ActionHandlers handlers;
    private final ActionDrafts drafts;
    private final TenantDirectory tenants;
    private final AuditTrail audit;
    private final Jobs jobs;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;

    ApprovalsService(
            ActionRepository actions,
            ApprovalRows rows,
            StageChanges changes,
            WorkflowGraphs graphs,
            EngineEvents events,
            ActionHandlers handlers,
            ActionDrafts drafts,
            TenantDirectory tenants,
            AuditTrail audit,
            Jobs jobs,
            PlatformTransactionManager transactionManager) {
        this.actions = actions;
        this.rows = rows;
        this.changes = changes;
        this.graphs = graphs;
        this.events = events;
        this.handlers = handlers;
        this.drafts = drafts;
        this.tenants = tenants;
        this.audit = audit;
        this.jobs = jobs;
        this.transactions = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    @Override
    public Page waiting(Position after, int limit) {
        TenantContext context = member();
        if (limit < 1 || limit > MAX_PAGE) throw new IllegalArgumentException("limit must be 1 to " + MAX_PAGE);
        UUID tenant = context.tenantId();
        return readOnly.execute(status -> {
            // One more than asked, to know whether a next page starts after this one.
            List<ApprovalRows.Row> found = rows.waiting(tenant, context.role() == Role.ADMIN, after, limit + 1);
            List<ApprovalRows.Row> page = found.subList(0, Math.min(limit, found.size()));
            Map<UUID, Map<String, String>> names = new HashMap<>();
            List<Waiting> items = new ArrayList<>(page.size());
            for (ApprovalRows.Row row : page) {
                String stageName = null;
                if (row.leadId() != null) {
                    stageName = names.computeIfAbsent(
                                    row.workflowVersionId(),
                                    version -> graphs.stageNames(tenant, version, row.leadId()))
                            .get(row.stage());
                }
                items.add(new Waiting(
                        row.id(),
                        row.leadId(),
                        row.stage(),
                        stageName,
                        row.stepAction(),
                        row.type(),
                        row.approval(),
                        row.mode(),
                        row.createdAt(),
                        drafts.draft(row.id(), row.type(), row.payload()).orElse(null)));
            }
            ApprovalRows.Row last = page.isEmpty() ? null : page.getLast();
            Position next = found.size() > limit ? new Position(last.createdAt(), last.id()) : null;
            return new Page(items, next);
        });
    }

    @Override
    public Optional<Decided> find(UUID actionId) {
        Objects.requireNonNull(actionId, "actionId");
        TenantContext context = member();
        UUID tenant = context.tenantId();
        return readOnly.execute(status -> {
            Optional<ApprovalRows.Head> head = rows.head(tenant, actionId);
            if (head.isEmpty()) return Optional.<Decided>empty();
            LeadRow lead = null;
            if (head.get().leadId() != null) {
                lead = changes.read(tenant, head.get().leadId()).orElse(null);
                if (lead == null) return Optional.<Decided>empty();
            } else if (context.role() != Role.ADMIN) {
                return Optional.<Decided>empty();
            }
            LeadRow seen = lead;
            return actions.findById(actionId)
                    .map(action -> new Decided(action.view(), seen == null ? null : seen.view()));
        });
    }

    @Override
    public Decided approve(UUID actionId) {
        return decide(actionId, Action.APPROVED, null);
    }

    @Override
    public Decided reject(UUID actionId, MoveReason reason) {
        return decide(actionId, Action.REJECTED, Objects.requireNonNull(reason, "reason"));
    }

    private Decided decide(UUID actionId, String decision, MoveReason reason) {
        Objects.requireNonNull(actionId, "actionId");
        TenantContext context = member();
        UUID me = tenants.currentMembershipId()
                .orElseThrow(() -> refused(
                        actionId, new ForbiddenException("no_active_membership", "This account has no membership")));
        UUID tenant = context.tenantId();
        boolean admin = context.role() == Role.ADMIN;
        return transactions.execute(status -> {
            ApprovalRows.Head head =
                    rows.head(tenant, actionId).orElseThrow(() -> refused(actionId, notFound(actionId)));
            LeadRow lead = null;
            if (head.leadId() != null) {
                lead = changes.lock(tenant, head.leadId()).orElseThrow(() -> refused(actionId, notFound(actionId)));
            } else if (!admin) {
                throw refused(actionId, notFound(actionId));
            }
            Action action = actions.findLockedById(actionId).orElseThrow(() -> refused(actionId, notFound(actionId)));
            if (!admin && ActionApproval.ADMIN.databaseValue().equals(action.getApproval())) {
                throw refused(actionId, new ForbiddenException("admin_only", "Only an admin may decide this action"));
            }
            if (!Action.NEEDS_REVIEW.equals(action.getStatus())) {
                throw refused(
                        actionId, new ConflictException("already_decided", "This action no longer waits for review"));
            }
            if (lead != null && lead.closedAt() != null) {
                throw refused(actionId, new ConflictException("lead_closed", "The action's lead is closed"));
            }
            if (lead != null && stale(action, lead)) {
                throw refused(
                        actionId,
                        new ConflictException("action_stale", "The action's lead has moved on from its stage"));
            }

            Instant now = ActionExecutor.now();
            LeadRow after = lead;
            if (Action.APPROVED.equals(decision)) {
                action.approve(me, now);
                audit.recordChange(ACTION_APPROVED, "actions", actionId, Action.NEEDS_REVIEW, Action.PENDING);
                if (lead != null) rows.recordDecision(tenant, lead, me, action, decision, null);
                jobs.enqueue(ActionExecutor.jobIdFor(action), new ExecuteAction(action.getTenantId(), action.getId()));
            } else {
                action.reject(me, now);
                audit.recordChange(ACTION_REJECTED, "actions", actionId, Action.NEEDS_REVIEW, Action.CANCELLED);
                handlers.reportClosed(
                        actionId,
                        action.getType(),
                        action.getPayload(),
                        ClosedAction.Closing.CANCELLED,
                        Action.REVIEW_REJECTED);
                if (lead != null) {
                    rows.recordDecision(tenant, lead, me, action, decision, reason.code());
                    if (!NEEDS_HUMAN.equals(lead.stage())) after = toNeedsHuman(tenant, lead, actionId, me, reason);
                }
            }
            log.info(
                    "approval.decided action_id={} decision={} lead_id={} membership_id={} stage={}",
                    actionId,
                    decision,
                    head.leadId(),
                    me,
                    after == null ? null : after.stage());
            return new Decided(action.view(), after == null ? null : after.view());
        });
    }

    /**
     * A rejection's move to Needs Human (workflow-spec.md section 9), as the member's own move: the change, its
     * {@code staff.action} {@code reject} event and its {@code stage_changed} row. The lead is locked, so it cannot
     * have changed since it was read.
     */
    private LeadRow toNeedsHuman(UUID tenant, LeadRow lead, UUID actionId, UUID me, MoveReason reason) {
        UUID rowId = UUID.randomUUID();
        Applied change = changes.move(tenant, lead, NEEDS_HUMAN, MoveKind.NEEDS_HUMAN, reason.code(), null, rowId)
                .orElseThrow(() -> new IllegalStateException("A locked lead changed"));
        UUID eventId = events.recordRejection(
                actionId,
                new EngineEvents.StageMove(
                        lead.id(),
                        lead.stage(),
                        NEEDS_HUMAN,
                        MoveKind.NEEDS_HUMAN.code(),
                        reason.code(),
                        false,
                        me,
                        change.after().version(),
                        change.after().stageEnteredAt()));
        changes.recordChange(
                rowId,
                tenant,
                change,
                MoveKind.NEEDS_HUMAN,
                Actor.staff(me),
                new Cause(LeadMovesService.STAFF_ACTION, "events", eventId),
                reason.code(),
                null);
        log.info(
                "lead.stage_changed lead_id={} from={} to={} move={} actor=staff membership_id={} lead_version={}",
                lead.id(),
                lead.stage(),
                NEEDS_HUMAN,
                MoveKind.NEEDS_HUMAN.code(),
                me,
                change.after().version());
        return change.after();
    }

    /**
     * Whether the lead has left the action's stage entry (workflow-spec.md section 9): its current entry is another, and
     * it is not the one the lead left for Needs Human. An action of no stage entry is never stale.
     */
    private static boolean stale(Action action, LeadRow lead) {
        UUID entry = action.getStageEntryId();
        if (entry == null) return false;
        if (entry.equals(lead.stageEntryId())) return false;
        return !(NEEDS_HUMAN.equals(lead.stage()) && entry.equals(lead.previousStageEntryId()));
    }

    private static NotFoundException notFound(UUID actionId) {
        return new NotFoundException("action", actionId);
    }

    /** Logs a refusal by its code, and returns it to throw. */
    private static <E extends RuntimeException> E refused(UUID actionId, E refusal) {
        String code = refusal instanceof ApiException api ? api.code() : "unknown";
        log.info("approval.refused action_id={} reason={}", actionId, code);
        return refusal;
    }

    private static TenantContext member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Actions waiting for review are decided by admins and staff only");
        }
        return context;
    }
}
