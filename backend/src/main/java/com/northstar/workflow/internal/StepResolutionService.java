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
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Actions;
import com.northstar.workflow.ApprovalRules;
import com.northstar.workflow.Attention;
import com.northstar.workflow.Attention.Kind;
import com.northstar.workflow.Attention.Outcome;
import com.northstar.workflow.Attention.Resolved;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.EngineEvents.StepResolution;
import com.northstar.workflow.EngineEvents.StepResolutionKind;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.internal.StageChanges.LeadRow;
import java.time.Instant;
import java.util.LinkedHashMap;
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
 * A member's Retry and Skip of a stopped step (step 3.8b, workflow-spec.md section 10), behind {@link Attention}.
 *
 * <p>Each, in one transaction (the caller's, when there is one): the item read as the caller sees it (404 when there is
 * none of that kind; 409 {@code already_handled}, {@code acknowledge_only}); then section 6's order: the contact (shared)
 * and conversation of the send a Retry replaces, or else of the lead (404 for a staff member's conversation of another
 * member, P11); the lead (409 {@code lead_changed} if it was given its first conversation meanwhile, {@code lead_closed},
 * {@code step_stale}); the step's run (409 {@code already_handled} unless it is stopped); the action replaced (409
 * {@code already_handled} unless it is still failed or cancelled and replaced by none); then the new action or the open
 * ones; their messages last, through the send and the closing hook. Two members at once: the second waits on the first's
 * locks, then finds the step no longer stopped.
 *
 * <p>Retry also refuses while automation is paused for the lead (Needs Human, a take over: 409 {@code automation_paused}),
 * when the step's message cannot be queued (409 {@code step_refused} with its code), and when the client opted out (409
 * {@code contact_opted_out}, W32: the cancelled action is rolled back). An edited send's resend refuses as an edit does.
 * A member who may approve the new action approves it by retrying, as {@link ApprovalsService} records an Approve.
 *
 * <p>Both record a {@code staff.action} event ({@code retry_step}, {@code skip_step}) under the caller's claimed ID,
 * which the engine processes as {@code member_step} and then runs the lead's steps; an audit entry on the step's run;
 * and a {@code step} row on the lead's timeline with the member as actor. Logs carry IDs and codes only.
 */
@Service
class StepResolutionService {

    private static final Logger log = LoggerFactory.getLogger(StepResolutionService.class);

    static final String STEP_RETRIED = "step.retried";
    static final String STEP_SKIPPED = "step.skipped";

    /** The reason a member's Skip ends a step with ({@code step_runs.reason}). */
    static final String STAFF_SKIPPED = "staff_skipped";

    /** A Retry's new action's key: this and the ID of the action it replaces. */
    static final String RETRY_KEY_PREFIX = "retry:";

    /** The timeline row's summary of a member's Retry (a Skip's is {@code skipped}, as the engine's own). */
    static final String RETRIED = "retried";

    /** The send of each step type whose whole message is the business's (section 5), by its action name. */
    private static final Map<String, String> STEP_SENDS =
            Map.of("close", CloseStep.SEND_THANK_YOU, "review_request", ReviewRequestStep.SEND_REVIEW_REQUEST);

    private final AttentionRows items;
    private final StepResolutionRows rows;
    private final StepRunRows runs;
    private final StageChanges changes;
    private final WorkflowGraphs graphs;
    private final ActionRepository actionRows;
    private final Actions actions;
    private final ActionHandlers handlers;
    private final ClientMessages clients;
    private final ApprovalRows approvals;
    private final ApprovalReminders reminders;
    private final EngineEvents events;
    private final TenantDirectory tenants;
    private final TenantSettings settings;
    private final AuditTrail audit;
    private final Jobs jobs;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;

    StepResolutionService(
            AttentionRows items,
            StepResolutionRows rows,
            StepRunRows runs,
            StageChanges changes,
            WorkflowGraphs graphs,
            ActionRepository actionRows,
            Actions actions,
            ActionHandlers handlers,
            ClientMessages clients,
            ApprovalRows approvals,
            ApprovalReminders reminders,
            EngineEvents events,
            TenantDirectory tenants,
            TenantSettings settings,
            AuditTrail audit,
            Jobs jobs,
            PlatformTransactionManager transactionManager) {
        this.items = items;
        this.rows = rows;
        this.runs = runs;
        this.changes = changes;
        this.graphs = graphs;
        this.actionRows = actionRows;
        this.actions = actions;
        this.handlers = handlers;
        this.clients = clients;
        this.approvals = approvals;
        this.reminders = reminders;
        this.events = events;
        this.tenants = tenants;
        this.settings = settings;
        this.audit = audit;
        this.jobs = jobs;
        this.transactions = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    Resolved retry(Kind kind, UUID id, UUID resolutionId) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(resolutionId, "resolutionId");
        TenantContext context = member();
        UUID me = membership(kind, id);
        UUID tenant = context.tenantId();
        boolean admin = context.role() == Role.ADMIN;
        return transactions.execute(status -> {
            AttentionRows.Row item = item(tenant, admin, kind, id);
            UUID entry = item.stageEntryId();
            int index = item.stepIndex();
            UUID replacedId = kind == Kind.FAILED_ACTION
                    ? id
                    : rows.replaceable(tenant, entry, index).orElse(null);
            StepResolutionRows.ActionHead replacedHead = replacedId == null
                    ? null
                    : rows.actionHead(tenant, replacedId).orElseThrow(() -> notFound(kind, id));
            UUID conversation = conversation(tenant, item.leadId(), kind, id);

            // Section 6's order: the contact (shared) and the conversation, of the send replaced or of the lead.
            ClientMessages.EditLock lock = replacedHead == null
                    ? ClientMessages.EditLock.NOT_A_MESSAGE
                    : clients.lockForEdit(replacedHead.type(), replacedHead.payload());
            // Whether the replaced action sent no message: then it is created again as it was, not sent anew.
            boolean notAMessage = replacedHead != null && lock == ClientMessages.EditLock.NOT_A_MESSAGE;
            if (lock == ClientMessages.EditLock.NOT_A_MESSAGE && conversation != null) {
                lock = clients.lockConversation(conversation);
            }
            if (lock == ClientMessages.EditLock.HIDDEN) throw notFound(kind, id);
            LeadRow lead = lockLead(tenant, item.leadId(), conversation, kind, id);
            requireStepCurrent(lead, entry, kind, id);
            StepRunRows.Run run = lockStopped(entry, index, kind, id);
            Action replaced = replacedId == null ? null : lockReplaceable(tenant, replacedId, kind, id);

            // Nothing runs while automation is paused for the lead: the hand back runs its steps.
            if (NEEDS_HUMAN.equals(lead.stage()) || (conversation != null && clients.automationPaused(conversation))) {
                throw refused(
                        kind,
                        id,
                        new ConflictException(
                                ClientMessages.AUTOMATION_PAUSED,
                                "Automation is paused for this lead; hand it back first, or skip the step"));
            }
            WorkflowGraph.Step step = step(tenant, lead, run, index);
            ActionMode mode = ApprovalRules.mode(settings.approvalMode());
            String name = replaced != null ? replaced.getStepAction() : STEP_SENDS.get(run.type());
            if (name == null) throw new IllegalStateException("A stopped step with no action has no send to retry");
            ActionApproval approval = StepRunner.approval(name, mode, step, ActionApproval.NONE);
            String key = replaced == null ? stepKey(entry, index, name) : RETRY_KEY_PREFIX + replaced.getId();
            NewAction.Step stepRef = new NewAction.Step(index, name, replacedId);

            ActionView created;
            if (notAMessage) {
                // An action that sends no message: created again as it was.
                created = actions.create(new NewAction(
                                replaced.getType(),
                                key,
                                mode,
                                approval,
                                replaced.getPayload(),
                                lead.id(),
                                entry,
                                replaced.getRecipientContactId(),
                                stepRef))
                        .action();
            } else {
                if (conversation == null) throw stepRefused(kind, id, StepRunner.NO_CONVERSATION);
                ClientMessages.Result result;
                try {
                    result = clients.retry(
                            new ClientMessages.Send(lead.id(), conversation, entry, stepRef, key, mode, approval),
                            replaced == null ? null : replaced.getPayload(),
                            step.message());
                } catch (ApiException refusal) {
                    throw refused(kind, id, refusal);
                }
                created = switch (result) {
                    case ClientMessages.Refused refusal -> throw stepRefused(kind, id, refusal.code());
                    case ClientMessages.Queued queued -> {
                        if (!queued.created()) throw new IllegalStateException("A Retry's key was used before");
                        yield queued.action();
                    }
                };
            }
            // An opted-out client's action is created cancelled (W32): refused, and rolled back with everything else.
            if (Action.CANCELLED.equals(created.status())) {
                throw refused(
                        kind,
                        id,
                        new ConflictException("contact_opted_out", "This contact opted out; nothing can be sent"));
            }
            String createdStatus = created.status();
            if (Action.NEEDS_REVIEW.equals(createdStatus) && (admin || approval == ActionApproval.STAFF)) {
                approveByRetrying(tenant, lead, me, created.id());
                createdStatus = Action.PENDING;
            }
            if (!runs.restartRun(entry, index)) throw new IllegalStateException("A locked stopped run changed");

            Instant at = ActionExecutor.now();
            events.recordStepResolution(
                    resolutionId,
                    new StepResolution(
                            StepResolutionKind.RETRY_STEP,
                            kind.code(),
                            id,
                            lead.id(),
                            entry,
                            index,
                            me,
                            at,
                            created.id(),
                            replacedId,
                            createdStatus,
                            null));
            audit.recordChange(STEP_RETRIED, "step_runs", run.id(), StepRunRows.STOPPED, StepRunRows.STARTED);
            Map<String, String> more = new LinkedHashMap<>();
            more.put("action_id", created.id().toString());
            more.put("replaces_action_id", replacedId == null ? null : replacedId.toString());
            runs.memberTimeline(lead.id(), lead.contactId(), RETRIED, run, entry, index, null, more, me, resolutionId);
            log.info(
                    "step.retried lead_id={} stage_entry_id={} step_index={} step_type={} action_id={}"
                            + " replaces_action_id={} action_status={} membership_id={}",
                    lead.id(),
                    entry,
                    index,
                    run.type(),
                    created.id(),
                    replacedId,
                    createdStatus,
                    me);
            return new Resolved(
                    resolutionId,
                    kind,
                    id,
                    Outcome.RETRIED,
                    lead.id(),
                    entry,
                    index,
                    created.id(),
                    replacedId,
                    createdStatus,
                    null,
                    me,
                    at);
        });
    }

    Resolved skip(Kind kind, UUID id, MoveReason reason, UUID resolutionId) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(resolutionId, "resolutionId");
        TenantContext context = member();
        UUID me = membership(kind, id);
        UUID tenant = context.tenantId();
        boolean admin = context.role() == Role.ADMIN;
        return transactions.execute(status -> {
            AttentionRows.Row item = item(tenant, admin, kind, id);
            UUID entry = item.stageEntryId();
            int index = item.stepIndex();
            UUID conversation = conversation(tenant, item.leadId(), kind, id);

            // Section 6's order: the lead's contact (shared) and conversation, whose messages the closing hook fails.
            if (conversation != null && clients.lockConversation(conversation) == ClientMessages.EditLock.HIDDEN) {
                throw notFound(kind, id);
            }
            LeadRow lead = lockLead(tenant, item.leadId(), conversation, kind, id);
            requireStepCurrent(lead, entry, kind, id);
            StepRunRows.Run run = lockStopped(entry, index, kind, id);
            if (kind == Kind.FAILED_ACTION) lockReplaceable(tenant, id, kind, id);

            // The step's open actions never run: skipped through the closing hook (a send's message failed).
            int skipped = 0;
            for (UUID open : rows.openStepActions(tenant, entry, index)) {
                Action action = actionRows.findLockedById(open).orElseThrow();
                if (!Action.PENDING.equals(action.getStatus())
                        && !Action.NEEDS_REVIEW.equals(action.getStatus())
                        && !Action.PAUSED.equals(action.getStatus())) {
                    continue;
                }
                action.skip();
                handlers.reportClosed(
                        action.getId(),
                        action.getType(),
                        action.getPayload(),
                        ClosedAction.Closing.SKIPPED,
                        Action.STEP_SKIPPED);
                skipped++;
            }
            if (!runs.skipStoppedRun(entry, index, STAFF_SKIPPED)) {
                throw new IllegalStateException("A locked stopped run changed");
            }

            Instant at = ActionExecutor.now();
            events.recordStepResolution(
                    resolutionId,
                    new StepResolution(
                            StepResolutionKind.SKIP_STEP,
                            kind.code(),
                            id,
                            lead.id(),
                            entry,
                            index,
                            me,
                            at,
                            null,
                            null,
                            null,
                            reason));
            audit.recordChange(STEP_SKIPPED, "step_runs", run.id(), StepRunRows.STOPPED, StepRunRows.SKIPPED);
            Map<String, String> more = new LinkedHashMap<>();
            more.put("move_reason", reason.code());
            runs.memberTimeline(
                    lead.id(),
                    lead.contactId(),
                    StepRunRows.SKIPPED,
                    run,
                    entry,
                    index,
                    STAFF_SKIPPED,
                    more,
                    me,
                    resolutionId);
            log.info(
                    "step.skipped lead_id={} stage_entry_id={} step_index={} step_type={} reason={} move_reason={}"
                            + " skipped_actions={} membership_id={}",
                    lead.id(),
                    entry,
                    index,
                    run.type(),
                    STAFF_SKIPPED,
                    reason.code(),
                    skipped,
                    me);
            return new Resolved(
                    resolutionId, kind, id, Outcome.SKIPPED, lead.id(), entry, index, null, null, null, reason, me, at);
        });
    }

    Optional<Resolved> resolution(UUID resolutionId) {
        Objects.requireNonNull(resolutionId, "resolutionId");
        UUID tenant = member().tenantId();
        return readOnly.execute(status -> rows.resolution(tenant, resolutionId));
    }

    /** The item as the caller sees it, if Retry or Skip resolves it and it still needs attention. */
    private AttentionRows.Row item(UUID tenant, boolean admin, Kind kind, UUID id) {
        AttentionRows.Row item = items.probe(tenant, admin, kind, id).orElseThrow(() -> notFound(kind, id));
        if (item.handled()) throw alreadyHandled(kind, id);
        if (!item.retryOrSkip()) {
            throw refused(
                    kind, id, new ConflictException("acknowledge_only", "This item is resolved by Acknowledge only"));
        }
        if (item.leadId() == null || item.stageEntryId() == null || item.stepIndex() == null) {
            throw new IllegalStateException("An item resolved by Retry or Skip names its lead's step");
        }
        return item;
    }

    /** The lead's conversation as read before its locks: null for a lead with none yet. */
    private UUID conversation(UUID tenant, UUID leadId, Kind kind, UUID id) {
        return rows.leadConversation(tenant, leadId)
                .orElseThrow(() -> notFound(kind, id))
                .conversationId();
    }

    /**
     * The lead, locked after its conversation. A lead given its first conversation since it was read would need that
     * conversation locked before it, so the request is refused, to be sent again.
     */
    private LeadRow lockLead(UUID tenant, UUID leadId, UUID conversation, Kind kind, UUID id) {
        LeadRow lead = changes.lock(tenant, leadId).orElseThrow(() -> notFound(kind, id));
        UUID now = conversation(tenant, leadId, kind, id);
        if (!Objects.equals(conversation, now)) {
            throw refused(
                    kind, id, new ConflictException("lead_changed", "The lead changed meanwhile; please try again"));
        }
        if (lead.closedAt() != null) {
            throw refused(kind, id, new ConflictException("lead_closed", "The item's lead is closed"));
        }
        return lead;
    }

    /** The step's stage entry is the lead's current one, or the one Needs Human keeps while the lead is there. */
    private static void requireStepCurrent(LeadRow lead, UUID entry, Kind kind, UUID id) {
        if (entry.equals(lead.stageEntryId())) return;
        if (NEEDS_HUMAN.equals(lead.stage()) && entry.equals(lead.previousStageEntryId())) return;
        throw refused(
                kind, id, new ConflictException("step_stale", "The item's lead has moved on from the step's stage"));
    }

    private StepRunRows.Run lockStopped(UUID entry, int index, Kind kind, UUID id) {
        StepRunRows.Run run = runs.lockRun(entry, index).orElseThrow(() -> alreadyHandled(kind, id));
        if (!StepRunRows.STOPPED.equals(run.status())) throw alreadyHandled(kind, id);
        return run;
    }

    /** The action a Retry replaces (or a Skip's failed one), locked: still failed or cancelled, and replaced by none. */
    private Action lockReplaceable(UUID tenant, UUID actionId, Kind kind, UUID id) {
        Action action = actionRows.findLockedById(actionId).orElseThrow(() -> notFound(kind, id));
        boolean closed = Action.FAILED.equals(action.getStatus()) || Action.CANCELLED.equals(action.getStatus());
        if (!closed || rows.replaced(tenant, actionId)) throw alreadyHandled(kind, id);
        return action;
    }

    /** The run's step in the lead's own version. */
    private WorkflowGraph.Step step(UUID tenant, LeadRow lead, StepRunRows.Run run, int index) {
        WorkflowGraph graph = graphs.forLead(tenant, lead.workflowVersionId(), lead.id())
                .orElseThrow(() -> new IllegalStateException("A stopped step's version cannot be run"));
        List<WorkflowGraph.Step> steps = graph.steps(run.stage());
        if (index >= steps.size() || !steps.get(index).type().equals(run.type())) {
            throw new IllegalStateException("A step's run names no such step in the lead's version");
        }
        return steps.get(index);
    }

    /**
     * The member's approval of the new action by retrying it (workflow-spec.md section 10): recorded as an Approve is
     * ({@link ApprovalsService}), its reminders cancelled, and the action queued.
     */
    private void approveByRetrying(UUID tenant, LeadRow lead, UUID me, UUID actionId) {
        Action action = actionRows.findLockedById(actionId).orElseThrow();
        reminders.cancel(actionId, ApprovalReminders.ACTION_DECIDED);
        action.approve(me, ActionExecutor.now());
        audit.recordChange(ApprovalsService.ACTION_APPROVED, "actions", actionId, Action.NEEDS_REVIEW, Action.PENDING);
        approvals.recordDecision(tenant, lead, me, action, Action.APPROVED, null, null);
        jobs.enqueue(ActionExecutor.jobIdFor(action), new ExecuteAction(action.getTenantId(), action.getId()));
    }

    /** A step's own key for its action of this name (as {@link StepRunner} keys it). */
    private static String stepKey(UUID entry, int index, String name) {
        return "step:" + entry + ":" + index + ":" + name;
    }

    private UUID membership(Kind kind, UUID id) {
        return tenants.currentMembershipId()
                .orElseThrow(() -> refused(
                        kind, id, new ForbiddenException("no_active_membership", "This account has no membership")));
    }

    private static NotFoundException notFound(Kind kind, UUID id) {
        return refused(kind, id, new NotFoundException("attention_item", id));
    }

    private static ConflictException alreadyHandled(Kind kind, UUID id) {
        return refused(kind, id, new ConflictException("already_handled", "This item no longer needs attention"));
    }

    private static ConflictException stepRefused(Kind kind, UUID id, String reason) {
        return refused(
                kind,
                id,
                new ConflictException(
                        "step_refused", "The step's message still cannot be sent", Map.of("reason", reason)));
    }

    /** Logs a refusal by its code, and returns it to throw. */
    private static <E extends RuntimeException> E refused(Kind kind, UUID id, E refusal) {
        String code = refusal instanceof ApiException api ? api.code() : "unknown";
        log.info("attention.refused kind={} id={} reason={}", kind.code(), id, code);
        return refusal;
    }

    private static TenantContext member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("A step is retried or skipped by admins and staff only");
        }
        return context;
    }
}
