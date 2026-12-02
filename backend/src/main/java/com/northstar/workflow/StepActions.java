package com.northstar.workflow;

/**
 * Creates a step's actions (step 3.5a, workflow-spec.md section 5), for its {@link StepExecutor}. Each action carries
 * the lead, the stage entry and the step's index, and the idempotency key {@code step:<stage entry>:<step index>:<name>},
 * so creating it again returns the first (P1). Until step 3.7 a stage with {@code approval} true creates them waiting for
 * review, and the config's {@code approval_mode} is their mode.
 */
public interface StepActions {

    /**
     * Creates one of the step's actions. name is one of its step type's action names (workflow-spec.md section 5), which
     * an exit's {@code action} waits for; type is the action type a handler runs; payloadJson its drafted content, IDs
     * and fixed codes only. toContact is whether it messages the lead's contact, who is then its recipient, so an opt-out
     * cancels it (W32).
     *
     * @throws IllegalArgumentException if the name is not one of the step type's action names
     */
    ActionView create(String name, String type, String payloadJson, boolean toContact);
}
