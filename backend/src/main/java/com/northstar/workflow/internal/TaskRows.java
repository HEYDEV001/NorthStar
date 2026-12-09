package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadTasks.Task;
import com.northstar.workflow.internal.StageChanges.Actor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code tasks} table (step 3.9b, data-model.md section 8) and the timeline's {@code task} rows. Native SQL with
 * bind parameters and an explicit tenant filter on top of RLS (D7), inside the caller's transaction and tenant scope.
 * Every read is of a task whose lead is not deleted. A lead's tasks are changed after the lead is locked, and before
 * its timers (workflow-spec.md section 6). Since step 3.9c the system opens tasks of its own, keyed by what opened them
 * ({@code source_key}), and one of those may have no owner.
 */
@Component
class TaskRows {

    static final String OPEN = "open";
    static final String DONE = "done";
    static final String CANCELLED = "cancelled";
    static final String TASK = "task";

    /** An overdue task's timeline summary (step 3.9c), and who it goes to. */
    static final String OVERDUE = "overdue";

    static final String TO_ADMINS = "admins";

    private static final String COLUMNS = """
            t.id, t.lead_id, t.title, t.owner_membership_id, t.due_at, t.status, t.completed_at, t.cancel_reason,
            t.created_by_membership_id, t.created_at""";

    private static final String VISIBLE = """
            from northstar.tasks t
            join northstar.leads l on l.tenant_id = t.tenant_id and l.id = t.lead_id and l.deleted_at is null
            where t.tenant_id = ?""";

    private static final String FIND = "select " + COLUMNS + ", l.contact_id " + VISIBLE + " and t.id = ?";

    private static final String OPEN_OF_LEAD = "select " + COLUMNS + ", l.contact_id " + VISIBLE
            + " and t.lead_id = ? and t.status = 'open' order by t.due_at nulls last, t.created_at, t.id";

    private static final String INSERT = """
            insert into northstar.tasks
              (id, tenant_id, lead_id, title, owner_membership_id, due_at, created_by_membership_id)
            values (?, ?, ?, ?, ?, ?, ?)""";

    // A task the system opens (step 3.9c): once per source key (tasks_source_key, P1).
    private static final String INSERT_SYSTEM = """
            insert into northstar.tasks
              (id, tenant_id, lead_id, title, owner_membership_id, due_at, created_by_membership_id, source_key)
            values (?, ?, ?, ?, ?, ?, null, ?)
            on conflict on constraint tasks_source_key do nothing""";

    // A no-key update lock, as a lead's: an overdue timer's foreign key check on its task (step 3.9c) takes a key
    // share lock, which must not wait on a task being completed while that completion waits on the timer.
    private static final String LOCK =
            "select id from northstar.tasks where tenant_id = ? and id = ? for no key update";

    private static final String COMPLETE = """
            update northstar.tasks set status = 'done', completed_at = now()
            where tenant_id = ? and id = ? and status = 'open'""";

    private static final String CANCEL = """
            update northstar.tasks set status = 'cancelled', cancel_reason = ?
            where tenant_id = ? and id = ? and status = 'open'""";

    // The lead's open tasks (tasks_open_by_lead), cancelled when it closes or is deleted.
    private static final String CANCEL_OPEN_OF_LEAD = """
            update northstar.tasks set status = 'cancelled', cancel_reason = ?
            where tenant_id = ? and lead_id = ? and status = 'open'
            returning id, owner_membership_id""";

    // The previous assignee's open tasks on the lead, or its unowned ones (step 3.9c), moved to the new assignee
    // (tasks_open_by_lead).
    private static final String MOVE_OPEN = """
            update northstar.tasks set owner_membership_id = ?
            where tenant_id = ? and lead_id = ? and status = 'open' and owner_membership_id is not distinct from ?""";

    private final JdbcClient jdbc;
    private final TimelineRows timeline;

    TaskRows(JdbcClient jdbc, TimelineRows timeline) {
        this.jdbc = jdbc;
        this.timeline = timeline;
    }

    /** A task as stored, with its lead's contact (for its timeline rows). */
    record Row(Task task, UUID contactId) {}

    /** A task cancelled with its lead. */
    record Cancelled(UUID id, UUID ownerMembershipId) {}

    Optional<Row> find(UUID taskId) {
        return jdbc.sql(FIND).param(tenant()).param(taskId).query(TaskRows::row).optional();
    }

    List<Row> openOf(UUID leadId) {
        return jdbc.sql(OPEN_OF_LEAD)
                .param(tenant())
                .param(leadId)
                .query(TaskRows::row)
                .list();
    }

    void insert(UUID taskId, UUID leadId, String title, UUID owner, Instant dueAt, UUID createdBy) {
        jdbc.sql(INSERT)
                .param(taskId)
                .param(tenant())
                .param(leadId)
                .param(title)
                .param(owner)
                .param(dueAt == null ? null : OffsetDateTime.ofInstant(dueAt, java.time.ZoneOffset.UTC))
                .param(createdBy)
                .update();
    }

    /**
     * Inserts a task the system opens (step 3.9c): no creator, keyed by what opened it; owner null on a lead with no
     * assignee. False when a task with this key exists (P1).
     */
    boolean insertSystem(UUID taskId, UUID leadId, String title, UUID owner, Instant dueAt, String sourceKey) {
        return jdbc.sql(INSERT_SYSTEM)
                        .param(taskId)
                        .param(tenant())
                        .param(leadId)
                        .param(title)
                        .param(owner)
                        .param(dueAt == null ? null : OffsetDateTime.ofInstant(dueAt, java.time.ZoneOffset.UTC))
                        .param(Objects.requireNonNull(sourceKey, "sourceKey"))
                        .update()
                == 1;
    }

    /** Locks the task's row (after its lead's); false when the caller cannot see it. */
    boolean lock(UUID taskId) {
        return jdbc.sql(LOCK)
                .param(tenant())
                .param(taskId)
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    boolean complete(UUID taskId) {
        return jdbc.sql(COMPLETE).param(tenant()).param(taskId).update() == 1;
    }

    boolean cancel(UUID taskId, String reason) {
        return jdbc.sql(CANCEL).param(reason).param(tenant()).param(taskId).update() == 1;
    }

    /** Cancels the lead's open tasks with this reason; returns them. The caller writes any timeline rows. */
    List<Cancelled> cancelOpenOf(UUID leadId, String reason) {
        return jdbc.sql(CANCEL_OPEN_OF_LEAD)
                .param(Objects.requireNonNull(reason, "reason"))
                .param(tenant())
                .param(Objects.requireNonNull(leadId, "leadId"))
                .query((row, n) -> new Cancelled(
                        row.getObject("id", UUID.class), row.getObject("owner_membership_id", UUID.class)))
                .list();
    }

    /**
     * Moves the open tasks of the lead owned by {@code from} to {@code to} (from null: its unowned ones, step 3.9c);
     * returns how many.
     */
    int moveOpen(UUID leadId, UUID from, UUID to) {
        return jdbc.sql(MOVE_OPEN)
                .param(Objects.requireNonNull(to, "to"))
                .param(tenant())
                .param(Objects.requireNonNull(leadId, "leadId"))
                .param(from)
                .update();
    }

    /**
     * The task's timeline row: summary {@code opened}, {@code done} or {@code cancelled}; never its title. Owner null for
     * an unowned task (step 3.9c).
     */
    void timeline(
            UUID leadId,
            UUID contactId,
            UUID taskId,
            Actor actor,
            String summary,
            UUID owner,
            Instant dueAt,
            String reason) {
        ObjectNode data = timeline.data();
        putId(data, "owner", owner);
        if ("opened".equals(summary)) data.put("due_at", dueAt == null ? null : dueAt.toString());
        if (reason != null) data.put("reason", reason);
        timeline.insert(leadId, contactId, TASK, actor, "tasks", taskId, summary, data);
    }

    /**
     * An overdue task's timeline row (step 3.9c, W30): the system's, to the admins, with its owner (null: unowned) and
     * due time; never its title.
     */
    void overdueTimeline(UUID leadId, UUID contactId, UUID taskId, UUID owner, Instant dueAt) {
        ObjectNode data = timeline.data();
        putId(data, "owner", owner);
        data.put("due_at", dueAt.toString());
        data.put("to", TO_ADMINS);
        timeline.insert(leadId, contactId, TASK, Actor.of("system"), "tasks", taskId, OVERDUE, data);
    }

    private static void putId(ObjectNode data, String name, UUID id) {
        if (id == null) {
            data.putNull(name);
        } else {
            data.put(name, id.toString());
        }
    }

    private static Row row(ResultSet row, int n) throws SQLException {
        return new Row(
                new Task(
                        row.getObject("id", UUID.class),
                        row.getObject("lead_id", UUID.class),
                        row.getString("title"),
                        row.getObject("owner_membership_id", UUID.class),
                        instant(row.getObject("due_at", OffsetDateTime.class)),
                        row.getString("status"),
                        instant(row.getObject("completed_at", OffsetDateTime.class)),
                        row.getString("cancel_reason"),
                        row.getObject("created_by_membership_id", UUID.class),
                        instant(row.getObject("created_at", OffsetDateTime.class))),
                row.getObject("contact_id", UUID.class));
    }

    private static Instant instant(OffsetDateTime at) {
        return at == null ? null : at.toInstant();
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }
}
