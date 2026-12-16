package com.northstar.workflow.internal;

import com.northstar.workflow.ActionView;
import com.northstar.workflow.FailureClass;
import com.northstar.workflow.HeldAutomation;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.TenantId;
import org.hibernate.type.SqlTypes;

/**
 * One action (northstar.actions, data-model.md section 6). Rows are inserted by {@link ActionRepository#insertIfAbsent}
 * so a repeated idempotency key creates nothing; afterwards only the lifecycle columns change, matching the column
 * grants, and rows are never deleted.
 */
@Entity
@Table(schema = "northstar", name = "actions")
@DynamicUpdate
public class Action {

    static final String PENDING = "pending";
    static final String PROCESSING = "processing";
    static final String SUCCEEDED = "succeeded";
    static final String FAILED = "failed";
    static final String NEEDS_REVIEW = "needs_review";
    static final String PAUSED = "paused";
    static final String CANCELLED = "cancelled";
    static final String SKIPPED = "skipped";

    /** The code a skipped action closes with (step 3.8b): a member skipped its step. */
    static final String STEP_SKIPPED = "step_skipped";

    /** Why an action is paused while the business's automation is paused (step 3.8c). */
    static final String AUTOMATION_HELD = HeldAutomation.AUTOMATION_HELD;

    /** The decisions on an action that waited for review (step 3.7b). */
    static final String APPROVED = "approved";

    static final String REJECTED = "rejected";

    static final String EDITED = "edited";

    /** The cancel reason of a rejected action (step 3.7b). */
    static final String REVIEW_REJECTED = "review_rejected";

    /** The cancel reason of an edited action (step 3.7c), which a new send replaces. */
    static final String REVIEW_EDITED = "review_edited";

    @Id
    @Column(updatable = false)
    private UUID id;

    @TenantId
    @Column(nullable = false, updatable = false)
    private UUID tenantId;

    @Column(updatable = false)
    private UUID leadId;

    @Column(nullable = false, updatable = false)
    private String type;

    @Column(nullable = false)
    private String status;

    @Column(nullable = false, updatable = false)
    private String idempotencyKey;

    @Column(nullable = false, updatable = false)
    private String mode;

    /** Who may approve it, when it waits for review (step 3.7a): 'staff' or 'admin'; null when it never waits. */
    @Column(updatable = false)
    private String approval;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false)
    private String payload;

    @JdbcTypeCode(SqlTypes.JSON)
    private String result;

    @Column(nullable = false)
    private int attempts;

    private Instant nextAttemptAt;
    private Instant leaseExpiresAt;
    private Instant lastAttemptAt;
    private String lastErrorClass;
    private String lastErrorCode;
    private UUID approverMembershipId;
    private Instant approvedAt;

    /** The decision on it (step 3.7b): 'approved' or 'rejected' ('edited' from step 3.7c); null until decided. */
    @Column(insertable = false)
    private String reviewDecision;

    @Column(updatable = false)
    private UUID stageEntryId;

    // Which step of the stage entry created it (step 3.5a); both null for an action no step created.
    @Column(updatable = false)
    private Short stepIndex;

    @Column(updatable = false)
    private String stepAction;

    /** The contact the action sends something to (step 2.5); null for an action that messages nobody outside. */
    @Column(updatable = false)
    private UUID recipientContactId;

    /** A fixed code, set exactly when the action is cancelled (step 2.5). */
    private String cancelReason;

    /** The time it first runs, when it was created to start later (step 4.4b); null for one that runs at once. */
    @Column(updatable = false)
    private Instant startAt;

    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    protected Action() {}

    /** Takes the action for one attempt: processing until the lease runs out. */
    void claim(Instant now, Instant leaseExpiresAt) {
        status = PROCESSING;
        attempts++;
        lastAttemptAt = now;
        nextAttemptAt = null;
        this.leaseExpiresAt = leaseExpiresAt;
    }

    void succeed(String resultJson) {
        status = SUCCEEDED;
        result = resultJson;
        leaseExpiresAt = null;
        nextAttemptAt = null;
        lastErrorClass = null;
        lastErrorCode = null;
    }

    void retryAt(Instant next, String errorClass, String code) {
        status = PENDING;
        nextAttemptAt = next;
        leaseExpiresAt = null;
        lastErrorClass = errorClass;
        lastErrorCode = code;
    }

    void fail(String errorClass, String code) {
        status = FAILED;
        nextAttemptAt = null;
        leaseExpiresAt = null;
        lastErrorClass = errorClass;
        lastErrorCode = code;
    }

    /**
     * An attempt that failed as auth or blocked pauses the action and gives the attempt back: it doesn't count toward
     * the retry budget.
     */
    void pause(FailureClass failureClass, String code) {
        if (failureClass != FailureClass.AUTH && failureClass != FailureClass.BLOCKED) {
            throw new IllegalArgumentException("Only auth and blocked failures pause an action");
        }
        status = PAUSED;
        attempts--;
        nextAttemptAt = null;
        leaseExpiresAt = null;
        lastErrorClass = failureClass.databaseValue();
        lastErrorCode = code;
    }

    /**
     * Blocked while waiting to run (step 2.8c): paused as blocked with this code, keeping its attempts and the time it
     * was due, so unblocking it keeps its schedule.
     */
    void block(String code) {
        status = PAUSED;
        lastErrorClass = FailureClass.BLOCKED.databaseValue();
        lastErrorCode = code;
    }

    /**
     * Held at its claim while the business's automation is paused (step 3.8c): paused as blocked
     * {@value #AUTOMATION_HELD}, keeping its attempts and the time it was due (none for an attempt taken over after its
     * lease ran out, which then resumes at once); released by {@link #unblock}.
     */
    void hold() {
        if (!PENDING.equals(status) && !PROCESSING.equals(status)) {
            throw new IllegalStateException("Only an action being claimed is held");
        }
        status = PAUSED;
        leaseExpiresAt = null;
        lastErrorClass = FailureClass.BLOCKED.databaseValue();
        lastErrorCode = AUTOMATION_HELD;
    }

    /**
     * What it was blocked on is back (step 2.8c): pending again at the later of the time it was due and now (now for
     * one blocked during an attempt, which kept no time). Its error stays as the record of why it waited.
     */
    void unblock(Instant now) {
        status = PENDING;
        nextAttemptAt = nextAttemptAt == null || nextAttemptAt.isBefore(now) ? now : nextAttemptAt;
    }

    /** A member approved it (step 3.7b): pending at once, recording who decided and when. */
    void approve(UUID approverMembershipId, Instant now) {
        decide(APPROVED, approverMembershipId, now);
        status = PENDING;
        nextAttemptAt = now;
    }

    /** A member rejected it (step 3.7b): cancelled as {@value #REVIEW_REJECTED}, recording who decided and when. */
    void reject(UUID approverMembershipId, Instant now) {
        decide(REJECTED, approverMembershipId, now);
        cancel(REVIEW_REJECTED);
    }

    /**
     * A member edited it (step 3.7c): cancelled as {@value #REVIEW_EDITED}, recording who decided and when; a new send
     * replaces it.
     */
    void edit(UUID approverMembershipId, Instant now) {
        decide(EDITED, approverMembershipId, now);
        cancel(REVIEW_EDITED);
    }

    private void decide(String decision, UUID approverMembershipId, Instant now) {
        if (!NEEDS_REVIEW.equals(status))
            throw new IllegalStateException("Only an action waiting for review is decided");
        reviewDecision = decision;
        this.approverMembershipId = Objects.requireNonNull(approverMembershipId, "approverMembershipId");
        approvedAt = Objects.requireNonNull(now, "now");
    }

    void resume(Instant now) {
        status = PENDING;
        nextAttemptAt = now;
    }

    /** It no longer applies (step 2.5: its recipient opted out). It never runs, and nothing changes it afterwards. */
    void cancel(String reason) {
        status = CANCELLED;
        cancelReason = reason;
        nextAttemptAt = null;
        leaseExpiresAt = null;
    }

    /**
     * A member skipped its step (step 3.8b) while it was still open (pending, waiting for review, or paused): it never
     * runs, and nothing changes it afterwards. Its decision fields stay as they were, and it has no cancel reason.
     */
    void skip() {
        if (!PENDING.equals(status) && !NEEDS_REVIEW.equals(status) && !PAUSED.equals(status)) {
            throw new IllegalStateException("Only an open action is skipped");
        }
        status = SKIPPED;
        nextAttemptAt = null;
        leaseExpiresAt = null;
    }

    /**
     * When the action first became runnable: its approval, its start if it was created to start later (step 4.4b), or
     * its creation. The retry window counts from here.
     */
    Instant runnableSince() {
        if (approvedAt != null) return approvedAt;
        return startAt != null ? startAt : createdAt;
    }

    ActionView view() {
        return new ActionView(
                id,
                leadId,
                type,
                status,
                mode,
                approval,
                attempts,
                nextAttemptAt,
                lastAttemptAt,
                lastErrorClass,
                lastErrorCode,
                approverMembershipId,
                approvedAt,
                reviewDecision,
                createdAt,
                recipientContactId,
                cancelReason);
    }

    UUID getId() {
        return id;
    }

    UUID getTenantId() {
        return tenantId;
    }

    String getType() {
        return type;
    }

    String getStatus() {
        return status;
    }

    String getIdempotencyKey() {
        return idempotencyKey;
    }

    String getPayload() {
        return payload;
    }

    int getAttempts() {
        return attempts;
    }

    Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    Instant getLeaseExpiresAt() {
        return leaseExpiresAt;
    }

    UUID getLeadId() {
        return leadId;
    }

    UUID getStageEntryId() {
        return stageEntryId;
    }

    /** The index of the step that created it, or null for an action no step created. */
    Short getStepIndex() {
        return stepIndex;
    }

    String getStepAction() {
        return stepAction;
    }

    String getApproval() {
        return approval;
    }

    String getMode() {
        return mode;
    }

    UUID getRecipientContactId() {
        return recipientContactId;
    }
}
