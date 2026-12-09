package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.internal.StageChanges.Actor;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The tasks the engine opens (step 3.9c, workflow-spec.md sections 3, 5 and 8): a {@code job} step's, and a follow-up's
 * final firing's with {@code after_last: task}. Called inside the engine's transaction for the lead, as the system
 * actor, after the lead is locked and before its timers (section 6).
 *
 * <p>Each task is keyed by what opened it ({@code tasks.source_key}), so opening it again opens nothing (P1). Its owner
 * is the lead's assignee, read under the lead's lock; on a lead with none it is unowned, the admins' until the lead is
 * assigned. It gets an {@code opened} timeline row, the system's, and, with a due time, its overdue timer
 * ({@link TaskOverdue}). Logs carry IDs only, never a title.
 */
@Component
class EngineTasks {

    private static final Logger log = LoggerFactory.getLogger(EngineTasks.class);

    private static final String LEAD = """
            select contact_id, assigned_membership_id from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null""";

    private final JdbcClient jdbc;
    private final TaskRows tasks;
    private final TaskOverdue overdue;

    EngineTasks(JdbcClient jdbc, TaskRows tasks, TaskOverdue overdue) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.overdue = overdue;
    }

    private record LeadRef(UUID contactId, UUID assignee) {}

    /**
     * Opens the system's task on the lead, unless the key has one: the title from the lead's version, due at
     * {@code dueAt} (null: no due time) and overdue {@code overdueAfter} after it. True when this call opened it.
     */
    boolean open(UUID leadId, String sourceKey, String title, Instant dueAt, Duration overdueAfter) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(sourceKey, "sourceKey");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(overdueAfter, "overdueAfter");
        LeadRef lead = jdbc.sql(LEAD)
                .param(TenantScope.require().tenantId())
                .param(leadId)
                .query((row, n) -> new LeadRef(
                        row.getObject("contact_id", UUID.class), row.getObject("assigned_membership_id", UUID.class)))
                .optional()
                .orElseThrow(() -> new IllegalStateException("The lead the engine is processing is gone"));
        UUID taskId = UUID.randomUUID();
        if (!tasks.insertSystem(taskId, leadId, title, lead.assignee(), dueAt, sourceKey)) return false;
        tasks.timeline(leadId, lead.contactId(), taskId, Actor.of("system"), "opened", lead.assignee(), dueAt, null);
        if (dueAt != null) overdue.schedule(taskId, leadId, dueAt, overdueAfter);
        log.info(
                "task.opened task_id={} lead_id={} owner_membership_id={} actor=system",
                taskId,
                leadId,
                lead.assignee());
        return true;
    }
}
