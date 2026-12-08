package com.northstar.tenancy;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The business's automation switch (step 3.8c, workflow-spec.md section 13; data-model.md section 3): the per-business
 * kill switch. While an admin has paused it, the engine goes on, and what would reach a client automatically is held:
 * the workflow module holds automated sends at their claim and client-facing timers when they fall due, and releases
 * them when it resumes. The platform's switch (step 3.8d), which only Northstar flips (northstar.set_platform_automation,
 * never through the app), holds every business the same way; this interface reads it and never writes it. Every method
 * runs inside the caller's transaction (none is opened here) and reads or writes the tenant of the caller's scope only.
 */
public interface AutomationSwitch {

    /**
     * Whether the business's automated client-facing work is held now: its own switch or the platform's (step 3.8d) is
     * paused. Read without a lock, by the system actor (a claim, a timer's job, a sweep), an admin or a staff member.
     */
    boolean held();

    /**
     * The switch as it is now: paused or running, and since when and by whom, with whether the platform's is paused.
     * Admins and staff.
     */
    State state();

    /**
     * Pauses the business's automation, as the current admin, locking the business's row: records when and their
     * membership, and the audit entry {@value #PAUSED_AUDIT} (from {@value #RUNNING} to {@value #PAUSED}). A paused
     * business is left as it is, its first pause kept.
     *
     * @throws IllegalStateException for any caller but an admin with an active membership
     */
    Change pause();

    /**
     * Resumes the business's automation, as the current admin, locking the business's row: clears the switch and
     * records the audit entry {@value #RESUMED_AUDIT} (from {@value #PAUSED} to {@value #RUNNING}). A running business is
     * left as it is. Releasing what was held is the caller's, in the same transaction.
     *
     * @throws IllegalStateException for any caller but an admin
     */
    Change resume();

    String RUNNING = "running";
    String PAUSED = "paused";
    String PAUSED_AUDIT = "business.automation_paused";
    String RESUMED_AUDIT = "business.automation_resumed";

    /**
     * The switch: the business's own, paused with its time and member or running with neither, and whether the
     * platform's is paused (step 3.8d), which holds the business whatever its own says.
     */
    record State(boolean paused, Instant pausedAt, UUID pausedByMembershipId, boolean platformPaused) {

        public State {
            if (paused != (pausedAt != null) || paused != (pausedByMembershipId != null)) {
                throw new IllegalArgumentException("A paused switch has its time and member, a running one neither");
            }
        }

        /** Whether the business's automated client-facing work is held: either switch is paused. */
        public boolean held() {
            return paused || platformPaused;
        }
    }

    /** What a pause or resume found and left: the switch after it, and whether this call changed it. */
    record Change(State state, boolean changed) {

        public Change {
            Objects.requireNonNull(state, "state");
        }
    }
}
