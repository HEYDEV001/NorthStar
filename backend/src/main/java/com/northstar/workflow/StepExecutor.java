package com.northstar.workflow;

/**
 * Does one step type's work (step 3.5a, workflow-spec.md section 5): the port through which a step produces its actions.
 * Each step type has at most one executor, in the module that owns what it needs (quotes and payments in commercial,
 * slots and staff in scheduling, the AI in ai; {@code close}, which only sends the step's own message, in workflow,
 * step 3.5c), built in the step that builds that (backend-roadmap.md, step 3.5c); a type with none is skipped as
 * {@code not_built}.
 *
 * <p>The engine calls {@link #start} once per step of a lead's stage entry, inside its transaction for the lead, as the
 * system actor in the lead's tenant, after it has locked the lead's contact and conversation. The executor creates the
 * step's actions through {@link StepRun#actions()} and has no other side effect: every external call is an action the
 * worker runs later. The step finishes once all of them succeed (at once if it creates none) and stops if one fails for
 * good or is cancelled.
 */
public interface StepExecutor {

    /** The step type it runs (workflow-spec.md section 5), for example {@code quote}. */
    String stepType();

    /** Starts one step of a lead's stage entry by creating its actions. */
    void start(StepRun run);
}
