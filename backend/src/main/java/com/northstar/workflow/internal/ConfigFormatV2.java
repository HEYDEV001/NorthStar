package com.northstar.workflow.internal;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What format v2 of a workflow config changes from format v1 (workflow-spec.md sections 5, 6, 7 and 15; step 3.4c,
 * decided 29 Nov 2026): a stage's steps as an ordered list, exits on {@code lead.created}, and conditions that also read
 * the amount due and, in an exit, the fields of its own event. Everything else is {@link ConfigFormatV1}'s, which
 * {@link ConfigValidator} applies to both. Nothing here is a business's setting.
 */
final class ConfigFormatV2 {

    static final int SCHEMA_VERSION = 2;

    /** The most steps a stage may hold (section 15). */
    static final int MAX_STEPS = 10;

    static final String LEAD_CREATED = "lead.created";

    /** A step's action succeeded (step 3.5a): an exit waits for one by its name, with {@code action}. */
    static final String ACTION_SUCCEEDED = "action.succeeded";

    /** A step's action failed for good (step 3.5a): recorded and processed, but no exit waits for it. */
    static final String ACTION_FAILED = "action.failed";

    /** The events an exit may wait for: format v1's, a lead entered by hand, and a step's action succeeding. */
    static final Set<String> EVENTS = withV2Events();

    /**
     * Each step type's action names (workflow-spec.md section 5, step 3.5a): what its executor names the actions it
     * creates, and what an exit's {@code action} may wait for. Empty for a type that creates none of its own.
     */
    static final Map<String, Set<String>> STEP_ACTIONS = Map.ofEntries(
            Map.entry("qualify", Set.of()),
            Map.entry("score", Set.of("score_lead", "send_lead_event")),
            Map.entry("call", Set.of("book_call")),
            Map.entry("site_visit", Set.of("book_visit")),
            Map.entry("quote", Set.of("send_quote")),
            Map.entry("payment", Set.of("send_payment_link")),
            Map.entry("invoice", Set.of("send_invoice")),
            Map.entry("schedule", Set.of("hold_slot", "create_events")),
            Map.entry("assign", Set.of("assign_staff")),
            // The job step's tasks are rows the engine writes, not actions (step 3.9c).
            Map.entry("job", Set.of()),
            Map.entry("batch_assign", Set.of()),
            Map.entry("delivery", Set.of("send_delivery")),
            Map.entry("review_request", Set.of("send_review_request")),
            Map.entry("close", Set.of("send_thank_you", "send_purchase_event")));

    /**
     * A step's message to the client (step 3.5b, workflow-spec.md sections 5 and 15): a parameter of the step types
     * whose whole message is the business's own words, the thank-you and the review request.
     */
    static final String MESSAGE = "message";

    static final Set<String> MESSAGE_STEPS = Set.of("close", "review_request");

    /**
     * The tasks a {@code job} step opens (step 3.9c, workflow-spec.md sections 5 and 15): a list of 1 to
     * {@value #MAX_TASKS}, each {@code {"title", "due_after_hours"}}.
     */
    static final String TASKS = "tasks";

    static final Set<String> TASK_STEPS = Set.of("job");

    static final int MAX_TASKS = 20;

    /** A task's title, as a member's (LeadTasks.MAX_TITLE). */
    static final int MAX_TASK_TITLE = 200;

    static final String TASK_TITLE = "title";

    static final String DUE_AFTER_HOURS = "due_after_hours";

    /** A task's latest due time: a year after its start. */
    static final int MAX_DUE_AFTER_HOURS = 8760;

    /**
     * What follows a follow-up's last attempt (step 3.6b, workflow-spec.md sections 8 and 15): nothing, or a final firing
     * {@code after_last_hours} after its start that moves the lead to Lost or Needs Human, or (step 3.9c) opens the task
     * {@code after_last_task} names.
     */
    static final String AFTER_LAST = "after_last";

    static final String AFTER_LAST_HOURS = "after_last_hours";

    static final String AFTER_LAST_TASK = "after_last_task";

    /** The after_last that opens a task (step 3.9c). */
    static final String TASK = "task";

    static final Set<String> AFTER_LAST_VALUES = Set.of("none", "lost", "needs_human", TASK);

    /** A text message's longest text, Meta's limit (integration-specs.md section 2). */
    static final int MAX_MESSAGE_TEXT = 4096;

    /** message_templates.name and .language: 1–512 and 1–16 characters. */
    static final int MAX_TEMPLATE_NAME = 512;

    static final int MAX_TEMPLATE_LANGUAGE = 16;

    /** The most values a step's template takes: a staff reply's limit (step 2.9b). */
    static final int MAX_TEMPLATE_VALUES = 100;

    /** The lead's amount due in paise (section 7): read through the AmountDue port, never from the lead row. */
    static final String AMOUNT_DUE = "amount_due";

    /** How a condition names a field of the event an exit is on: event.<field>. */
    static final String EVENT = "event.";

    /**
     * The fields each event carries for exits' conditions, and each field's values (fixed codes; section 6's event
     * fields). The engine reads each from the event's payload member of the same name. take_over, hand_back and
     * move_stage are global triggers that never reach an exit, and a message with lead none has no lead.
     */
    static final Map<String, Map<String, Set<String>>> EVENT_FIELDS = Map.of(
            "button.clicked",
            Map.of("button", Set.of("accept", "request_changes", "confirm", "reschedule")),
            "staff.action",
            Map.of("action", Set.of("approve", "reject", "mark_started", "mark_done", "reassign", "cancel")),
            "timer.fired",
            Map.of("timer", Set.of("follow_up", "review_request")),
            "message.received",
            Map.of(
                    "message_type",
                    Set.of("text", "interactive", "image", "document", "audio", "location", "unsupported"),
                    "lead",
                    Set.of("opened", "joined")));

    private ConfigFormatV2() {}

    /** The names of the fields this event carries (none for most events). */
    static Set<String> eventFields(String event) {
        return EVENT_FIELDS.getOrDefault(event, Map.of()).keySet();
    }

    /**
     * The values a condition in an exit on {@code exitEvent} may compare {@code field} with, when the field is
     * {@code event.<name>} and the event carries it; null otherwise (null {@code exitEvent}: not in an exit).
     */
    static Set<String> eventFieldValues(String exitEvent, String field) {
        if (exitEvent == null || field == null || !field.startsWith(EVENT)) return null;
        return EVENT_FIELDS.getOrDefault(exitEvent, Map.of()).get(field.substring(EVENT.length()));
    }

    private static Set<String> withV2Events() {
        Set<String> events = new HashSet<>(ConfigFormatV1.EVENTS);
        events.add(LEAD_CREATED);
        events.add(ACTION_SUCCEEDED);
        return Set.copyOf(events);
    }
}
