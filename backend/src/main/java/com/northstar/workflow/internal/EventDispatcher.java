package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ContactFacts;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.EngineMoves;
import com.northstar.workflow.EngineMoves.Actor;
import com.northstar.workflow.EngineMoves.Trigger;
import com.northstar.workflow.LeadConversations;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What one engine event does to its lead (steps 3.4a and 3.5a, workflow-spec.md section 6), inside the processor's
 * transaction for it, as the system actor.
 *
 * <p>First the lead's contact (shared) and conversation are locked, before anything can lock the lead: the lock order
 * every path that touches a contact's conversation, lead, actions and messages follows. Global triggers come next,
 * whatever the lead's stage: a take over moves the lead to Needs Human and a hand back returns it; a member's stage move
 * is a move already made; an opt-out never changes stage. A step action's result for an earlier stage entry moves
 * nothing. Every other event follows the stage's exits ({@link EngineMoves#followExit}), unless automation is paused
 * for the lead's conversation, when nothing moves.
 *
 * <p>Then, for the lead as it now is: the side stages' effects of a move ({@link StageEffects}); while automation runs,
 * an exit waiting for an action already succeeded in the current stage entry (so a result that could not move the lead
 * when it came, while it was paused or away in Needs Human, still does); and the stage entry's steps
 * ({@link StepRunner}).
 */
@Component
class EventDispatcher {

    static final String TAKE_OVER = EngineEvents.StaffActionKind.TAKE_OVER.code();
    static final String HAND_BACK = EngineEvents.StaffActionKind.HAND_BACK.code();

    /** At most this many exits followed after an event for actions already succeeded; each starts a new entry. */
    static final int MAX_CATCH_UP = 5;

    private final EngineMoves moves;
    private final EngineEventRows rows;
    private final ContactFacts contacts;
    private final LeadConversations conversations;
    private final WorkflowGraphs graphs;
    private final StageEffects effects;
    private final StepRunner runner;
    private final StepRunRows stepRows;
    private final JsonMapper json;

    EventDispatcher(
            EngineMoves moves,
            EngineEventRows rows,
            ContactFacts contacts,
            LeadConversations conversations,
            WorkflowGraphs graphs,
            StageEffects effects,
            StepRunner runner,
            StepRunRows stepRows,
            JsonMapper json) {
        this.moves = moves;
        this.rows = rows;
        this.contacts = contacts;
        this.conversations = conversations;
        this.graphs = graphs;
        this.effects = effects;
        this.runner = runner;
        this.stepRows = stepRows;
        this.json = json;
    }

    EventOutcome dispatch(UUID leadId, EngineEventRows.Head event) {
        JsonNode payload = json.readTree(event.payloadJson());
        Optional<EngineEventRows.LeadRef> found = rows.lead(leadId);
        if (found.isEmpty()) return EventOutcome.NOT_FOUND;
        conversations.lock(found.get().contactId(), found.get().conversationId());
        // Read again under the locks: the inbound job links a manual lead's conversation under its contact's lock.
        EngineEventRows.LeadRef before = rows.lead(leadId).orElse(null);
        if (before == null) return EventOutcome.NOT_FOUND;
        if (before.conversationId() != null
                && !before.conversationId().equals(found.get().conversationId())) {
            conversations.lock(before.contactId(), before.conversationId());
        }
        EventOutcome outcome = route(leadId, event, payload, before);
        afterEvent(leadId, event, payload, outcome, before);
        return outcome;
    }

    private EventOutcome route(
            UUID leadId, EngineEventRows.Head event, JsonNode payload, EngineEventRows.LeadRef before) {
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
            case EngineEventsService.ACTION_SUCCEEDED, EngineEventsService.ACTION_FAILED -> {
                // A late result never moves a lead that has moved on (section 6).
                String entry = text(payload, "stage_entry_id");
                if (before.stageEntryId() == null
                        || !before.stageEntryId().toString().equals(entry)) {
                    return EventOutcome.STALE_ENTRY;
                }
            }
            default -> {}
        }
        if (paused(before)) return EventOutcome.AUTOMATION_PAUSED;
        return EventOutcome.of(moves.followExit(leadId, trigger));
    }

    private void afterEvent(
            UUID leadId,
            EngineEventRows.Head event,
            JsonNode payload,
            EventOutcome outcome,
            EngineEventRows.LeadRef before) {
        if (outcome == EventOutcome.NOT_FOUND || outcome == EventOutcome.VERSION_UNSUPPORTED) return;
        EngineEventRows.LeadRef now = rows.lead(leadId).orElse(null);
        if (now == null) return;
        if (outcome == EventOutcome.MOVED) {
            effects.afterMove(leadId, before.stage(), now.stage(), now);
        } else if (outcome == EventOutcome.MEMBER_MOVE) {
            String to = text(payload, "to");
            if (to != null) effects.afterMove(leadId, text(payload, "from"), to, now);
        }
        Optional<WorkflowGraph> graph =
                graphs.forLead(TenantScope.require().tenantId(), now.workflowVersionId(), leadId);
        if (graph.isEmpty()) return;
        // This event's own action has just been tried against the exits; any other event looks for earlier ones.
        boolean ownActionTried = EngineEventsService.ACTION_SUCCEEDED.equals(event.type())
                && outcome != EventOutcome.STALE_ENTRY
                && outcome != EventOutcome.AUTOMATION_PAUSED;
        for (int round = 0; round < MAX_CATCH_UP && !ownActionTried; round++) {
            if (paused(now)) return;
            if (catchUp(leadId, now, graph.get()) != EngineMoves.Result.MOVED) break;
            EngineEventRows.LeadRef next = rows.lead(leadId).orElse(null);
            if (next == null) return;
            effects.afterMove(leadId, now.stage(), next.stage(), next);
            now = next;
        }
        if (paused(now)) return;
        runner.drive(leadId, now, graph.get());
    }

    /**
     * Follows an exit of the lead's stage that waits for an action already succeeded in its current stage entry, with
     * that action's {@code action.succeeded} as the trigger: the first such exit in list order whose {@code if} is true.
     * Null when none waits for one that has succeeded.
     */
    private EngineMoves.Result catchUp(UUID leadId, EngineEventRows.LeadRef lead, WorkflowGraph graph) {
        if (lead.stageEntryId() == null) return null;
        List<WorkflowGraph.Exit> waiting = graph.exits(lead.stage()).stream()
                .filter(exit -> EngineEventsService.ACTION_SUCCEEDED.equals(exit.on()) && exit.action() != null)
                .toList();
        if (waiting.isEmpty()) return null;
        List<StepRunRows.SucceededAction> succeeded = stepRows.succeeded(lead.stageEntryId());
        List<String> tried = new ArrayList<>();
        for (WorkflowGraph.Exit exit : waiting) {
            if (tried.contains(exit.action())) continue;
            tried.add(exit.action());
            Optional<StepRunRows.SucceededAction> done = succeeded.stream()
                    .filter(action -> action.action().equals(exit.action()))
                    .findFirst();
            if (done.isEmpty()) continue;
            UUID eventId = stepRows.event(EngineEventsService.ACTION_SUCCEEDED + ":"
                            + done.get().actionId())
                    .orElse(null);
            EngineMoves.Result result = moves.followExit(
                    leadId,
                    new Trigger(
                            EngineEventsService.ACTION_SUCCEEDED,
                            eventId,
                            Actor.SYSTEM,
                            null,
                            Map.of(EngineMovesService.ACTION, exit.action())));
            if (result != EngineMoves.Result.CONDITION_FALSE) return result;
        }
        return null;
    }

    private boolean paused(EngineEventRows.LeadRef lead) {
        // A lead with no conversation (entered by hand, before the client writes) is never paused.
        return lead.conversationId() != null && contacts.automationPaused(lead.conversationId());
    }

    /**
     * The trigger the timeline row names: the event's type and row, and who caused it. The client for a message, a tap
     * or an opt-out; the member for a staff action or a lead they entered (the payload's membership); the AI for its
     * events; the system for the rest. It carries the event's fields that exits' conditions read (format v2, step 3.4c)
     * and, on action.succeeded, the action's name, which an exit's {@code action} waits for (step 3.5a).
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
     * member of the same name, and a step action's name on action.succeeded: a member that is absent, or whose value is
     * not a fixed code, leaves its field missing.
     */
    private static Map<String, String> eventFields(String type, JsonNode payload) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String name : ConfigFormatV2.eventFields(type)) {
            String value = text(payload, name);
            if (value != null && Trigger.FIELD_VALUE.matcher(value).matches()) fields.put(name, value);
        }
        if (EngineEventsService.ACTION_SUCCEEDED.equals(type)) {
            String action = text(payload, EngineMovesService.ACTION);
            if (action != null && Trigger.FIELD_VALUE.matcher(action).matches()) {
                fields.put(EngineMovesService.ACTION, action);
            }
        }
        return fields;
    }

    private static String text(JsonNode payload, String member) {
        JsonNode value = Objects.requireNonNull(payload, "payload").get(member);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
