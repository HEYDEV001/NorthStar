package com.northstar.workflow;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Members' tasks on a lead (step 3.9b, workflow-spec.md section 3). Every method runs only inside the caller's
 * transaction, as an admin or a staff member, in the current tenant, with RLS: a staff member sees and changes the tasks
 * of their own leads only. A task of a lead the caller cannot see, a deleted lead's or another business's is not found
 * (P9, P11).
 *
 * <p>Lock order (section 6): the lead (a no-key update lock), then an owner's membership (shared), then the task.
 *
 * <p>Refusals: 403 {@code owner_not_allowed} (a staff member naming another owner), {@code not_task_owner}; 404; 409
 * {@code lead_closed} (a lead in Junk, Lost or Cancelled), {@code task_closed}; 422 {@code owner_not_active},
 * {@code owner_cannot_see_lead}. The title is the member's: toString leaves it out, and no log carries it. Since step
 * 3.9c a task with a due time gets an overdue timer when it opens, cancelled when it is completed or cancelled; the engine
 * opens tasks of its own, completed and cancelled here as a member's are (an unowned one by an admin only).
 */
public interface LeadTasks {

    /** A task's longest title, in characters (Unicode code points). */
    int MAX_TITLE = 200;

    /** The cancel reason of a member's cancel. */
    String MEMBER_CANCELLED = "member_cancelled";

    /**
     * Opens a task with this ID on the lead, for the owner (null: the caller), with its {@code task} timeline row. A
     * staff member owns only their own; an admin gives one to the lead's assignee or to any active admin.
     */
    Task open(UUID leadId, String title, Instant dueAt, UUID ownerMembershipId, UUID taskId);

    /** Marks the open task done: its owner's or an admin's. */
    Task complete(UUID taskId);

    /** Cancels the open task as {@value #MEMBER_CANCELLED}: its owner's or an admin's. */
    Task cancel(UUID taskId);

    /** The task as the caller sees it: empty for one they cannot see, or one of a deleted lead. */
    Optional<Task> task(UUID taskId);

    /** The lead's open tasks by due time (none last), then creation time and ID; none for a lead not visible. */
    List<Task> openOf(UUID leadId);

    /**
     * A task. status is {@code open}, {@code done} (completedAt set) or {@code cancelled} (cancelReason set);
     * createdByMembershipId is null only for one the system opened (step 3.9c), and ownerMembershipId only for such a
     * task on a lead with no assignee (unowned: the admins' alone, which staff never see).
     */
    record Task(
            UUID id,
            UUID leadId,
            String title,
            UUID ownerMembershipId,
            Instant dueAt,
            String status,
            Instant completedAt,
            String cancelReason,
            UUID createdByMembershipId,
            Instant createdAt) {

        public Task {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(createdAt, "createdAt");
        }

        @Override
        public String toString() {
            return "Task[id=" + id + ", leadId=" + leadId + ", status=" + status + "]";
        }
    }
}
