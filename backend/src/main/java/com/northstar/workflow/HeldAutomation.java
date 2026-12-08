package com.northstar.workflow;

/**
 * What the business's paused automation holds (step 3.8c, workflow-spec.md sections 8, 10 and 13), or the platform's
 * (step 3.8d), and its release.
 * While {@link com.northstar.tenancy.AutomationSwitch#held} says so, the action executor holds an automated action that
 * messages a client at its claim (paused as blocked {@value #AUTOMATION_HELD}), and a timer's job holds a timer that
 * messages the client when it falls due (left scheduled). Every method runs inside the caller's transaction (none is
 * opened here), in the current tenant.
 */
public interface HeldAutomation {

    /** The code of an action held by the business's paused automation (actions.last_error_code, class blocked). */
    String AUTOMATION_HELD = "automation_held";

    /** How many of the business's actions are held now. Admins, staff and the system actor. */
    int heldSends();

    /**
     * Releases what was held, unless the business is still paused (then nothing): each held action is pending again at
     * the later of the time it was due and now, and queued once its transaction commits (P1: one already released is
     * not found again); one another transaction has locked is skipped, for the action sweep. Each timer that messages the
     * client and is past its fire time is queued to fire, which checks its quiet hours then. An admin (a resume, in the
     * transaction that clears the switch) or the system actor (the action sweep). Returns what it released.
     */
    Released release();

    /** What a release found: the actions it released and the timers it queued. */
    record Released(int actions, int timers) {}
}
