package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.ActionApproval;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Approval reminders (step 3.7d, W35; workflow-spec.md sections 8 and 9). An action of a lead that starts waiting for
 * review gets two {@code timers} rows of type {@value #TYPE}, counted from its creation: attempt 1 after
 * {@link #FIRST} to its approver, attempt 2 after {@link #SECOND} to the admins, each moved past the business's quiet
 * hours, keyed {@code approval:<action>:<attempt>} (P1) and fired by {@link FireTimer}, whose job locks only the
 * reminder.
 *
 * <p>Firing reads the action and its lead without a lock: an action still waiting gets an {@code approval}
 * {@code reminded} row on the lead's timeline (the system's), to its lead's assignee for attempt 1 of a {@code staff}
 * action of an assigned lead, else to the admins, and the reminder is done; otherwise the reminder is cancelled as
 * {@value #ACTION_CLOSED}. It records no engine event. Reminders end with their action: a decision cancels them as
 * {@value #ACTION_DECIDED}, any other closing (the closing hook) as {@value #ACTION_CLOSED}, always after the action in
 * the lock order. Until Phase 8 nothing is delivered (integration-specs.md section 8). Every method runs inside the
 * caller's transaction and tenant scope. Logs carry IDs and codes only.
 */
@Component
class ApprovalReminders {

    private static final Logger log = LoggerFactory.getLogger(ApprovalReminders.class);

    static final String TYPE = "approval_reminder";

    /** The first reminder, to the approver. */
    static final Duration FIRST = Duration.ofMinutes(30);

    /** The second reminder, to the admins. */
    static final Duration SECOND = Duration.ofHours(2);

    /** A reminder cancelled because its action was decided (approved, rejected or edited). */
    static final String ACTION_DECIDED = "action_decided";

    /** A reminder cancelled because its action closed any other way, or was found closed when it fired. */
    static final String ACTION_CLOSED = "action_closed";

    /** Who a reminder goes to. */
    static final String TO_ASSIGNEE = "assignee";

    static final String TO_ADMINS = "admins";

    private static final String KEY_PREFIX = "approval:";

    private final TimerRows timers;
    private final ApprovalRows rows;
    private final TenantSettings settings;
    private final Jobs jobs;

    ApprovalReminders(TimerRows timers, ApprovalRows rows, TenantSettings settings, Jobs jobs) {
        this.timers = timers;
        this.rows = rows;
        this.settings = settings;
        this.jobs = jobs;
    }

    /** Schedules the action's two reminders, counted from {@code start}, when it started waiting; once (P1). */
    void schedule(UUID actionId, UUID leadId, Instant start) {
        Objects.requireNonNull(actionId, "actionId");
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(start, "start");
        schedule(actionId, leadId, 1, start, FIRST);
        schedule(actionId, leadId, 2, start, SECOND);
    }

    private void schedule(UUID actionId, UUID leadId, int attempt, Instant start, Duration delay) {
        Instant due = start.plus(delay);
        Instant fire = settings.quietHours().nextAllowed(due, settings.timezone());
        UUID id = UUID.randomUUID();
        UUID job = FireTimer.jobIdFor(id, fire);
        boolean inserted = timers.insert(new TimerRows.NewTimer(
                id,
                leadId,
                null,
                TYPE,
                KEY_PREFIX + actionId + ":" + attempt,
                attempt,
                null,
                null,
                actionId,
                null,
                start,
                due,
                fire,
                job));
        if (!inserted) return;
        jobs.schedule(job, fire, new FireTimer(TenantScope.require().tenantId(), id));
        log.info(
                "approval.reminder_scheduled action_id={} lead_id={} timer_id={} attempt={} fire_at={} delayed={}",
                actionId,
                leadId,
                id,
                attempt,
                fire,
                fire.isAfter(due));
    }

    /** Cancels the action's open reminders with this reason (a fixed code above). */
    void cancel(UUID actionId, String reason) {
        int cancelled = timers.cancelReminders(actionId, reason);
        if (cancelled > 0) {
            log.info("approval.reminders_cancelled action_id={} reason={} cancelled={}", actionId, reason, cancelled);
        }
    }

    /**
     * Fires a reminder its job has locked and found due outside quiet hours: reminds of its action if the action still
     * waits, else cancels it as {@value #ACTION_CLOSED}.
     */
    void fire(TimerRows.Timer timer) {
        if (!TYPE.equals(timer.type())) throw new IllegalArgumentException("Not an approval reminder");
        UUID tenant = TenantScope.require().tenantId();
        Optional<ApprovalRows.Reminded> found = rows.reminded(tenant, timer.actionId());
        if (found.isEmpty() || !Action.NEEDS_REVIEW.equals(found.get().status())) {
            timers.cancel(timer.id(), ACTION_CLOSED);
            log.info(
                    "approval.reminder_cancelled timer_id={} action_id={} reason={}",
                    timer.id(),
                    timer.actionId(),
                    ACTION_CLOSED);
            return;
        }
        ApprovalRows.Reminded action = found.get();
        String to = to(timer.attempt(), action.approval(), action.assignee());
        UUID member = TO_ASSIGNEE.equals(to) ? action.assignee() : null;
        timers.markFired(timer.id());
        timers.finish(timer.id(), null);
        rows.recordReminder(tenant, timer.leadId(), timer.actionId(), action, timer.attempt(), to, member);
        log.info(
                "approval.reminded timer_id={} action_id={} lead_id={} attempt={} to={} membership_id={}",
                timer.id(),
                timer.actionId(),
                timer.leadId(),
                timer.attempt(),
                to,
                member);
    }

    /** These actions' reminders, as the caller may see them. */
    List<TimerRows.Reminder> of(List<UUID> actionIds) {
        return timers.remindersOf(actionIds);
    }

    /**
     * Who a reminder goes to: attempt 1 of a {@code staff} action to its lead's assignee, when the lead has one; every
     * other to the admins.
     */
    static String to(int attempt, String approval, UUID assignee) {
        boolean toAssignee =
                attempt == 1 && ActionApproval.STAFF.databaseValue().equals(approval) && assignee != null;
        return toAssignee ? TO_ASSIGNEE : TO_ADMINS;
    }
}
