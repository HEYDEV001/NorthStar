package com.northstar.workflow.internal;

import com.northstar.workflow.ContactFacts;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.EngineMoves;
import com.northstar.workflow.EngineMoves.Actor;
import com.northstar.workflow.EngineMoves.Trigger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What one engine event does to its lead (step 3.4a, workflow-spec.md section 6), inside the processor's transaction for
 * it, as the system actor. Global triggers come first, whatever the lead's stage: a take over moves the lead to Needs
 * Human and a hand back returns it; a member's stage move is a move already made; an opt-out never changes stage. Every
 * other event follows the stage's exits ({@link EngineMoves#followExit}), unless automation is paused for the lead's
 * conversation (taken over), when nothing moves. Entry actions of a new stage are step 3.5's.
 */
@Component
class EventDispatcher {

    static final String TAKE_OVER = EngineEvents.StaffActionKind.TAKE_OVER.code();
    static final String HAND_BACK = EngineEvents.StaffActionKind.HAND_BACK.code();

    private final EngineMoves moves;
    private final EngineEventRows rows;
    private final ContactFacts contacts;
    private final JsonMapper json;

    EventDispatcher(EngineMoves moves, EngineEventRows rows, ContactFacts contacts, JsonMapper json) {
        this.moves = moves;
        this.rows = rows;
        this.contacts = contacts;
        this.json = json;
    }

    EventOutcome dispatch(UUID leadId, EngineEventRows.Head event) {
        JsonNode payload = json.readTree(event.payloadJson());
        Trigger trigger = trigger(event, payload);
        switch (event.type()) {
            case EngineEventsService.OPTOUT_RECEIVED -> {
                // An opt-out never changes stage (section 3); it already blocks every send to the contact (step 2.5).
                return EventOutcome.OPTED_OUT;
            }
            case EngineEventsService.STAFF_ACTION -> {
                String action = text(payload, "action");
                if (EngineEventsService.MOVE_STAGE.equals(action)) return EventOutcome.MEMBER_MOVE;
                if (TAKE_OVER.equals(action)) {
                    return EventOutcome.of(
                            moves.toNeedsHuman(leadId, trigger, EngineEvents.StaffActionKind.TAKE_OVER.reason()));
                }
                if (HAND_BACK.equals(action)) return EventOutcome.of(moves.handBack(leadId, trigger));
            }
            default -> {}
        }
        Optional<EngineEventRows.LeadConversation> conversation = rows.conversation(leadId);
        if (conversation.isEmpty()) return EventOutcome.NOT_FOUND;
        UUID conversationId = conversation.get().conversationId();
        if (conversationId != null && contacts.automationPaused(conversationId)) return EventOutcome.AUTOMATION_PAUSED;
        return EventOutcome.of(moves.followExit(leadId, trigger));
    }

    /**
     * The trigger the timeline row names: the event's type and row, and who caused it. The client for a message, a tap
     * or an opt-out; the member for a staff action or a lead they entered (the payload's membership); the AI for its
     * events; the system for the rest. It carries the event's fields that exits' conditions read (format v2, step
     * 3.4c).
     */
    private static Trigger trigger(EngineEventRows.Head event, JsonNode payload) {
        Actor actor = switch (event.type()) {
            case "message.received", "button.clicked", "optout.received" -> Actor.CONTACT;
            case "staff.action", "lead.created" -> Actor.STAFF;
            case "ai.fields_extracted", "ai.escalation" -> Actor.AI;
            default -> Actor.SYSTEM;
        };
        Map<String, String> fields = eventFields(event.type(), payload);
        if (actor != Actor.STAFF) return new Trigger(event.type(), event.id(), actor, null, fields);
        String membership = text(payload, "membership_id");
        if (membership == null) throw new IllegalStateException("A member's event names its membership");
        return new Trigger(event.type(), event.id(), Actor.STAFF, UUID.fromString(membership), fields);
    }

    /**
     * The fields this event type carries for exits' conditions (workflow-spec.md section 6), each from the payload
     * member of the same name: a member that is absent, or whose value is not a fixed code, leaves its field missing.
     */
    private static Map<String, String> eventFields(String type, JsonNode payload) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String name : ConfigFormatV2.eventFields(type)) {
            String value = text(payload, name);
            if (value != null && Trigger.FIELD_VALUE.matcher(value).matches()) fields.put(name, value);
        }
        return fields;
    }

    private static String text(JsonNode payload, String member) {
        JsonNode value = payload.get(member);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
