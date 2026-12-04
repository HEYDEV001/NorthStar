package com.northstar.workflow;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Side effects as actions (workflow-spec.md sections 9 and 10, step 1.10). Every method runs in the caller's tenant
 * scope; another tenant's action is the same as a missing one. An action waiting for review is decided through
 * {@link Approvals} (step 3.7b).
 */
public interface Actions {

    /** The action, created now or already there under the same idempotency key. */
    record Created(ActionView action, boolean created) {}

    /** Creates the action, or returns the existing one with the same idempotency key. A pending one is queued. */
    Created create(NewAction action);

    Optional<ActionView> find(UUID actionId);

    /** Failed actions, most recent first: the Failed Actions screen's list. */
    List<ActionView> failed();

    /**
     * Resumes this type's actions paused on an auth failure, once their integration reconnects (the trigger is step
     * 7.5). Actions paused as blocked (step 2.8c) are left paused: only what they depend on resumes them
     * ({@link DependentActions#unblock}).
     */
    int resumePaused(String type);
}
