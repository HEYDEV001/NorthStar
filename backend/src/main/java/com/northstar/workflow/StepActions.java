package com.northstar.workflow;

import java.time.Duration;
import java.util.Optional;

/**
 * Creates a step's actions (step 3.5a, workflow-spec.md section 5), for its {@link StepExecutor}. Each action carries
 * the lead, the stage entry and the step's index, and the idempotency key {@code step:<stage entry>:<step index>:<name>},
 * so creating it again returns the first (P1). Each waits for review when its name's row of workflow-spec.md section 9
 * says so in the business's mode ({@link ApprovalRules}, step 3.7a), which is its mode.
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
    default ActionView create(String name, String type, String payloadJson, boolean toContact) {
        return create(name, type, payloadJson, toContact, ActionApproval.NONE);
    }

    /**
     * {@link #create(String, String, String, boolean)}, waiting for at least this approval (step 3.7a): an executor may
     * ask for more than its action name's row of section 9 (a quote above its discount limit asks for an admin, step
     * 5.3), never less, so the stricter of the two applies.
     */
    ActionView create(String name, String type, String payloadJson, boolean toContact, ActionApproval atLeast);

    /**
     * Queues the step's own {@code message} (step 3.5b, workflow-spec.md section 5) to the lead's client under this
     * action name: one WhatsApp send for the lead, text or template chosen by the window now, with the step's key, so
     * queueing it again returns the first. The step's words are only ever its config's. Empty when nothing could be
     * queued (no conversation, no message, its template unknown, values that do not fit): the step then stops with that
     * reason once the executor returns, and nothing is sent.
     *
     * @throws IllegalArgumentException if the name is not one of the step type's action names
     */
    Optional<ActionView> send(String name);

    /**
     * Queues the step's own {@code message} under this action name once a delay is over (step 3.6c, workflow-spec.md
     * sections 5 and 8): schedules a timer of the step's type for the step, keyed as the step's send, due {@code delay}
     * after the step started (the received time of the event the engine was processing) and moved past the business's
     * quiet hours. When it fires the engine queues the message as {@link #send} would, choosing by the window then, and
     * the step waits for the timer and then for its send; it stops as {@code timer_cancelled} if the timer is cancelled.
     * A step with no message schedules nothing and stops as {@code message_missing} once the executor returns. Calling
     * it again schedules nothing more (P1).
     *
     * @throws IllegalArgumentException if the name is not one of the step type's action names, the step type has no
     *     timer, or the delay is negative
     */
    void sendAfter(String name, Duration delay);

    /**
     * Opens one of a {@code job} step's tasks on the lead (step 3.9c, workflow-spec.md sections 3 and 5), in the engine's
     * transaction, as the system actor: the business's title from the lead's version, due {@code dueAfter} after the
     * step started (null: no due time) and escalated {@code overdueAfter} after that. The lead's assignee owns it, or no
     * one on a lead with none. It is keyed {@code step:<stage entry>:<step index>:task:<n>}, n its place in the step's
     * list, so opening it again opens nothing (P1). It is not an action: the step waits for nothing.
     *
     * @throws IllegalArgumentException if the step type opens no tasks, n is negative, or a duration is negative
     */
    void openTask(int n, String title, Duration dueAfter, Duration overdueAfter);
}
