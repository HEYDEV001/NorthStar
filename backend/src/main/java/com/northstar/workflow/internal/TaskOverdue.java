package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * A task's overdue timer (step 3.9c, W30; workflow-spec.md section 8). Every task with a due time, a member's or the
 * engine's, gets one {@code timers} row of type {@value #TYPE} in the transaction that opens it: no stage entry, keyed
 * {@code task:<task>:overdue} (P1), attempt 1, started at the task's due time and due {@code overdue_after_hours} later
 * for a job step's task, {@link #DEFAULT} for any other, moved past the business's quiet hours and fired by
 * {@link FireTimer}, whose job locks only the timer. No kill switch holds it: it messages no client.
 *
 * <p>Firing reads the task without a lock: a task still open gets a {@code task} {@value TaskRows#OVERDUE} row on its
 * lead's timeline (the system's, to the admins), and the timer is done; otherwise the timer is cancelled as
 * {@value #TASK_CLOSED}. It records no engine event. Completing or cancelling a task cancels its timer as
 * {@value #TASK_CLOSED}, after the task in the lock order; a lead's deletion cancels it with the lead's other timers.
 * Every method runs inside the caller's transaction and tenant scope. Logs carry IDs and codes only.
 */
@Component
class TaskOverdue {

    private static final Logger log = LoggerFactory.getLogger(TaskOverdue.class);

    static final String TYPE = "task_overdue";

    /** How long after its due time a task is overdue, unless its job step says otherwise. */
    static final Duration DEFAULT = Duration.ofHours(4);

    /** An overdue timer cancelled because its task was completed or cancelled, or found so when it fired. */
    static final String TASK_CLOSED = "task_closed";

    private final TimerRows timers;
    private final TaskRows tasks;
    private final TenantSettings settings;
    private final Jobs jobs;

    TaskOverdue(TimerRows timers, TaskRows tasks, TenantSettings settings, Jobs jobs) {
        this.timers = timers;
        this.tasks = tasks;
        this.settings = settings;
        this.jobs = jobs;
    }

    /** The overdue timer's key for a task: one per task (P1). */
    static String key(UUID taskId) {
        return "task:" + Objects.requireNonNull(taskId, "taskId") + ":overdue";
    }

    /** Schedules the task's overdue timer, {@code after} its due time; once (P1). */
    void schedule(UUID taskId, UUID leadId, Instant dueAt, Duration after) {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(dueAt, "dueAt");
        if (after.isNegative()) throw new IllegalArgumentException("A task is overdue after its due time");
        Instant due = dueAt.plus(after);
        Instant fire = settings.quietHours().nextAllowed(due, settings.timezone());
        UUID id = UUID.randomUUID();
        UUID job = FireTimer.jobIdFor(id, fire);
        boolean inserted = timers.insert(new TimerRows.NewTimer(
                id, leadId, null, TYPE, key(taskId), 1, null, null, null, taskId, dueAt, due, fire, job));
        if (!inserted) return;
        jobs.schedule(job, fire, new FireTimer(TenantScope.require().tenantId(), id));
        log.info(
                "task.overdue_scheduled task_id={} lead_id={} timer_id={} fire_at={} delayed={}",
                taskId,
                leadId,
                id,
                fire,
                fire.isAfter(due));
    }

    /** Cancels these tasks' open overdue timers as {@value #TASK_CLOSED}, after the tasks in the lock order. */
    void cancel(Collection<UUID> taskIds) {
        int cancelled = timers.cancelOfTasks(taskIds, TASK_CLOSED);
        if (cancelled > 0) log.info("task.overdue_cancelled reason={} cancelled={}", TASK_CLOSED, cancelled);
    }

    /**
     * Fires an overdue timer its job has locked and found due outside quiet hours: records the task overdue if it is
     * still open, else cancels the timer as {@value #TASK_CLOSED}.
     */
    void fire(TimerRows.Timer timer) {
        if (!TYPE.equals(timer.type())) throw new IllegalArgumentException("Not an overdue timer");
        Optional<TaskRows.Row> found = tasks.find(timer.taskId());
        if (found.isEmpty() || !TaskRows.OPEN.equals(found.get().task().status())) {
            timers.cancel(timer.id(), TASK_CLOSED);
            log.info(
                    "task.overdue_cancelled timer_id={} task_id={} reason={}", timer.id(), timer.taskId(), TASK_CLOSED);
            return;
        }
        TaskRows.Row task = found.get();
        timers.markFired(timer.id());
        timers.finish(timer.id(), null);
        tasks.overdueTimeline(
                task.task().leadId(),
                task.contactId(),
                task.task().id(),
                task.task().ownerMembershipId(),
                timer.startedAt());
        log.info(
                "task.overdue timer_id={} task_id={} lead_id={} owner_membership_id={} to={}",
                timer.id(),
                task.task().id(),
                task.task().leadId(),
                task.task().ownerMembershipId(),
                TaskRows.TO_ADMINS);
    }
}
