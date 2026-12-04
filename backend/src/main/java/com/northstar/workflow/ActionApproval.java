package com.northstar.workflow;

/**
 * Whether an action waits for review, and who may approve it (step 3.7a, workflow-spec.md section 9), stored as
 * actions.approval: {@link #STAFF} an admin or the staff member its lead is assigned to, {@link #ADMIN} admins only,
 * {@link #NONE} it never waits. Ordered from least to most: {@link #atLeast} keeps the stricter of two.
 */
public enum ActionApproval {
    NONE(null),
    STAFF("staff"),
    ADMIN("admin");

    private final String databaseValue;

    ActionApproval(String databaseValue) {
        this.databaseValue = databaseValue;
    }

    /** The stored value: null for {@link #NONE}. */
    public String databaseValue() {
        return databaseValue;
    }

    /** Whether an action with this approval is created waiting for review. */
    public boolean needsReview() {
        return this != NONE;
    }

    /** The stricter of this and {@code other}: an action can be asked to wait for more, never less. */
    public ActionApproval atLeast(ActionApproval other) {
        return other != null && other.ordinal() > ordinal() ? other : this;
    }
}
