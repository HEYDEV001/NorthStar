package com.northstar.workflow.internal;

import static com.northstar.workflow.internal.ConfigFormatV1.NEEDS_HUMAN;

import com.northstar.api.ApiException;
import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.jobs.Jobs;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionDrafts;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.NewAction;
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
 * <p>Every decision cancels the action's reminders as {@value ApprovalReminders#ACTION_DECIDED} (step 3.7d), after
 * the action. Approve makes the action pending and queues it. Reject cancels it as {@value Action#REVIEW_REJECTED}, reports that
 * to its handler (a send's message is failed with the same code), and moves its lead to Needs Human as the member's own
 * move, with a {@code staff.action} {@code reject} event that the engine treats as a move already made; a lead already
 * in Needs Human stays.
 *
 * <p>Edit (step 3.7c) first locks the send's contact and conversation through {@link ClientMessages#lockForEdit}
 * (section 6's order begins there), 404 for a message the caller may not read; then the checks above; then 422
 * {@code action_not_editable} for anything but a lead's step send; then queues the caller's new message as the step's
 * replacement ({@link ClientMessages#queueEdited}, whose refusals roll everything back), cancels the action as
 * {@value Action#REVIEW_EDITED} and reports that to its handler.
 *
 * <p>Logs carry IDs and codes only.
 */
@Service
class ApprovalsService implements Approvals {

    private static final Logger log = LoggerFactory.getLogger(ApprovalsService.class);

    static final String ACTION_APPROVED = "action.approved";
    static final String ACTION_REJECTED = "action.rejected";
    static final String ACTION_EDITED = "action.edited";

    /** What an edited send's key adds to the key of the send it replaces (step 3.7c). */
    static final String EDITED_KEY_SUFFIX = ":edited";

    private final ActionRepository actions;
    private final ApprovalRows rows;
    private final StageChanges changes;
    private final WorkflowGraphs graphs;
    private final EngineEvents events;
    private final ActionHandlers handlers;
    private final ActionDrafts drafts;
    private final ClientMessages clients;
    private final ApprovalReminders reminders;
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
            ClientMessages clients,
            ApprovalReminders reminders,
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
        this.clients = clients;
        this.reminders = reminders;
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
            Map<UUID, List<TimerRows.Reminder>> reminded = new HashMap<>();
            for (TimerRows.Reminder reminder :
                    reminders.of(page.stream().map(ApprovalRows.Row::id).toList())) {
                reminded.computeIfAbsent(reminder.actionId(), id -> new ArrayList<>())
                        .add(reminder);
            }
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
                        drafts.draft(row.id(), row.type(), row.payload()).orElse(null),
                        reminded.getOrDefault(row.id(), List.of()).stream()
                                .map(reminder -> reminder(reminder, row))
                                .toList()));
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
            ActionView replacement = rows.replacement(tenant, actionId)
                    .flatMap(actions::findById)
                    .map(Action::view)
                    .orElse(null);
            return actions.findById(actionId)
                    .map(action -> new Decided(action.view(), seen == null ? null : seen.view(), replacement));
        });
    }

    @Override
    public Decided approve(UUID actionId) {
        return decide(actionId, Action.APPROVED, null, null);
    }

    @Override
    public Decided reject(UUID actionId, MoveReason reason) {
        return decide(actionId, Action.REJECTED, Objects.requireNonNull(reason, "reason"), null);
    }

    @Override
    public Decided edit(UUID actionId, ClientMessages.Edit edit) {
        return decide(actionId, Action.EDITED, null, Objects.requireNonNull(edit, "edit"));
    }

    private Decided decide(UUID actionId, String decision, MoveReason reason, ClientMessages.Edit edit) {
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
            ClientMessages.EditLock locked = null;
            if (head.leadId() != null) {
                // An edit writes a message: its contact and conversation come before the lead (section 6's order).
                if (edit != null) {
                    locked = clients.lockForEdit(head.type(), head.payload());
                    if (locked == ClientMessages.EditLock.HIDDEN) throw refused(actionId, notFound(actionId));
                }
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

            if (edit != null
                    && (lead == null
                            || locked != ClientMessages.EditLock.LOCKED
                            || action.getStepIndex() == null
                            || action.getStageEntryId() == null)) {
                throw refused(
                        actionId,
                        new UnprocessableException(
                                "action_not_editable", "Only a message a step sends to a lead's client can be edited"));
            }

            // Decided: reminded of no more (step 3.7d), after the action in the lock order.
            reminders.cancel(actionId, ApprovalReminders.ACTION_DECIDED);
            Instant now = ActionExecutor.now();
            LeadRow after = lead;
            ActionView replacement = null;
            if (Action.APPROVED.equals(decision)) {
                action.approve(me, now);
                audit.recordChange(ACTION_APPROVED, "actions", actionId, Action.NEEDS_REVIEW, Action.PENDING);
                if (lead != null) rows.recordDecision(tenant, lead, me, action, decision, null, null);
                jobs.enqueue(ActionExecutor.jobIdFor(action), new ExecuteAction(action.getTenantId(), action.getId()));
            } else if (Action.EDITED.equals(decision)) {
                replacement = replace(lead, action, edit);
                action.edit(me, now);
                audit.recordChange(ACTION_EDITED, "actions", actionId, Action.NEEDS_REVIEW, Action.CANCELLED);
                handlers.reportClosed(
                        actionId,
                        action.getType(),
                        action.getPayload(),
                        ClosedAction.Closing.CANCELLED,
                        Action.REVIEW_EDITED);
                rows.recordDecision(tenant, lead, me, action, decision, null, replacement.id());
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
                    rows.recordDecision(tenant, lead, me, action, decision, reason.code(), null);
                    if (!NEEDS_HUMAN.equals(lead.stage())) after = toNeedsHuman(tenant, lead, actionId, me, reason);
                }
            }
            log.info(
                    "approval.decided action_id={} decision={} lead_id={} membership_id={} stage={}"
                            + " replacement_action_id={}",
                    actionId,
                    decision,
                    head.leadId(),
                    me,
                    after == null ? null : after.stage(),
                    replacement == null ? null : replacement.id());
            return new Decided(action.view(), after == null ? null : after.view(), replacement);
        });
    }

    /**
     * An edit's new send (workflow-spec.md section 9): the caller's message, queued for the action's lead as its step's
     * replacement, under its key with {@value #EDITED_KEY_SUFFIX}, in its mode. A refusal is logged and rolls back.
     */
    private ActionView replace(LeadRow lead, Action action, ClientMessages.Edit edit) {
        ActionMode mode = ActionMode.APPROVAL.databaseValue().equals(action.getMode())
                ? ActionMode.APPROVAL
                : ActionMode.AUTOMATIC;
        try {
            return clients.queueEdited(
                            action.getPayload(),
                            new ClientMessages.Replacement(
                                    lead.id(),
                                    action.getStageEntryId(),
                                    new NewAction.Step(action.getStepIndex(), action.getStepAction(), action.getId()),
                                    action.getIdempotencyKey() + EDITED_KEY_SUFFIX,
                                    mode),
                            edit)
                    .action();
        } catch (ApiException refusal) {
            throw refused(action.getId(), refusal);
        }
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

    /** A reminder as listed: who it goes to by the lead's assignment now. */
    private static Reminder reminder(TimerRows.Reminder reminder, ApprovalRows.Row row) {
        String to = ApprovalReminders.to(reminder.attempt(), row.approval(), row.assignee());
        return new Reminder(
                reminder.attempt(),
                to,
                ApprovalReminders.TO_ASSIGNEE.equals(to) ? row.assignee() : null,
                reminder.fireAt(),
                reminder.status(),
                reminder.firedAt());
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
