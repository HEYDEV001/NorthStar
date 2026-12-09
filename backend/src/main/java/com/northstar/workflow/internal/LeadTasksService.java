package com.northstar.workflow.internal;

import com.northstar.api.ApiException;
import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadTasks;
import com.northstar.workflow.internal.StageChanges.Actor;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link LeadTasks} (step 3.9b, workflow-spec.md section 3). MANDATORY: every call joins the caller's transaction, and
 * a refusal is an API exception that rolls it back. The lead is locked first (a no-key update lock, as its moves take
 * it), so a task is never opened on a lead that a concurrent move has just closed, and never completed while its lead's
 * closing cancels it; then an admin's named owner (shared), then the task, then (step 3.9c) its overdue timer, which a
 * task with a due time gets when it opens and loses when it is completed or cancelled.
 *
 * <p>Logs carry IDs and codes only, never a title.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadTasksService implements LeadTasks {

    private static final Logger log = LoggerFactory.getLogger(LeadTasksService.class);

    private static final String LOCK_LEAD = """
            select contact_id, stage, assigned_membership_id from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null
            for no key update""";

    private final JdbcClient jdbc;
    private final TaskRows tasks;
    private final TaskOverdue overdue;
    private final TenantDirectory tenants;

    LeadTasksService(JdbcClient jdbc, TaskRows tasks, TaskOverdue overdue, TenantDirectory tenants) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.overdue = overdue;
        this.tenants = tenants;
    }

    /** The lead as a task change reads it, locked. */
    private record LeadRef(UUID contactId, String stage, UUID assignee) {}

    @Override
    public Task open(UUID leadId, String title, Instant dueAt, UUID ownerMembershipId, UUID taskId) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(taskId, "taskId");
        TenantContext context = member();
        UUID me = membership(leadId, "open");
        UUID owner = ownerMembershipId == null ? me : ownerMembershipId;
        if (context.role() == Role.STAFF && !owner.equals(me)) {
            throw refused(
                    leadId,
                    "open",
                    new ForbiddenException("owner_not_allowed", "A staff member opens tasks for themselves only"));
        }
        LeadRef lead =
                lockLead(leadId).orElseThrow(() -> refused(leadId, "open", new NotFoundException("lead", leadId)));
        if (StageEffects.CANCELS_CLIENT_SENDS.contains(lead.stage())) {
            throw refused(
                    leadId,
                    "open",
                    new ConflictException("lead_closed", "A lead in Junk, Lost or Cancelled takes no new task"));
        }
        if (!owner.equals(me)) {
            Optional<Role> role = tenants.lockActiveMemberRole(owner);
            if (role.isEmpty()) {
                throw refused(
                        leadId,
                        "open",
                        new UnprocessableException(
                                "owner_not_active", "A task is given only to an active member of the business"));
            }
            if (role.get() == Role.STAFF && !owner.equals(lead.assignee())) {
                throw refused(
                        leadId,
                        "open",
                        new UnprocessableException(
                                "owner_cannot_see_lead",
                                "A staff member owns tasks only on the leads assigned to them"));
            }
        }
        tasks.insert(taskId, leadId, title, owner, dueAt, me);
        tasks.timeline(leadId, lead.contactId(), taskId, Actor.staff(me), "opened", owner, dueAt, null);
        // A member's task with a due time is escalated once overdue (step 3.9c, W30): after the task, in its
        // transaction.
        if (dueAt != null) overdue.schedule(taskId, leadId, dueAt, TaskOverdue.DEFAULT);
        log.info(
                "task.opened task_id={} lead_id={} owner_membership_id={} actor_membership_id={}",
                taskId,
                leadId,
                owner,
                me);
        return tasks.find(taskId)
                .map(TaskRows.Row::task)
                .orElseThrow(() -> new IllegalStateException("A task just opened is visible to its opener"));
    }

    @Override
    public Task complete(UUID taskId) {
        return close(taskId, "complete");
    }

    @Override
    public Task cancel(UUID taskId) {
        return close(taskId, "cancel");
    }

    /** Completes or cancels the open task: its lead locked, then the task, then the caller and its status checked. */
    private Task close(UUID taskId, String operation) {
        Objects.requireNonNull(taskId, "taskId");
        TenantContext context = member();
        UUID me = membership(taskId, operation);
        TaskRows.Row found =
                tasks.find(taskId).orElseThrow(() -> refused(taskId, operation, new NotFoundException("task", taskId)));
        UUID leadId = found.task().leadId();
        if (lockLead(leadId).isEmpty() || !tasks.lock(taskId)) {
            throw refused(taskId, operation, new NotFoundException("task", taskId));
        }
        Task task = tasks.find(taskId)
                .map(TaskRows.Row::task)
                .orElseThrow(() -> refused(taskId, operation, new NotFoundException("task", taskId)));
        // An unowned task (step 3.9c) is the admins' alone; staff cannot even see one.
        if (context.role() != Role.ADMIN && !me.equals(task.ownerMembershipId())) {
            throw refused(
                    taskId,
                    operation,
                    new ForbiddenException(
                            "not_task_owner", "Only the task's owner or an admin may " + operation + " it"));
        }
        if (!TaskRows.OPEN.equals(task.status())) {
            throw refused(taskId, operation, new ConflictException("task_closed", "The task is no longer open"));
        }
        boolean done = operation.equals("complete");
        boolean changed = done ? tasks.complete(taskId) : tasks.cancel(taskId, MEMBER_CANCELLED);
        if (!changed) throw new IllegalStateException("An open task locked for its change changes");
        // Its overdue timer, after the task in the lock order (step 3.9c).
        overdue.cancel(List.of(taskId));
        tasks.timeline(
                leadId,
                found.contactId(),
                taskId,
                Actor.staff(me),
                done ? TaskRows.DONE : TaskRows.CANCELLED,
                task.ownerMembershipId(),
                null,
                done ? null : MEMBER_CANCELLED);
        log.info(
                "task.{} task_id={} lead_id={} actor_membership_id={}",
                done ? "done" : "cancelled",
                taskId,
                leadId,
                me);
        return tasks.find(taskId)
                .map(TaskRows.Row::task)
                .orElseThrow(() -> new IllegalStateException("A task just changed is visible to its changer"));
    }

    @Override
    public Optional<Task> task(UUID taskId) {
        Objects.requireNonNull(taskId, "taskId");
        member();
        return tasks.find(taskId).map(TaskRows.Row::task);
    }

    @Override
    public List<Task> openOf(UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        member();
        return tasks.openOf(leadId).stream().map(TaskRows.Row::task).toList();
    }

    private Optional<LeadRef> lockLead(UUID leadId) {
        return jdbc.sql(LOCK_LEAD)
                .param(TenantScope.require().tenantId())
                .param(leadId)
                .query((row, n) -> new LeadRef(
                        row.getObject("contact_id", UUID.class),
                        row.getString("stage"),
                        row.getObject("assigned_membership_id", UUID.class)))
                .optional();
    }

    private UUID membership(UUID id, String operation) {
        return tenants.currentMembershipId()
                .orElseThrow(() -> refused(
                        id,
                        operation,
                        new ForbiddenException("no_active_membership", "This account has no membership")));
    }

    private static TenantContext member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Tasks are opened and closed by admins and staff only");
        }
        return context;
    }

    /** Logs a refusal by its code, and returns it to throw. */
    private static <E extends ApiException> E refused(UUID id, String operation, E refusal) {
        log.info("task.{}_refused id={} reason={}", operation, id, refusal.code());
        return refusal;
    }
}
