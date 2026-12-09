package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.jobs.TenantJobHandler;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The job that fires a timer (step 3.6a, workflow-spec.md section 8), run by the worker as the system actor in the
 * timer's tenant. In one transaction it locks only the timer's row: a timer no longer scheduled (cancelled, or fired
 * already) does nothing, so running the job twice fires it once (P1). It checks the business's quiet hours again, at the
 * later of the timer's own time and now, so a job that runs late or a setting changed since still waits: the timer then
 * moves to their end, with a job of its own. Otherwise the timer is fired and {@code timer.fired} recorded on its lead,
 * which the engine processes in order with the lead's other events; an approval reminder (step 3.7d) and a task's
 * overdue timer (step 3.9c) record none, and are acted on here ({@link ApprovalReminders#fire}, {@link
 * TaskOverdue#fire}). While the business's or the platform's automation is paused (steps 3.8c, 3.8d), a timer that
 * messages the client ({@link StageTimers#CLIENT_FACING}) is held instead: it stays scheduled, records when it was due
 * to fire (the first time), and fires when a resume queues it again; an approval reminder and an overdue timer still
 * fire. A job naming a timer its tenant does not have is a
 * bug, and it fails loudly (P9), as does one without a tenant (P10, {@link TenantJobHandler}). Logs carry IDs and codes.
 */
@Component
public class FireTimerHandler extends TenantJobHandler<FireTimer> {

    private static final Logger log = LoggerFactory.getLogger(FireTimerHandler.class);

    private final TimerRows rows;
    private final ApprovalReminders reminders;
    private final TaskOverdue overdue;
    private final TenantSettings settings;
    private final AutomationSwitch automation;
    private final EngineEventsService events;
    private final Jobs jobs;
    private final TransactionTemplate transactions;

    FireTimerHandler(
            TenantDirectory tenants,
            TimerRows rows,
            ApprovalReminders reminders,
            TaskOverdue overdue,
            TenantSettings settings,
            AutomationSwitch automation,
            EngineEventsService events,
            Jobs jobs,
            PlatformTransactionManager transactionManager) {
        super(tenants);
        this.rows = rows;
        this.reminders = reminders;
        this.overdue = overdue;
        this.settings = settings;
        this.automation = automation;
        this.events = events;
        this.jobs = jobs;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    protected void runForTenant(FireTimer request) {
        transactions.executeWithoutResult(status -> fire(request.timerId()));
    }

    private void fire(UUID timerId) {
        TimerRows.Timer timer = rows.lock(timerId).orElse(null);
        if (timer == null) {
            log.error("timer.missing timer_id={}", timerId);
            throw new IllegalStateException("Timer not found in the job's tenant");
        }
        if (!TimerRows.SCHEDULED.equals(timer.status())) {
            log.info("timer.fire_skipped timer_id={} status={}", timerId, timer.status());
            return;
        }
        if (StageTimers.CLIENT_FACING.contains(timer.type()) && automation.held()) {
            rows.hold(timerId, timer.fireAt());
            log.info("timer.held timer_id={} lead_id={} type={}", timerId, timer.leadId(), timer.type());
            return;
        }
        Instant now = Instant.now();
        Instant at = timer.fireAt().isAfter(now) ? timer.fireAt() : now;
        Instant allowed = settings.quietHours().nextAllowed(at, settings.timezone());
        if (allowed.isAfter(at)) {
            UUID job = FireTimer.jobIdFor(timerId, allowed);
            rows.reschedule(timerId, allowed, job);
            jobs.schedule(job, allowed, new FireTimer(TenantScope.require().tenantId(), timerId));
            log.info("timer.quiet_hours timer_id={} lead_id={} fire_at={}", timerId, timer.leadId(), allowed);
            return;
        }
        if (ApprovalReminders.TYPE.equals(timer.type())) {
            reminders.fire(timer);
            return;
        }
        if (TaskOverdue.TYPE.equals(timer.type())) {
            overdue.fire(timer);
            return;
        }
        rows.markFired(timerId);
        events.recordTimerFired(timer.leadId(), timerId, timer.type(), timer.stageEntryId(), timer.attempt());
        log.info(
                "timer.fired timer_id={} lead_id={} type={} attempt={}",
                timerId,
                timer.leadId(),
                timer.type(),
                timer.attempt());
    }
}
