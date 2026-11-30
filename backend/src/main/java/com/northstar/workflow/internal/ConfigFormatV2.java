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

    /** The events an exit may wait for: format v1's and a lead entered by hand. */
    static final Set<String> EVENTS = withLeadCreated();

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
            Map.of("timer", Set.of("follow_up")),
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

    private static Set<String> withLeadCreated() {
        Set<String> events = new HashSet<>(ConfigFormatV1.EVENTS);
        events.add(LEAD_CREATED);
        return Set.copyOf(events);
    }
}
