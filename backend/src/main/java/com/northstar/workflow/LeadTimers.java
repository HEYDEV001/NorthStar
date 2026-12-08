package com.northstar.workflow;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A lead's timers still to fire, as the lead's page shows them (step 3.9a, workflow-spec.md section 3). Runs inside the
 * caller's transaction, as an admin or a staff member, with RLS: a staff member sees only their own leads' timers.
 */
public interface LeadTimers {

    /** The lead's scheduled timers, by fire time, then ID; empty for a lead the caller cannot see. */
    List<OpenTimer> open(UUID leadId);

    /**
     * A scheduled timer: its type, attempt, when it is due, when it will fire (later than due in quiet hours), and since
     * when the business's paused automation has held it (null unless held, step 3.8c).
     */
    record OpenTimer(UUID id, String type, int attempt, Instant dueAt, Instant fireAt, Instant heldSince) {

        public OpenTimer {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(dueAt, "dueAt");
            Objects.requireNonNull(fireAt, "fireAt");
        }
    }
}
