package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionHandler;
import com.northstar.workflow.ActionRecipient;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Actions;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.FailureClass;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.OutboundCancellation;
import com.northstar.workflow.RecipientConsent;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link Actions}: creating, listing and resuming actions in the current tenant ({@link ApprovalsService} decides them).
 *
 * <p>An action that sends something to a contact names that contact, and one for a contact who has opted out is
 * created cancelled ({@value OutboundCancellation#CONTACT_OPTED_OUT}) and never queued (step 2.5, W32), unless it is
 * the one exception {@link RecipientConsent} allows (step 2.9b: a staff member's reply after the client wrote again). The consent is
 * read under the contact's shared lock in the creating transaction, so an opt-out being recorded at the same time is
 * waited for and seen; the database refuses any runnable insert for such a contact as the backstop (NSA01). Its
 * handler hears of the cancellation through {@link ActionHandler#closed} in the creating transaction (step 2.6a).
 *
 * <p>An action created to start later (step 4.4b) is pending with its start as the time it is due, so nothing claims it
 * before then, and its job is scheduled for that time; if the job is lost, the action sweep finds it once it is due.
 */
@Service
class ActionService implements Actions {

    private static final Logger log = LoggerFactory.getLogger(ActionService.class);

    private final ActionRepository actions;
    private final ActionHandlers handlers;
    private final RecipientConsent consent;
    private final Jobs jobs;
    private final ApprovalReminders reminders;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;

    ActionService(
            ActionRepository actions,
            ActionHandlers handlers,
            RecipientConsent consent,
            Jobs jobs,
            ApprovalReminders reminders,
            PlatformTransactionManager transactionManager) {
        this.actions = actions;
        this.handlers = handlers;
        this.consent = consent;
        this.jobs = jobs;
        this.reminders = reminders;
        this.transactions = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    @Override
    public Created create(NewAction request) {
        TenantContext context = TenantScope.require();
        ActionHandler handler = handlers.get(request.type())
                .orElseThrow(() -> new IllegalArgumentException("No handler for action type " + request.type()));
        boolean toContact = handler.recipient() == ActionRecipient.CONTACT;
        if (toContact != (request.recipientContactId() != null)) {
            throw new IllegalArgumentException(
                    toContact
                            ? "Action type " + request.type() + " messages a contact and needs its recipient"
                            : "Action type " + request.type() + " messages no contact and takes no recipient");
        }
        return transactions.execute(status -> {
            Instant now = ActionExecutor.now();
            boolean optedOut = toContact
                    && !consent.mayMessage(request.recipientContactId(), request.type(), request.payloadJson());
            String initialStatus;
            if (optedOut) initialStatus = Action.CANCELLED;
            else if (request.approval().needsReview()) initialStatus = Action.NEEDS_REVIEW;
            else initialStatus = Action.PENDING;
            Instant startAt = laterThan(now, request.startAt());
            int inserted = actions.insertIfAbsent(
                    UUID.randomUUID(),
                    context.tenantId(),
                    request.leadId(),
                    request.type(),
                    initialStatus,
                    request.idempotencyKey(),
                    request.mode().databaseValue(),
                    request.approval().databaseValue(),
                    request.payloadJson(),
                    dueAt(initialStatus, startAt, now),
                    request.stageEntryId(),
                    request.step() == null ? null : (short) request.step().index(),
                    request.step() == null ? null : request.step().action(),
                    request.step() == null ? null : request.step().replaces(),
                    request.timerId(),
                    request.recipientContactId(),
                    optedOut ? OutboundCancellation.CONTACT_OPTED_OUT : null,
                    startAt);
            Action action =
                    actions.findByIdempotencyKey(request.idempotencyKey()).orElseThrow();
            if (inserted == 1 && Action.PENDING.equals(action.getStatus())) {
                if (startAt == null) queue(action);
                else jobs.schedule(ActionExecutor.jobIdFor(action), action.getNextAttemptAt(), job(action));
            }
            // A lead's action that starts waiting for review is reminded at 30 minutes and 2 hours (step 3.7d, W35).
            if (inserted == 1 && Action.NEEDS_REVIEW.equals(action.getStatus()) && action.getLeadId() != null) {
                reminders.schedule(
                        action.getId(), action.getLeadId(), action.view().createdAt());
            }
            if (inserted == 1 && optedOut) {
                handlers.reportClosed(
                        action.getId(),
                        action.getType(),
                        action.getPayload(),
                        ClosedAction.Closing.CANCELLED,
                        OutboundCancellation.CONTACT_OPTED_OUT);
                log.info(
                        "action.cancelled action_id={} type={} reason={} at=create",
                        action.getId(),
                        action.getType(),
                        OutboundCancellation.CONTACT_OPTED_OUT);
            }
            return new Created(action.view(), inserted == 1);
        });
    }

    @Override
    public Optional<ActionView> find(UUID actionId) {
        TenantScope.require();
        return readOnly.execute(status -> actions.findById(actionId).map(Action::view));
    }

    @Override
    public List<ActionView> failed() {
        TenantScope.require();
        return readOnly.execute(status -> actions.findByStatusOrderByLastAttemptAtDesc(Action.FAILED).stream()
                .map(Action::view)
                .toList());
    }

    @Override
    public int resumePaused(String type) {
        TenantScope.require();
        return transactions.execute(status -> {
            // Auth pauses only: an action blocked on what it depends on resumes when that is back (step 2.8c).
            List<Action> paused = actions.findByStatusAndTypeAndLastErrorClass(
                    Action.PAUSED, type, FailureClass.AUTH.databaseValue());
            Instant now = ActionExecutor.now();
            for (Action action : paused) {
                action.resume(now);
                queue(action);
            }
            return paused.size();
        });
    }

    /** Queues the action's next attempt; the job is created after this transaction commits. */
    private void queue(Action action) {
        jobs.enqueue(ActionExecutor.jobIdFor(action), job(action));
    }

    private static ExecuteAction job(Action action) {
        return new ExecuteAction(action.getTenantId(), action.getId());
    }

    /** When a new action is due: a pending one at its start, or now; null for one that does not run yet, or ever. */
    private static Instant dueAt(String status, Instant startAt, Instant now) {
        if (!Action.PENDING.equals(status)) return null;
        return startAt == null ? now : startAt;
    }

    /** A requested start, in the microseconds Postgres stores, if it is still ahead; else null: it runs at once. */
    private static Instant laterThan(Instant now, Instant requested) {
        if (requested == null) return null;
        Instant start = requested.truncatedTo(ChronoUnit.MICROS);
        return start.isAfter(now) ? start : null;
    }
}
