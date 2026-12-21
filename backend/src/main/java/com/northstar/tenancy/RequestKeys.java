package com.northstar.tenancy;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A request's {@code Idempotency-Key} (step 2.10, P21; data-model.md section 3, {@code request_keys}): the same request
 * sent twice (a double click, two tabs, a retry) creates its record once. A key belongs to the member who sent it and
 * to one operation, so two members, or two operations, never share one.
 *
 * <p>The caller claims the key first, in the transaction that creates the record, naming the record's ID in advance.
 * A second request with the same key waits until the first commits or rolls back, then finds it: the same request
 * (same hash) is a {@link Repeat}, another one is {@link Reused}. If the first rolled back, its key was never used, and
 * the second claims it.
 *
 * <p>Runs only inside the caller's transaction, as an admin or a staff member with an active membership. The key and
 * the hash are never logged.
 */
public interface RequestKeys {

    /** The longest key, in characters. */
    int MAX_KEY_LENGTH = 100;

    /** A key: 1 to {@value #MAX_KEY_LENGTH} letters, digits, '_', '.', ':' or '-' (e.g. a UUID). */
    Pattern KEY = Pattern.compile("[A-Za-z0-9_.:-]{1," + MAX_KEY_LENGTH + "}");

    /** Manual lead entry (step 2.10): the record is the lead. */
    String LEAD_CREATE = "lead.create";

    /** Creating the business's workflow (step 3.1b): the record is the workflow. */
    String WORKFLOW_CREATE = "workflow.create";

    /** Saving a workflow's draft (step 3.1b): the record is the workflow the draft was saved on. */
    String WORKFLOW_DRAFT_SAVE = "workflow.draft_save";

    /** Publishing a workflow's draft (step 3.1b): the record is the version it made. */
    String WORKFLOW_PUBLISH = "workflow.publish";

    /** Moving a lead to another stage (step 3.3b): the record is the move's timeline row. */
    String LEAD_MOVE_STAGE = "lead.move_stage";

    /** Approving an action waiting for review (step 3.7b): the record is the action. */
    String ACTION_APPROVE = "action.approve";

    /** Rejecting an action waiting for review (step 3.7b): the record is the action. */
    String ACTION_REJECT = "action.reject";

    /** Editing an action waiting for review (step 3.7c): the record is the action edited. */
    String ACTION_EDIT = "action.edit";

    /** Acknowledging an item that needs attention (step 3.8a): the record is the acknowledgement. */
    String ATTENTION_ACKNOWLEDGE = "attention.acknowledge";

    /** Retrying a stopped step (step 3.8b): the record is the Retry's {@code staff.action} event. */
    String STEP_RETRY = "step.retry";

    /** Skipping a stopped step (step 3.8b): the record is the Skip's {@code staff.action} event. */
    String STEP_SKIP = "step.skip";

    /** Pausing the business's automation (step 3.8c): the record is the business. */
    String AUTOMATION_PAUSE = "automation.pause";

    /** Resuming the business's automation (step 3.8c): the record is the business. */
    String AUTOMATION_RESUME = "automation.resume";

    /** An admin reassigning a lead (step 3.9a): the record is the reassignment's timeline row. */
    String LEAD_REASSIGN = "lead.reassign";

    /** An admin deleting a lead (step 3.9a): the record is the lead. */
    String LEAD_DELETE = "lead.delete";

    /** A member writing a note on a lead (step 3.9b): the record is the note. */
    String NOTE_CREATE = "note.create";

    /** A member deleting a note (step 3.9b): the record is the note. */
    String NOTE_DELETE = "note.delete";

    /** A member opening a task on a lead (step 3.9b): the record is the task. */
    String TASK_CREATE = "task.create";

    /** A member completing a task (step 3.9b): the record is the task. */
    String TASK_COMPLETE = "task.complete";

    /** A member cancelling a task (step 3.9b): the record is the task. */
    String TASK_CANCEL = "task.cancel";

    /**
     * An admin migrating leads to the workflow's current version (step 3.11): the record is the migration's stored
     * answer, claimed with it once every lead is done ({@link #find} first).
     */
    String WORKFLOW_MIGRATE = "workflow.migrate";

    /** An admin re-publishing an older version as the newest (step 3.11): the record is the version it made. */
    String WORKFLOW_REPUBLISH = "workflow.republish";

    /** An admin adding an entry to the business's FAQ (step 4.3a): the record is the entry. */
    String FAQ_CREATE = "faq.create";

    /** An admin editing, deactivating or reactivating an FAQ entry (step 4.3a): the record is the entry. */
    String FAQ_UPDATE = "faq.update";

    /** An admin setting whether the business replies in the client's language (step 4.5c): the record is the business. */
    String BUSINESS_REPLY_LANGUAGE = "business.reply_language";

    /** An admin setting the business's working hours (step 6.1b): the record is the business. */
    String BUSINESS_WORKING_HOURS = "business.working_hours";

    /** An admin setting a member's skills (step 6.1b): the record is the membership. */
    String MEMBER_SKILLS_SET = "member.skills_set";

    /** An admin marking a member on leave (step 6.1b): the record is the leave. */
    String LEAVE_CREATE = "leave.create";

    /** An admin cancelling a leave (step 6.1b): the record is the leave. */
    String LEAVE_CANCEL = "leave.cancel";

    /**
     * Claims the caller's key for this operation, with the request's hash (SHA-256, lowercase hex, of the request as
     * the caller normalises it) and the ID the record will have. Returns {@link Claimed} with that ID when the key is
     * new, {@link Repeat} with the first request's record when the same request came before, or {@link Reused} when the
     * key came with another request.
     */
    Claim claim(String operation, String key, String requestHash, UUID newTargetId);

    /**
     * Looks the caller's key up without claiming it (step 3.11, a migration, which claims it only with its final
     * answer): {@link Repeat} with the first request's record when the same request came before, {@link Reused} when the
     * key came with another request, empty when the key is new.
     */
    Optional<Claim> find(String operation, String key, String requestHash);

    /** What claiming a key found. */
    sealed interface Claim {}

    /** The key is new: create the record with this ID, in this transaction. */
    record Claimed(UUID targetId) implements Claim {
        public Claimed {
            Objects.requireNonNull(targetId, "targetId");
        }
    }

    /** The same request was made before with this key: answer with its record. */
    record Repeat(UUID targetId) implements Claim {
        public Repeat {
            Objects.requireNonNull(targetId, "targetId");
        }
    }

    /** The key was used for another request. */
    record Reused() implements Claim {}
}
