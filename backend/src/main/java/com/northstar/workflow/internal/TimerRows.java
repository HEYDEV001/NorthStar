package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadTimers;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code timers} table (step 3.6a, data-model.md section 6) and the timeline's {@code timer} rows. Native SQL with
 * bind parameters and an explicit tenant filter on top of RLS (D7), inside the caller's transaction and tenant scope.
 * The engine reads and changes a lead's timers after locking the lead; a timer's job locks only its own row.
 */
@Component
class TimerRows {

    static final String SCHEDULED = "scheduled";
    static final String FIRED = "fired";
    static final String DONE = "done";
    static final String CANCELLED = "cancelled";

    private static final String COLUMNS = """
            id, lead_id, stage_entry_id, type, timer_key, attempt, step_index, step_action, action_id, task_id, started_at,
            due_at, fire_at, job_id, status, reason, fired_at, held_since""";

    private static final String INSERT = """
            insert into northstar.timers
              (id, tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, step_index, step_action, action_id,
               task_id, started_at, due_at, fire_at, job_id)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict on constraint timers_key do nothing""";

    private static final String BY_KEY =
            "select " + COLUMNS + " from northstar.timers where tenant_id = ? and timer_key = ?";

    private static final String FIND = "select " + COLUMNS + " from northstar.timers where tenant_id = ? and id = ?";

    // A step's timer (timers_stage_entry_step); at most one, as its key is the step's.
    private static final String OF_STEP = "select " + COLUMNS
            + " from northstar.timers where tenant_id = ? and stage_entry_id = ? and step_index = ?"
            + " order by created_at, id limit 1";

    private static final String LOCK =
            "select " + COLUMNS + " from northstar.timers where tenant_id = ? and id = ? for update";

    private static final String HAS_TYPE_IN_ENTRY = """
            select exists (
              select from northstar.timers where tenant_id = ? and stage_entry_id = ? and type = ?)""";

    private static final String MARK_FIRED = """
            update northstar.timers set status = 'fired', fired_at = now()
            where tenant_id = ? and id = ? and status = 'scheduled'""";

    private static final String RESCHEDULE = """
            update northstar.timers set fire_at = ?, job_id = ?
            where tenant_id = ? and id = ? and status = 'scheduled'""";

    private static final String FINISH = """
            update northstar.timers set status = 'done', reason = ?
            where tenant_id = ? and id = ? and status = 'fired'""";

    private static final String CANCEL_ONE = """
            update northstar.timers set status = 'cancelled', reason = ?
            where tenant_id = ? and id = ? and status in ('scheduled', 'fired')""";

    // The lead's open timers outside its current stage entry (timers_open_by_lead). Not an approval reminder (step
    // 3.7d) or an overdue timer (step 3.9c), which belong to no stage entry and end with their action or task.
    private static final String CANCEL_OUTSIDE_ENTRY = """
            update northstar.timers set status = 'cancelled', reason = ?
            where tenant_id = ? and lead_id = ? and status in ('scheduled', 'fired') and stage_entry_id is not null
              and stage_entry_id is distinct from ?""";

    // An action's open reminders (timers_by_action).
    private static final String CANCEL_REMINDERS = """
            update northstar.timers set status = 'cancelled', reason = ?
            where tenant_id = ? and action_id = ? and status in ('scheduled', 'fired')""";

    // These tasks' open overdue timers (step 3.9c; timers_by_task).
    private static final String CANCEL_OF_TASKS = """
            update northstar.timers set status = 'cancelled', reason = ?
            where tenant_id = ? and task_id = any (?) and status in ('scheduled', 'fired')""";

    // These actions' reminders, by action and attempt (timers_by_action), as the caller may see them.
    private static final String REMINDERS = """
            select action_id, attempt, fire_at, status, fired_at from northstar.timers
            where tenant_id = ? and action_id = any (?)
            order by action_id, attempt""";

    // The lead's open timers of these types (timers_open_by_lead).
    private static final String CANCEL_OF_TYPES = """
            update northstar.timers set status = 'cancelled', reason = ?
            where tenant_id = ? and lead_id = ? and status in ('scheduled', 'fired') and type = any (?)""";

    // Every open timer of a deleted lead (step 3.9a; timers_open_by_lead), its approval reminders included.
    private static final String CANCEL_FOR_LEAD = """
            update northstar.timers set status = 'cancelled', reason = ?
            where tenant_id = ? and lead_id = ? and status in ('scheduled', 'fired')""";

    // The lead's timers still to fire, as its page shows them (step 3.9a; timers_open_by_lead).
    private static final String SCHEDULED_OF_LEAD = """
            select id, type, attempt, due_at, fire_at, held_since from northstar.timers
            where tenant_id = ? and lead_id = ? and status = 'scheduled'
            order by fire_at, id""";

    // The sweep's: scheduled timers whose job seems lost, oldest first (timers_scheduled_due), but none of these types
    // (a paused business's held timers, step 3.8c).
    private static final String DUE = """
            select id from northstar.timers
            where tenant_id = ? and status = 'scheduled' and fire_at < now() - cast(? as interval)
              and not (type = any (?))
            order by fire_at, id
            limit ?""";

    // A timer held while the business's automation is paused (step 3.8c): when it was due to fire, the first time only.
    private static final String HOLD = """
            update northstar.timers set held_since = coalesce(held_since, ?)
            where tenant_id = ? and id = ? and status = 'scheduled'""";

    // What a release queues (step 3.8c): scheduled timers of these types past their fire time, oldest first.
    private static final String PAST_DUE_OF_TYPES = """
            select id from northstar.timers
            where tenant_id = ? and status = 'scheduled' and fire_at <= now() and type = any (?)
            order by fire_at, id
            limit ?""";

    private static final String INSERT_TIMELINE_ROW = """
            insert into northstar.timeline_events
              (tenant_id, lead_id, contact_id, type, actor_type, summary, data, ref_table, ref_id, occurred_at)
            values (?, ?, ?, 'timer', 'system', 'fired', cast(? as jsonb), 'events', ?, clock_timestamp())""";

    /**
     * A timer as stored; stepIndex and stepAction only on a step's timer (step 3.6c), actionId only on an approval
     * reminder (step 3.7d, which has no stageEntryId), taskId only on an overdue timer (step 3.9c, which has none
     * either), reason only when it has one, firedAt once it fired, heldSince only on one the business's paused
     * automation held (step 3.8c).
     */
    record Timer(
            UUID id,
            UUID leadId,
            UUID stageEntryId,
            String type,
            String key,
            int attempt,
            Integer stepIndex,
            String stepAction,
            UUID actionId,
            UUID taskId,
            Instant startedAt,
            Instant dueAt,
            Instant fireAt,
            UUID jobId,
            String status,
            String reason,
            Instant firedAt,
            Instant heldSince) {

        /** Whether it is a step's timer (step 3.6c), whose firing queues its step's send. */
        boolean isStepTimer() {
            return stepIndex != null;
        }
    }

    /**
     * A timer to schedule: everything but its status, which starts as scheduled. stepIndex and stepAction are a step's
     * timer's (step 3.6c), both null on a follow-up's; an approval reminder (step 3.7d) names its action, an overdue
     * timer (step 3.9c) its task, and neither a stage entry; every other timer names a stage entry only.
     */
    record NewTimer(
            UUID id,
            UUID leadId,
            UUID stageEntryId,
            String type,
            String key,
            int attempt,
            Integer stepIndex,
            String stepAction,
            UUID actionId,
            UUID taskId,
            Instant startedAt,
            Instant dueAt,
            Instant fireAt,
            UUID jobId) {

        NewTimer {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(leadId, "leadId");
            int named = (stageEntryId == null ? 0 : 1) + (actionId == null ? 0 : 1) + (taskId == null ? 0 : 1);
            if (named != 1) {
                throw new IllegalArgumentException(
                        "A timer names a stage entry, or (a reminder) an action, or (an overdue timer) a task");
            }
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(startedAt, "startedAt");
            Objects.requireNonNull(dueAt, "dueAt");
            Objects.requireNonNull(fireAt, "fireAt");
            Objects.requireNonNull(jobId, "jobId");
            if ((stepIndex == null) != (stepAction == null)) {
                throw new IllegalArgumentException("A step's timer names its step index and action together");
            }
        }
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;

    TimerRows(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Inserts the timer unless one with its key exists (P1); true when this call inserted it. */
    boolean insert(NewTimer timer) {
        return jdbc.sql(INSERT)
                        .param(timer.id())
                        .param(tenant())
                        .param(timer.leadId())
                        .param(timer.stageEntryId())
                        .param(timer.type())
                        .param(timer.key())
                        .param(timer.attempt())
                        .param(timer.stepIndex())
                        .param(timer.stepAction())
                        .param(timer.actionId())
                        .param(timer.taskId())
                        .param(utc(timer.startedAt()))
                        .param(utc(timer.dueAt()))
                        .param(utc(timer.fireAt()))
                        .param(timer.jobId())
                        .update()
                == 1;
    }

    Optional<Timer> byKey(String key) {
        return jdbc.sql(BY_KEY)
                .param(tenant())
                .param(key)
                .query(TimerRows::timer)
                .optional();
    }

    /** The step's timer in this stage entry (step 3.6c), as it is, unlocked. */
    Optional<Timer> ofStep(UUID stageEntryId, int stepIndex) {
        return jdbc.sql(OF_STEP)
                .param(tenant())
                .param(Objects.requireNonNull(stageEntryId, "stageEntryId"))
                .param(stepIndex)
                .query(TimerRows::timer)
                .optional();
    }

    /** The timer as it is, unlocked. */
    Optional<Timer> find(UUID timerId) {
        return jdbc.sql(FIND)
                .param(tenant())
                .param(timerId)
                .query(TimerRows::timer)
                .optional();
    }

    /** The timer, locked for this transaction. */
    Optional<Timer> lock(UUID timerId) {
        return jdbc.sql(LOCK)
                .param(tenant())
                .param(timerId)
                .query(TimerRows::timer)
                .optional();
    }

    /** Whether the stage entry ever had a timer of this type, whatever became of it. */
    boolean hasTypeInEntry(UUID stageEntryId, String type) {
        return Boolean.TRUE.equals(jdbc.sql(HAS_TYPE_IN_ENTRY)
                .param(tenant())
                .param(stageEntryId)
                .param(type)
                .query(Boolean.class)
                .single());
    }

    boolean markFired(UUID timerId) {
        return jdbc.sql(MARK_FIRED).param(tenant()).param(timerId).update() == 1;
    }

    boolean reschedule(UUID timerId, Instant fireAt, UUID jobId) {
        return jdbc.sql(RESCHEDULE)
                        .param(utc(fireAt))
                        .param(jobId)
                        .param(tenant())
                        .param(timerId)
                        .update()
                == 1;
    }

    /** A fired timer the engine acted on; reason says why nothing was sent, or null. */
    boolean finish(UUID timerId, String reason) {
        return jdbc.sql(FINISH).param(reason).param(tenant()).param(timerId).update() == 1;
    }

    boolean cancel(UUID timerId, String reason) {
        return jdbc.sql(CANCEL_ONE)
                        .param(Objects.requireNonNull(reason, "reason"))
                        .param(tenant())
                        .param(timerId)
                        .update()
                == 1;
    }

    /** Cancels the lead's open timers of every stage entry but this one (null: all of them); returns how many. */
    int cancelOutsideEntry(UUID leadId, UUID stageEntryId, String reason) {
        return jdbc.sql(CANCEL_OUTSIDE_ENTRY)
                .param(Objects.requireNonNull(reason, "reason"))
                .param(tenant())
                .param(Objects.requireNonNull(leadId, "leadId"))
                .param(stageEntryId)
                .update();
    }

    /** Cancels the action's open reminders (step 3.7d); returns how many. */
    int cancelReminders(UUID actionId, String reason) {
        return jdbc.sql(CANCEL_REMINDERS)
                .param(Objects.requireNonNull(reason, "reason"))
                .param(tenant())
                .param(Objects.requireNonNull(actionId, "actionId"))
                .update();
    }

    /** Cancels these tasks' open overdue timers (step 3.9c); returns how many. */
    int cancelOfTasks(Collection<UUID> taskIds, String reason) {
        if (taskIds.isEmpty()) return 0;
        return jdbc.sql(CANCEL_OF_TASKS)
                .param(Objects.requireNonNull(reason, "reason"))
                .param(tenant())
                .param(taskIds.toArray(UUID[]::new))
                .update();
    }

    /** A reminder as the list of waiting actions shows it (step 3.7d): when it fires or fired, and its status. */
    record Reminder(UUID actionId, int attempt, Instant fireAt, String status, Instant firedAt) {}

    /** These actions' reminders, by action and attempt, as the caller may see them. */
    List<Reminder> remindersOf(Collection<UUID> actionIds) {
        if (actionIds.isEmpty()) return List.of();
        return jdbc.sql(REMINDERS)
                .param(tenant())
                .param(actionIds.toArray(UUID[]::new))
                .query((row, n) -> {
                    OffsetDateTime fired = row.getObject("fired_at", OffsetDateTime.class);
                    return new Reminder(
                            row.getObject("action_id", UUID.class),
                            row.getInt("attempt"),
                            row.getObject("fire_at", OffsetDateTime.class).toInstant(),
                            row.getString("status"),
                            fired == null ? null : fired.toInstant());
                })
                .list();
    }

    /** Cancels the lead's open timers of these types; returns how many. */
    int cancelOfTypes(UUID leadId, List<String> types, String reason) {
        return jdbc.sql(CANCEL_OF_TYPES)
                .param(Objects.requireNonNull(reason, "reason"))
                .param(tenant())
                .param(Objects.requireNonNull(leadId, "leadId"))
                .param(types.toArray(String[]::new))
                .update();
    }

    /** Cancels every open timer of the lead, approval reminders included (step 3.9a: a deletion); returns how many. */
    int cancelForLead(UUID leadId, String reason) {
        return jdbc.sql(CANCEL_FOR_LEAD)
                .param(Objects.requireNonNull(reason, "reason"))
                .param(tenant())
                .param(Objects.requireNonNull(leadId, "leadId"))
                .update();
    }

    /** The lead's scheduled timers, by fire time, then ID, as the caller may see them (step 3.9a). */
    List<LeadTimers.OpenTimer> scheduledOf(UUID leadId) {
        return jdbc.sql(SCHEDULED_OF_LEAD)
                .param(tenant())
                .param(Objects.requireNonNull(leadId, "leadId"))
                .query((row, n) -> new LeadTimers.OpenTimer(
                        row.getObject("id", UUID.class),
                        row.getString("type"),
                        row.getInt("attempt"),
                        row.getObject("due_at", OffsetDateTime.class).toInstant(),
                        row.getObject("fire_at", OffsetDateTime.class).toInstant(),
                        instant(row.getObject("held_since", OffsetDateTime.class))))
                .list();
    }

    /** Scheduled timers more than {@code grace} past their fire time, oldest first, but none of these types. */
    List<UUID> due(Duration grace, List<String> skipTypes, int limit) {
        return jdbc.sql(DUE)
                .param(tenant())
                .param(grace.toString())
                .param(skipTypes.toArray(String[]::new))
                .param(limit)
                .query(UUID.class)
                .list();
    }

    /**
     * Holds a scheduled timer (step 3.8c): records {@code dueToFire}, when it was due to fire, unless it was held before.
     * The timer stays scheduled.
     */
    boolean hold(UUID timerId, Instant dueToFire) {
        return jdbc.sql(HOLD)
                        .param(utc(dueToFire))
                        .param(tenant())
                        .param(timerId)
                        .update()
                == 1;
    }

    /** Scheduled timers of these types past their fire time, oldest first (step 3.8c: what a release queues). */
    List<UUID> pastDueOfTypes(List<String> types, int limit) {
        return jdbc.sql(PAST_DUE_OF_TYPES)
                .param(tenant())
                .param(types.toArray(String[]::new))
                .param(limit)
                .query(UUID.class)
                .list();
    }

    /** The timeline's row for a timer the engine acted on: IDs, codes and numbers only. */
    void timeline(UUID contactId, Timer timer, String stage, String reason, UUID eventId) {
        ObjectNode data = json.createObjectNode();
        data.put("timer", timer.type());
        data.put("attempt", timer.attempt());
        data.put("stage", stage);
        data.put("stage_entry_id", timer.stageEntryId().toString());
        if (timer.isStepTimer()) data.put("step_index", timer.stepIndex());
        if (reason != null) data.put("reason", reason);
        jdbc.sql(INSERT_TIMELINE_ROW)
                .param(tenant())
                .param(timer.leadId())
                .param(contactId)
                .param(json.writeValueAsString(data))
                .param(eventId)
                .update();
    }

    private static Timer timer(ResultSet row, int n) throws SQLException {
        return new Timer(
                row.getObject("id", UUID.class),
                row.getObject("lead_id", UUID.class),
                row.getObject("stage_entry_id", UUID.class),
                row.getString("type"),
                row.getString("timer_key"),
                row.getInt("attempt"),
                row.getObject("step_index", Integer.class),
                row.getString("step_action"),
                row.getObject("action_id", UUID.class),
                row.getObject("task_id", UUID.class),
                row.getObject("started_at", OffsetDateTime.class).toInstant(),
                row.getObject("due_at", OffsetDateTime.class).toInstant(),
                row.getObject("fire_at", OffsetDateTime.class).toInstant(),
                row.getObject("job_id", UUID.class),
                row.getString("status"),
                row.getString("reason"),
                instant(row.getObject("fired_at", OffsetDateTime.class)),
                instant(row.getObject("held_since", OffsetDateTime.class)));
    }

    private static Instant instant(OffsetDateTime at) {
        return at == null ? null : at.toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }
}
