package com.northstar.workflow;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A lead's state as the AI's checks read it (step 4.2, workflow-spec.md section 11): where it is, whether the engine can
 * run its version, and its contact and conversation. Runs only inside the caller's transaction, as the system actor, in
 * the lead's tenant. A plain read that takes no lock: the AI's answer is checked again inside the engine's transaction,
 * after its locks.
 */
public interface LeadStates {

    /**
     * The lead, or empty for none in the current business or a deleted one.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Optional<LeadState> read(UUID leadId);

    /**
     * A lead: its contact, its conversation (null for a lead entered by hand that the client has not written to yet),
     * its stage and stage entry (null for a lead that entered its stage before step 3.5a), whether it is closed, and
     * whether the engine can run its workflow version (W36: a lead keeps its own).
     */
    record LeadState(
            UUID leadId,
            UUID contactId,
            UUID conversationId,
            String stage,
            UUID stageEntryId,
            boolean closed,
            boolean versionSupported) {

        public LeadState {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(contactId, "contactId");
            Objects.requireNonNull(stage, "stage");
        }
    }
}
