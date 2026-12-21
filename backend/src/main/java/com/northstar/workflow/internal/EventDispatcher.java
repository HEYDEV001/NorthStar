package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ContactFacts;
import com.northstar.workflow.ConversationTurns;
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
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What one engine event does to its lead (steps 3.4a and 3.5a, workflow-spec.md section 6), inside the processor's
 * transaction for it, as the system actor.
 *
 * <p>First the lead's contact (shared) and conversation are locked, before anything can lock the lead: the lock order
 * every path that touches a contact's conversation, lead, actions and messages follows. Then (step 3.9c) the lead's row,
 * for every event, so its tasks and timers are always changed under it. Global triggers come next,
 * whatever the lead's stage: a take over moves the lead to Needs Human and a hand back returns it; a member's stage move,
 * or a rejection's move to Needs Human (step 3.7b), is a move already made; a member's Retry or Skip of a stopped step
 * (step 3.8b) is already done and follows no exit; an opt-out never changes stage; the AI's hand-over (step 4.4a) moves
 * the lead to Needs Human. A step action's result, or an AI turn's event, for an earlier stage entry moves nothing. A client's message to a returning contact's lead still in New (step 3.10) moves it on to Qualifying first. Every other event follows the stage's exits ({@link EngineMoves#followExit}), unless automation is paused
 * for the lead's conversation, when nothing moves.
 *
 * <p>Then, for the lead as it now is: for the AI's hand-over, the client's holding message (step 4.7,
 * {@link HoldingMessageSender}), before the side stages' effects of a move ({@link StageEffects}) pause the
 * conversation; after any move, a holding message of a Needs Human entry the lead has left is withdrawn; while
 * automation runs,
 * an exit waiting for an action already succeeded in the current stage entry (so a result that could not move the lead
 * when it came, while it was paused or away in Needs Human, still does); and the stage entry's steps
 * ({@link StepRunner}), with a fired step's timer's send queued first (step 3.6c), and a move to Junk for a filter rule
 * a {@code score} step found true (step 4.6a). Last, for a client's text or button
 * reply in a stage with a {@code qualify} step of its own, the AI's turn for it ({@link ConversationTurns}, step 4.4c),
 * and since step 4.5b for a location pin and the end of a voice note's or image's download.
 */
@Component
class EventDispatcher {

    private static final Logger log = LoggerFactory.getLogger(EventDispatcher.class);

    static final String TAKE_OVER = EngineEvents.StaffActionKind.TAKE_OVER.code();
    static final String HAND_BACK = EngineEvents.StaffActionKind.HAND_BACK.code();

    /**
     * The kinds of client message that start an AI turn when they come (step 4.4c): text and button replies, and since
     * step 4.5b location pins. A voice note and an image start theirs once their download has ended.
     */
    static final Set<String> TURN_MESSAGE_TYPES = Set.of("text", "interactive", "location");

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
    private final StageTimers timers;
    private final TimerRows timerRows;
    private final LeadActionCancellation actionCancellation;
    private final ConversationTurns turns;
    private final HoldingMessageSender holding;
    private final HoldingMessageWithdrawals withdrawals;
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
            StageTimers timers,
            TimerRows timerRows,
            LeadActionCancellation actionCancellation,
            ConversationTurns turns,
            HoldingMessageSender holding,
            HoldingMessageWithdrawals withdrawals,
            JsonMapper json) {
        this.moves = moves;
        this.rows = rows;
        this.contacts = contacts;
        this.conversations = conversations;
        this.graphs = graphs;
        this.effects = effects;
        this.runner = runner;
        this.stepRows = stepRows;
        this.timers = timers;
        this.timerRows = timerRows;
        this.actionCancellation = actionCancellation;
        this.turns = turns;
        this.holding = holding;
        this.withdrawals = withdrawals;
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
        // Then the lead's row, for every event (step 3.9c): a task the engine opens reads its assignee under it, and no
        // path of the engine's locks the lead's tasks or timers before it (section 6).
        before = rows.lockLeadRow(leadId).orElse(null);
        if (before == null) return EventOutcome.NOT_FOUND;
        EventOutcome outcome = route(leadId, event, payload, before);
        afterEvent(leadId, event, payload, outcome, before);
        return outcome;
    }

    private EventOutcome route(
            UUID leadId, EngineEventRows.Head event, JsonNode payload, EngineEventRows.LeadRef before) {
        Trigger trigger = trigger(event, payload);
        TimerRows.Timer fired = null;
        switch (event.type()) {
            case EngineEventsService.OPTOUT_RECEIVED -> {
                // An opt-out never changes stage (section 3); it already blocks every send to the contact (step 2.5).
                return EventOutcome.OPTED_OUT;
            }
            case EngineEventsService.STAFF_ACTION -> {
                String action = text(payload, "action");
                // A member's stage move, or a rejection's move to Needs Human (step 3.7b): already made.
                if (EngineEventsService.MOVE_STAGE.equals(action) || EngineEventsService.REJECT.equals(action)) {
                    return EventOutcome.MEMBER_MOVE;
                }
                // An admin's migration (step 3.11): already made, in the same stage; its entry's steps are already
                // skipped, so only its timers start.
                if (EngineEventsService.MIGRATE.equals(action)) return EventOutcome.MEMBER_MOVE;
                if (TAKE_OVER.equals(action)) {
                    return EventOutcome.of(
                            moves.toNeedsHuman(leadId, trigger, EngineEvents.StaffActionKind.TAKE_OVER.reason()));
                }
                if (HAND_BACK.equals(action)) return EventOutcome.of(moves.handBack(leadId, trigger));
                // A member's Retry or Skip of a stopped step (step 3.8b): already done, it follows no exit.
                if (EngineEventsService.RETRY_STEP.equals(action) || EngineEventsService.SKIP_STEP.equals(action)) {
                    return EventOutcome.MEMBER_STEP;
                }
            }
            case EngineEventsService.ACTION_SUCCEEDED,
                    EngineEventsService.ACTION_FAILED,
                    EngineEventsService.FIELDS_EXTRACTED,
                    EngineEventsService.ESCALATION -> {
                // A late result, an AI turn's (step 4.4a) included, never moves a lead that has moved on (section 6).
                String entry = text(payload, "stage_entry_id");
                if (before.stageEntryId() == null
                        || !before.stageEntryId().toString().equals(entry)) {
                    return EventOutcome.STALE_ENTRY;
                }
            }
            case EngineEventsService.TIMER_FIRED -> {
                // Read, not locked: the timer is locked after the lead, when the engine acts on it (section 8).
                TimerRows.Timer timer = timerRows
                        .find(timerId(payload))
                        .orElseThrow(() -> new IllegalStateException("A fired timer is gone"));
                if (!timer.stageEntryId().equals(before.stageEntryId())) return EventOutcome.STALE_ENTRY;
                if (TimerRows.CANCELLED.equals(timer.status())) return EventOutcome.TIMER_CANCELLED;
                fired = timer;
            }
            default -> {}
        }
        if (paused(before)) return EventOutcome.AUTOMATION_PAUSED;
        if (EngineEventsService.ESCALATION.equals(event.type())) {
            // The AI's hand-over (step 4.4a) goes to a person whatever the stage's exits say: one could not tell its
            // reason from another.
            String reason = text(payload, "reason");
            if (reason == null) throw new IllegalStateException("An ai.escalation event names its reason");
            return EventOutcome.of(moves.toNeedsHuman(leadId, trigger, reason));
        }
        if (EngineEventsService.MESSAGE_RECEIVED.equals(event.type())) {
            // A returning contact's lead moves on from New before New's exits and steps (step 3.10, W2), once.
            EngineMoves.Result returning = returning(leadId, trigger, before);
            if (returning == EngineMoves.Result.MOVED) return EventOutcome.MOVED;
        }
        EngineMoves.Result exit = moves.followExit(leadId, trigger);
        if (fired != null && exit != EngineMoves.Result.MOVED && TimerRows.FIRED.equals(fired.status())) {
            // A follow-up's final firing (step 3.6b) moves the lead when no exit on its event did.
            Optional<WorkflowGraph> graph =
                    graphs.forLead(TenantScope.require().tenantId(), before.workflowVersionId(), leadId);
            // A final firing with after_last task (step 3.9c) moves nothing: StageTimers.fired opens its task.
            if (graph.isPresent()
                    && StageTimers.isFinalFiring(fired, before.stage(), graph.get())
                    && StageTimers.finalFiringMoves(before.stage(), graph.get())) {
                return EventOutcome.of(timers.afterLast(leadId, fired, before, graph.get(), trigger, event.id()));
            }
        }
        return EventOutcome.of(exit);
    }

    /**
     * The returning move (step 3.10, W2, workflow-spec.md section 3), under the locks the event already holds: for a
     * returning contact's lead not entered by hand that has never left New, when its version declares Qualifying. Null
     * when it does not apply, so New's exits decide.
     */
    private EngineMoves.Result returning(UUID leadId, Trigger trigger, EngineEventRows.LeadRef before) {
        if (!ConfigFormatV1.NEW.equals(before.stage()) || before.stageEntryId() == null) return null;
        if (!rows.returningNeverMoved(leadId)) return null;
        Optional<WorkflowGraph> graph =
                graphs.forLead(TenantScope.require().tenantId(), before.workflowVersionId(), leadId);
        if (graph.isEmpty() || !graph.get().declares(StageRules.RETURNING_TO)) return null;
        // The engine's own move, as the system, on the client's message (workflow-spec.md section 3).
        Trigger system = new Trigger(trigger.eventType(), trigger.eventId(), Actor.SYSTEM, null, trigger.eventFields());
        return moves.returning(leadId, system, before.stageEntryId());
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
        cancelTimers(leadId, event, payload, outcome);
        if (outcome == EventOutcome.MOVED) {
            if (EngineEventsService.ESCALATION.equals(event.type()) && ConfigFormatV1.NEEDS_HUMAN.equals(now.stage())) {
                // The AI's hand-over (step 4.7, W8): the client's holding message, queued before Needs Human's effects
                // pause the conversation, as queueing refuses automated sends to a paused one.
                holding.queue(leadId, before.stage(), now);
            }
            effects.afterMove(leadId, before.stage(), now.stage(), now);
            leftEntry(leadId, now);
        } else if (outcome == EventOutcome.MEMBER_MOVE) {
            String to = text(payload, "to");
            if (to != null) effects.afterMove(leadId, text(payload, "from"), to, now);
            leftEntry(leadId, now);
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
            leftEntry(leadId, next);
            now = next;
        }
        if (paused(now)) return;
        if (EngineEventsService.TIMER_FIRED.equals(event.type()) && actsOnTimer(outcome)) {
            UUID timerId = timerId(payload);
            TimerRows.Timer timer =
                    timerRows.find(timerId).orElseThrow(() -> new IllegalStateException("A fired timer is gone"));
            // A step's timer queues its step's send (step 3.6c); a follow-up's does its own work.
            if (timer.isStepTimer()) {
                runner.fired(leadId, timerId, now, graph.get(), event.id());
            } else {
                timers.fired(leadId, timerId, now, graph.get(), event.id());
            }
        }
        Optional<String> junkRule = runner.drive(leadId, now, graph.get(), event.receivedAt());
        if (junkRule.isPresent()) now = toJunk(leadId, event, now, junkRule.get(), graph.get());
        startTimers(leadId, event, before, now, graph.get());
        startTurn(leadId, event, payload, now, graph.get());
    }

    /**
     * A score step's filter rule found true (step 4.6a, workflow-spec.md section 5): the engine's move to Junk for it, as
     * the system, with the event being processed as the trigger, then Junk's effects and anything left of the entry
     * (section 3), and Junk's own steps, if the version gives it any. The lead as it now is.
     */
    private EngineEventRows.LeadRef toJunk(
            UUID leadId, EngineEventRows.Head event, EngineEventRows.LeadRef now, String rule, WorkflowGraph graph) {
        Trigger system = new Trigger(event.type(), event.id(), Actor.SYSTEM, null, Map.of());
        EngineMoves.Result result = moves.toJunkByFilterRule(leadId, rule, system);
        if (result != EngineMoves.Result.MOVED) {
            // A published version cannot get here (a filter rule needs a declared Junk and a score stage).
            log.warn("step.filter_rule_not_applied lead_id={} rule_id={} result={}", leadId, rule, result);
            return now;
        }
        EngineEventRows.LeadRef next = rows.lead(leadId).orElse(null);
        if (next == null) return now;
        effects.afterMove(leadId, now.stage(), next.stage(), next);
        leftEntry(leadId, next);
        // Junk's own steps: a filter rule there finds the lead already in Junk and moves nothing.
        runner.drive(leadId, next, graph, event.receivedAt());
        return next;
    }

    /**
     * The AI's turn for a client's text or button reply (step 4.4c, workflow-spec.md section 6, The AI's turns), once the
     * event has done everything else, when the lead is now in a stage with a {@code qualify} step of its own: so the
     * message that moves a lead into Qualifying gets the first turn. Since step 4.5b also once a voice note's or image's
     * download has ended, for the latest client message. The caller has checked automation runs.
     */
    private void startTurn(
            UUID leadId,
            EngineEventRows.Head event,
            JsonNode payload,
            EngineEventRows.LeadRef now,
            WorkflowGraph graph) {
        boolean mediaEnded = EngineEventsService.MESSAGE_MEDIA.equals(event.type());
        if (!mediaEnded) {
            if (!EngineEventsService.MESSAGE_RECEIVED.equals(event.type())) return;
            String messageType = text(payload, "message_type");
            if (messageType == null || !TURN_MESSAGE_TYPES.contains(messageType)) return;
        }
        if (now.stageEntryId() == null || now.conversationId() == null) return;
        String messageId = text(payload, "message_id");
        if (messageId == null || !now.conversationId().toString().equals(text(payload, "conversation_id"))) return;
        boolean qualifies =
                graph.steps(now.stage()).stream().anyMatch(step -> ConfigFormatV1.QUALIFY.equals(step.type()));
        if (!qualifies) return;
        if (mediaEnded) {
            turns.mediaEnded(new ConversationTurns.MediaEnded(
                    leadId,
                    now.contactId(),
                    now.conversationId(),
                    now.stageEntryId(),
                    now.stage(),
                    UUID.fromString(messageId),
                    rows.handedBackAt(leadId)));
            return;
        }
        turns.clientMessage(new ConversationTurns.ClientMessage(
                leadId,
                now.contactId(),
                now.conversationId(),
                now.stageEntryId(),
                now.stage(),
                UUID.fromString(messageId)));
    }

    /**
     * The timers an event cancels (section 8): an opt-out's and a take over's lead's timers to the client, a client's
     * message the lead's follow-ups, and a fired timer the engine will not act on. A stage change's are cancelled with
     * the move.
     */
    private void cancelTimers(UUID leadId, EngineEventRows.Head event, JsonNode payload, EventOutcome outcome) {
        switch (event.type()) {
            case EngineEventsService.OPTOUT_RECEIVED ->
                timers.cancelClientFacing(leadId, StageTimers.CONTACT_OPTED_OUT);
            case EngineEventsService.STAFF_ACTION -> {
                if (TAKE_OVER.equals(text(payload, "action"))) {
                    timers.cancelClientFacing(leadId, StageTimers.TAKEN_OVER);
                }
            }
            case EngineEventsService.MESSAGE_RECEIVED -> timers.cancelFollowUps(leadId);
            case EngineEventsService.TIMER_FIRED -> {
                if (outcome == EventOutcome.STALE_ENTRY) {
                    timers.cancel(leadId, timerId(payload), StageTimers.STALE_ENTRY);
                } else if (outcome == EventOutcome.AUTOMATION_PAUSED) {
                    timers.cancel(leadId, timerId(payload), StageTimers.AUTOMATION_PAUSED);
                }
            }
            default -> {}
        }
    }

    /**
     * After a move, what belonged to the stage entries the lead is no longer in: their timers (section 8), and, unless
     * the lead is now in Needs Human (whose hand back restores the entry it left), their actions still waiting for
     * review, cancelled as {@value LeadActionCancellation#STAGE_CHANGED} (step 3.7b, section 9). Then a holding message
     * of a Needs Human entry the lead has left that is not yet sent (step 4.7). Timers come before actions in the lock
     * order.
     */
    private void leftEntry(UUID leadId, EngineEventRows.LeadRef now) {
        timers.cancelOutsideEntry(leadId, now.stageEntryId());
        if (!ConfigFormatV1.NEEDS_HUMAN.equals(now.stage())) {
            actionCancellation.cancelWaitingOutsideEntry(leadId, now.stageEntryId());
        }
        withdrawals.withdrawOutsideEntry(leadId, now.stageEntryId());
    }

    private static boolean actsOnTimer(EventOutcome outcome) {
        return outcome != EventOutcome.STALE_ENTRY
                && outcome != EventOutcome.TIMER_CANCELLED
                && outcome != EventOutcome.AUTOMATION_PAUSED;
    }

    /**
     * Starts the lead's stage entry's timers, from the event's received time: a client's message in the same stage
     * entry starts its follow-up again; any other event starts the entry's follow-up if it never had one. An opt-out
     * starts nothing.
     */
    private void startTimers(
            UUID leadId,
            EngineEventRows.Head event,
            EngineEventRows.LeadRef before,
            EngineEventRows.LeadRef now,
            WorkflowGraph graph) {
        if (EngineEventsService.OPTOUT_RECEIVED.equals(event.type())) return;
        boolean sameEntry = now.stageEntryId() != null && now.stageEntryId().equals(before.stageEntryId());
        if (EngineEventsService.MESSAGE_RECEIVED.equals(event.type()) && sameEntry) {
            timers.restartAfterReply(leadId, now, graph, event.id(), event.receivedAt());
        } else {
            timers.startForEntry(leadId, now, graph, event.receivedAt());
        }
    }

    private static UUID timerId(JsonNode payload) {
        String id = text(payload, "timer_id");
        if (id == null) throw new IllegalStateException("A timer.fired event names its timer");
        return UUID.fromString(id);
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
            case EngineEventsService.FIELDS_EXTRACTED, EngineEventsService.ESCALATION -> Actor.AI;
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
