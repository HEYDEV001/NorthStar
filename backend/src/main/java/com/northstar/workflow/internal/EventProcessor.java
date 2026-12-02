package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.RetryPolicy;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Processes engine events (step 3.4a, workflow-spec.md section 6), as the system actor in the job's tenant: each event
 * once (P1), a lead's events one at a time and oldest first, each in its own transaction that does its work and records
 * its outcome.
 *
 * <p>Each transaction first takes the lead's processing lock ({@link EngineEventRows#lockLead}), which only the engine
 * takes, then reads the lead's oldest unprocessed event. A second job for the same lead waits for the lock and then
 * reads the next one, so two jobs never process a lead's events at the same time or out of order. Row locks come after
 * it, in the order every path that touches a contact's conversation, lead, actions and messages follows (step 3.5a): the
 * lead's contact (shared) and its conversation ({@link EventDispatcher}), then the lead's row (the move's no-key
 * update, {@link StageChanges}), then actions and messages (a step's actions, a closing lead's cancelled sends), and the
 * event's own row (its close).
 *
 * <p>A failed attempt rolls back everything it did; a second transaction records it ({@link EventFailures}) and
 * schedules the retry on {@link #RETRIES}, and the lead's later events wait behind it. After the last attempt the event
 * is closed as {@code failed} and the lead's later events go on; the lead does not move (decided 29 Nov 2026). A missing
 * tenant context is never recorded: it fails the job loudly (P10).
 *
 * <p>Logs carry event, lead and row IDs, event types, fixed codes, counts and exception classes only; never a payload or
 * an exception's message.
 */
@Component
class EventProcessor {

    private static final Logger log = LoggerFactory.getLogger(EventProcessor.class);

    /** workflow-spec.md section 10's engine-event row: as WhatsApp send, 6 attempts. */
    static final RetryPolicy RETRIES = RetryPolicy.STANDARD_BACKOFF;

    /** The failed attempt that raises the repeated-failure alert when it will still be retried (section 10). */
    static final int REPEATED_FAILURE_ALERT_AT = 3;

    /** At most this many events per run; a lead with more is queued again to go on. */
    static final int BATCH = 500;

    private final EngineEventRows rows;
    private final EventDispatcher dispatcher;
    private final Jobs jobs;
    private final TransactionTemplate transactions;

    EventProcessor(
            EngineEventRows rows,
            EventDispatcher dispatcher,
            Jobs jobs,
            PlatformTransactionManager transactionManager) {
        this.rows = rows;
        this.dispatcher = dispatcher;
        this.jobs = jobs;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Processes the queue this event is in: a lead-less event alone, or its lead's unprocessed events, oldest first, until
     * none is left or the oldest waits for its retry. False if the current tenant has no such event.
     */
    boolean process(UUID eventId) {
        EngineEventRows.Found found =
                transactions.execute(status -> rows.find(eventId).orElse(null));
        if (found == null) return false;
        if (found.leadId() == null) {
            if (Boolean.TRUE.equals(transactions.execute(status -> rows.closeLeadless(eventId)))) {
                log.info("engine.event_processed event_id={} outcome={}", eventId, EventOutcome.NO_LEAD.code());
            }
            return true;
        }
        drain(found.leadId());
        return true;
    }

    /** What one transaction of a lead's queue did. */
    private sealed interface Step {}

    private record Empty() implements Step {}

    private record Waiting(EngineEventRows.Head head) implements Step {}

    private record Processed(EngineEventRows.Head head, EventOutcome outcome) implements Step {}

    private void drain(UUID leadId) {
        UUID tenant = TenantScope.require().tenantId();
        UUID last = null;
        for (int n = 0; n < BATCH; n++) {
            AtomicReference<EngineEventRows.Head> attempted = new AtomicReference<>();
            Step step;
            try {
                step = transactions.execute(status -> next(tenant, leadId, attempted));
            } catch (RuntimeException e) {
                if (EventFailures.isTenantContextFailure(e)) throw e;
                EngineEventRows.Head head = attempted.get();
                if (head == null) {
                    // Nothing was attempted (the lock or the read failed): the sweep queues the lead again.
                    log.warn(
                            "engine.events_unavailable lead_id={} error={} exception={}",
                            leadId,
                            EventFailures.code(e),
                            e.getClass().getName());
                    return;
                }
                if (!recordFailure(tenant, leadId, head, e)) return;
                last = head.id();
                continue;
            }
            switch (step) {
                case Empty empty -> {
                    return;
                }
                case Waiting waiting -> {
                    log.info(
                            "engine.event_waiting event_id={} lead_id={} attempts={} next_attempt_at={}",
                            waiting.head().id(),
                            leadId,
                            waiting.head().attempts(),
                            waiting.head().nextAttemptAt());
                    return;
                }
                case Processed processed -> {
                    last = processed.head().id();
                    log.info(
                            "engine.event_processed event_id={} lead_id={} type={} outcome={}",
                            processed.head().id(),
                            leadId,
                            processed.head().type(),
                            processed.outcome().code());
                }
            }
        }
        // A long queue: go on in a job of its own rather than hold this one.
        log.info("engine.events_continue lead_id={} batch={}", leadId, BATCH);
        jobs.enqueue(ProcessEngineEvent.continueJobIdFor(last), new ProcessEngineEvent(tenant, last));
    }

    /** One transaction: the lead's lock, its oldest unprocessed event, and that event's work and outcome. */
    private Step next(UUID tenant, UUID leadId, AtomicReference<EngineEventRows.Head> attempted) {
        rows.lockLead(leadId);
        EngineEventRows.Head head = rows.head(leadId).orElse(null);
        if (head == null) return new Empty();
        if (head.nextAttemptAt() != null && head.nextAttemptAt().isAfter(Instant.now())) {
            // Its retry job was scheduled with the failure; this makes sure it exists (JobRunr skips a known ID).
            jobs.schedule(
                    ProcessEngineEvent.retryJobIdFor(head.id(), head.attempts()),
                    head.nextAttemptAt(),
                    new ProcessEngineEvent(tenant, head.id()));
            return new Waiting(head);
        }
        attempted.set(head);
        EventOutcome outcome = dispatcher.dispatch(leadId, head);
        rows.finish(head.id(), outcome);
        return new Processed(head, outcome);
    }

    /**
     * Records a failed attempt in its own transaction: a retry on the schedule, or after the last attempt the event
     * closed as {@code failed}. True when the lead's queue goes on now (the event is closed), false when it waits.
     */
    private boolean recordFailure(UUID tenant, UUID leadId, EngineEventRows.Head head, RuntimeException failure) {
        String code = EventFailures.code(failure);
        int attempt = head.attempts() + 1;
        Instant next = RETRIES.nextAttemptAt(attempt, Instant.now(), Instant.now(), null);
        boolean last = next == null;
        Boolean recorded;
        try {
            recorded = transactions.execute(status -> {
                rows.lockLead(leadId);
                if (last) return rows.closeFailed(head.id(), head.attempts(), code);
                boolean retry = rows.recordRetry(head.id(), head.attempts(), code, next);
                if (retry) {
                    jobs.schedule(
                            ProcessEngineEvent.retryJobIdFor(head.id(), attempt),
                            next,
                            new ProcessEngineEvent(tenant, head.id()));
                }
                return retry;
            });
        } catch (RuntimeException e) {
            if (EventFailures.isTenantContextFailure(e)) throw e;
            // The attempt goes unrecorded; the event stays as it was and the sweep queues it again.
            log.warn(
                    "engine.event_failure_unrecorded event_id={} lead_id={} error={} exception={}",
                    head.id(),
                    leadId,
                    EventFailures.code(e),
                    e.getClass().getName());
            return false;
        }
        if (!Boolean.TRUE.equals(recorded)) {
            // Another run recorded or processed it meanwhile: its own outcome stands.
            log.info("engine.event_failure_superseded event_id={} lead_id={}", head.id(), leadId);
            return false;
        }
        if (last) {
            // The final-failure alert (section 10): an ERROR line until notifications land.
            log.error(
                    "engine.event_failed event_id={} lead_id={} type={} attempt={} error={} final=true exception={}",
                    head.id(),
                    leadId,
                    head.type(),
                    attempt,
                    code,
                    failure.getClass().getName());
            return true;
        }
        log.warn(
                "engine.event_failed event_id={} lead_id={} type={} attempt={} error={} final=false exception={}"
                        + " next_attempt_at={}",
                head.id(),
                leadId,
                head.type(),
                attempt,
                code,
                failure.getClass().getName(),
                next);
        if (attempt == REPEATED_FAILURE_ALERT_AT) {
            // The repeated-failure alert (section 10), raised once.
            log.warn(
                    "engine.event_failed_repeatedly event_id={} lead_id={} attempts={} error={}",
                    head.id(),
                    leadId,
                    attempt,
                    code);
        }
        return false;
    }
}
