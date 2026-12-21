package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import com.northstar.ai.AiTurns;
import com.northstar.contacts.ContactMessages;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.ApprovalRules;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.EngineMoves;
import com.northstar.workflow.HeldAutomation;
import com.northstar.workflow.LeadConversations;
import com.northstar.workflow.LeadFields;
import com.northstar.workflow.LeadQualification;
import com.northstar.workflow.LeadStates;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs one AI turn (step 4.4c, workflow-spec.md section 11, How step 4.4c runs the conversation) for
 * {@link AiTurnHandler}, as the system actor in the lead's tenant, outside any transaction of the caller's.
 *
 * <ol>
 *   <li>In one transaction, committed before the model is called: the turn's own answer already used (P1), the guard
 *       ({@link AiTurns#guard}), the stage entry, the timing (a later client message: {@value #SUPERSEDED}; a staff
 *       member's newer message: {@value #STAFF_REPLIED}), no file still downloading ({@value #MEDIA_PENDING}, step
 *       4.5b), and the request ({@link TurnPrompts#assemble}).
 *   <li>Since step 4.5b, only when the client's voice notes or images among the messages sent are not read yet: each is
 *       read and saved ({@link TurnMedia}), then the first transaction runs again.
 *   <li>The model call ({@link AiService#turn}), outside any transaction.
 *   <li>In one transaction under the engine's locks (the contact shared, the conversation, then the lead's row, taken
 *       by {@link LeadFields#save}): the same checks again, the answer's check ({@link AiTurns#check}), the fields
 *       ({@link LeadFields#save}), W6, the turn limit, then the hand-over ({@code ai.escalation}) or the reply's send
 *       and {@code ai.fields_extracted}.
 * </ol>
 *
 * <p>A skip is the action's success with its code in the result. A business or platform pause is the action's blocked
 * {@value HeldAutomation#AUTOMATION_HELD}, released by the resume. An unusable answer is retried on the first attempt
 * only. A turn that fails for good records {@code ai.escalation} with its code ({@link #closed}). Logs carry IDs, codes
 * and counts only: never a message's text, the reply or a field's value.
 */
@Component
class AiTurnRunner {

    private static final Logger log = LoggerFactory.getLogger(AiTurnRunner.class);

    /** A later message of the client's came: its own turn answers them all. */
    static final String SUPERSEDED = "superseded";

    /** A staff member has written since the turn was created (step 2.9's rule). */
    static final String STAFF_REPLIED = "staff_replied";

    /**
     * A client's voice note or image is still downloading (step 4.5b): its end starts the turn for the latest message.
     */
    static final String MEDIA_PENDING = "media_pending";

    /** An answer with no reply and no hand-over that leaves a required field without a value. */
    static final String REPLY_MISSING = "reply_missing";

    /** The turn limit was reached with a required field still without a value. */
    static final String MAX_TURNS_REACHED = "max_turns_reached";

    /** The third unclear answer for a required field (W6). */
    static final int UNCLEAR_ANSWERS_HANDED_OVER = 3;

    /** The outcome in the result of a turn whose answer was used. */
    static final String ANSWERED = "answered";

    /** The outcome in the result of a turn found already used (P1). */
    static final String ALREADY_ANSWERED = "already_answered";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AiTurns turns;
    private final TurnPrompts prompts;
    private final TurnMedia media;
    private final AiService ai;
    private final ContactMessages messages;
    private final LeadStates leads;
    private final LeadConversations conversations;
    private final LeadFields fields;
    private final LeadQualification qualification;
    private final EngineEvents events;
    private final ClientMessages clientMessages;
    private final TenantSettings settings;
    private final TransactionTemplate transactions;

    AiTurnRunner(
            AiTurns turns,
            TurnPrompts prompts,
            TurnMedia media,
            AiService ai,
            ContactMessages messages,
            LeadStates leads,
            LeadConversations conversations,
            LeadFields fields,
            LeadQualification qualification,
            EngineEvents events,
            ClientMessages clientMessages,
            TenantSettings settings,
            PlatformTransactionManager transactionManager) {
        this.turns = turns;
        this.prompts = prompts;
        this.media = media;
        this.ai = ai;
        this.messages = messages;
        this.leads = leads;
        this.conversations = conversations;
        this.fields = fields;
        this.qualification = qualification;
        this.events = events;
        this.clientMessages = clientMessages;
        this.settings = settings;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** What the first transaction decided: an outcome with no model call, media to read first, or a request to send. */
    private sealed interface Prepared {}

    private record Done(ActionOutcome outcome) implements Prepared {}

    private record Unread(UUID contactId, UUID conversationId, List<ContactMessages.RecentMessage> files)
            implements Prepared {}

    private record Ready(AiService.TurnRequest request, AiTurns.Offer offer) implements Prepared {}

    ActionOutcome execute(ActionRequest request, AiTurnHandler.Payload payload) {
        requireSystem();
        Prepared prepared = transactions.execute(status -> prepare(request, payload, false));
        if (prepared instanceof Unread unread) {
            Optional<ActionOutcome.Failed> failure =
                    media.read(request, unread.contactId(), unread.conversationId(), unread.files());
            if (failure.isPresent()) return failure.get();
            prepared = transactions.execute(status -> prepare(request, payload, true));
        }
        if (prepared instanceof Done done) return done.outcome();
        Ready ready = (Ready) Objects.requireNonNull(prepared);
        AiService.Result result = ai.turn(ready.request());
        return switch (result) {
            case AiService.Failed failed -> {
                log.warn(
                        "ai.turn_failed lead_id={} action_id={} attempt={} class={} code={}",
                        payload.leadId(),
                        request.actionId(),
                        request.attempt(),
                        failed.failure().failureClass().databaseValue(),
                        failed.failure().code());
                yield failed.failure();
            }
            case AiService.Unusable unusable -> unusable(request, payload, unusable.code(), unusable.model());
            case AiService.Answered answered ->
                transactions.execute(status -> apply(status, request, payload, ready, answered));
        };
    }

    /**
     * Hands the lead to a person when its turn has failed for good (section 11), with the turn's last code as the
     * reason. Runs inside the transaction that closes the action, as its actor; only the system actor records events.
     */
    void closed(ClosedAction action, AiTurnHandler.Payload payload) {
        if (action.closing() != ClosedAction.Closing.FAILED) return;
        if (!TenantScope.require().isSystem()) {
            log.warn("ai.turn_closed_not_handed_over action_id={} code={}", action.actionId(), action.code());
            return;
        }
        String reason = EngineMoves.REASON.matcher(action.code()).matches()
                ? action.code()
                : AiService.EscalationReason.OTHER.code();
        boolean recorded = events.recordEscalation(
                new EngineEvents.Escalation(payload.leadId(), payload.stageEntryId(), action.actionId(), reason));
        log.info(
                "ai.turn_handed_over lead_id={} action_id={} reason={} recorded={}",
                payload.leadId(),
                action.actionId(),
                reason,
                recorded);
    }

    /** Whether this turn, or another turn for its message (step 4.5b), has had its answer used (P1). */
    private boolean answered(AiTurnHandler.Payload payload) {
        return events.turnRecorded(
                payload.leadId(),
                payload.stageEntryId(),
                AiTurnHandler.keyFor(payload.stageEntryId(), payload.messageId()));
    }

    private Prepared prepare(ActionRequest request, AiTurnHandler.Payload payload, boolean mediaRead) {
        if (answered(payload)) {
            return new Done(alreadyAnswered(request, payload));
        }
        AiTurns.Guard guard = turns.guard(payload.leadId());
        if (guard instanceof AiTurns.Skip skip) return new Done(skipped(request, payload, skip.code(), null, null));
        AiTurns.Offer offer = ((AiTurns.Proceed) guard).offer();
        if (!offer.stageEntryId().equals(payload.stageEntryId())
                || leads.read(payload.leadId()).map(lead -> left(lead, payload)).orElse(true)) {
            return new Done(skipped(request, payload, AiTurns.STALE_ENTRY, null, null));
        }
        String timing = timing(offer.conversationId(), payload);
        if (timing != null) return new Done(skipped(request, payload, timing, null, null));
        List<ContactMessages.RecentMessage> files = media.sent(payload.leadId(), offer.stage(), offer.conversationId());
        if (media.pending(files)) return new Done(skipped(request, payload, MEDIA_PENDING, null, null));
        List<ContactMessages.RecentMessage> unread = TurnMedia.unread(files);
        if (!mediaRead && !unread.isEmpty()) {
            UUID contact = leads.read(payload.leadId()).orElseThrow().contactId();
            return new Unread(contact, offer.conversationId(), unread);
        }
        TurnPrompts.Assembly assembly = prompts.assemble(request.idempotencyKey(), payload.leadId(), offer);
        if (assembly instanceof TurnPrompts.Skipped skipped) {
            return new Done(skipped(request, payload, skipped.code(), null, null));
        }
        return new Ready(((TurnPrompts.Ready) assembly).request(), offer);
    }

    /**
     * Whether the lead has left the turn's stage entry, or entered it again since the turn was created (a take over and
     * a hand back meanwhile): nothing is replayed after a hand back (section 11).
     */
    private static boolean left(LeadStates.LeadState lead, AiTurnHandler.Payload payload) {
        return !payload.stageEntryId().equals(lead.stageEntryId())
                || !payload.enteredAt().equals(lead.stageEnteredAt());
    }

    /**
     * Why the turn no longer answers the conversation: a later message of the client's ({@value #SUPERSEDED}, whose own
     * turn answers them all), or a staff member's message newer than the one the turn knew of
     * ({@value #STAFF_REPLIED}); null when it still does.
     */
    private String timing(UUID conversationId, AiTurnHandler.Payload payload) {
        ContactMessages.Activity activity = messages.activity(conversationId);
        if (!payload.messageId().equals(activity.clientMessageId())) return SUPERSEDED;
        if (!Objects.equals(payload.staffMessageId(), activity.staffMessageId())) return STAFF_REPLIED;
        return null;
    }

    private ActionOutcome apply(
            TransactionStatus status,
            ActionRequest request,
            AiTurnHandler.Payload payload,
            Ready ready,
            AiService.Answered answered) {
        Optional<LeadStates.LeadState> found = leads.read(payload.leadId());
        if (found.isEmpty() || found.get().conversationId() == null) {
            return skipped(request, payload, AiTurns.NOT_FOUND, answered, ready.request());
        }
        // Section 6's order: the contact (shared), then the conversation; LeadFields.save locks the lead's row.
        conversations.lock(found.get().contactId(), found.get().conversationId());
        if (answered(payload)) return alreadyAnswered(request, payload);
        // Read again under the locks: a hand back meanwhile returns the lead to this entry at a new time.
        LeadStates.LeadState lead = leads.read(payload.leadId()).orElse(null);
        if (lead == null || left(lead, payload)) {
            return skipped(request, payload, AiTurns.STALE_ENTRY, answered, ready.request());
        }
        String timing = timing(ready.offer().conversationId(), payload);
        if (timing != null) return skipped(request, payload, timing, answered, ready.request());

        AiTurns.Offer offer = ready.offer();
        AiTurns.Check check = turns.check(
                new AiTurns.TurnContext(
                        request.actionId(),
                        request.attempt(),
                        payload.leadId(),
                        offer.stage(),
                        offer.stageEntryId(),
                        ready.request().promptVersion()),
                answered);
        switch (check) {
            case AiTurns.Skipped skipped -> {
                return skipped(request, payload, skipped.code(), answered, ready.request());
            }
            case AiTurns.Refused refused -> {
                // A refused reply has no ai_tool_calls row, so its own code is the action's; a part's is recorded.
                String code = refused.partIndex() == AiTurns.REPLY_INDEX ? refused.code() : AiTurns.TOOL_REFUSED;
                return unusable(request, payload, code, answered.model());
            }
            case AiTurns.Accepted accepted -> {
                return use(status, request, payload, ready, answered, accepted.turn());
            }
        }
    }

    /** Uses an answer that passed its check (section 11, What the turn does). */
    private ActionOutcome use(
            TransactionStatus status,
            ActionRequest request,
            AiTurnHandler.Payload payload,
            Ready ready,
            AiService.Answered answered,
            AiService.Turn turn) {
        AiTurns.Offer offer = ready.offer();
        Optional<LeadQualification.Qualification> before = qualification.read(payload.leadId(), offer.stage());
        if (before.isEmpty()) return skipped(request, payload, AiTurns.NOT_FOUND, answered, ready.request());
        List<String> required = before.get().settings().requiredFields();
        if (turn.reply() == null && turn.escalation() == null && !completes(before.get(), turn, required)) {
            // Nothing in it is used, its check's records included.
            status.setRollbackOnly();
            return unusable(request, payload, REPLY_MISSING, answered.model());
        }

        Optional<LeadFields.Saved> saved = fields.save(new LeadFields.Turn(
                payload.leadId(),
                offer.stageEntryId(),
                request.actionId(),
                turn.fields().stream()
                        .map(field -> new LeadFields.Extracted(
                                field.name(), field.value(), field.confidence(), field.sourceMessageId()))
                        .toList()));
        if (saved.isEmpty()) return skipped(request, payload, AiTurns.STALE_ENTRY, answered, ready.request());

        String handOver = turn.escalation() == null ? null : turn.escalation().code();
        if (handOver == null) handOver = w6(payload, required);
        if (handOver == null) handOver = turnLimit(payload, offer, before.get(), required);

        boolean replied = false;
        if (handOver != null) {
            // A hand-over sends no reply: a person answers, and the engine's move sends the holding message (4.7).
            events.recordEscalation(
                    new EngineEvents.Escalation(payload.leadId(), offer.stageEntryId(), request.actionId(), handOver));
        } else {
            if (turn.reply() != null) replied = reply(request, payload, offer, turn.reply());
            events.recordFieldsExtracted(
                    new EngineEvents.FieldsExtracted(payload.leadId(), offer.stageEntryId(), request.actionId()));
        }
        Map<LeadFields.Outcome, Integer> counts = counts(saved.get());
        log.info(
                "ai.turn_applied lead_id={} action_id={} attempt={} replied={} hand_over={} accepted={} unclear={}"
                        + " staff_value_kept={} tool_calls={}",
                payload.leadId(),
                request.actionId(),
                request.attempt(),
                replied,
                handOver,
                counts.get(LeadFields.Outcome.ACCEPTED),
                counts.get(LeadFields.Outcome.UNCLEAR),
                counts.get(LeadFields.Outcome.STAFF_VALUE_KEPT),
                turn.toolCalls().size());
        ObjectNode result = result(ANSWERED, answered, ready.request());
        result.put("replied", replied);
        if (handOver != null) result.put("hand_over", handOver);
        ObjectNode fieldCounts = result.putObject("fields");
        counts.forEach((outcome, count) -> fieldCounts.put(outcome.name().toLowerCase(Locale.ROOT), count));
        return ActionOutcome.succeeded(JSON.writeValueAsString(result));
    }

    /** W6: a required field's third unclear answer in the stage entry hands over as low_confidence. */
    private String w6(AiTurnHandler.Payload payload, List<String> required) {
        Map<String, Integer> unclear = fields.unclearCounts(payload.leadId(), payload.stageEntryId());
        for (String field : required) {
            if (unclear.getOrDefault(field, 0) >= UNCLEAR_ANSWERS_HANDED_OVER) {
                return AiService.EscalationReason.LOW_CONFIDENCE.code();
            }
        }
        return null;
    }

    /**
     * The turn limit: this turn, counted with the stage entry's earlier turns whose answer was used, reaches
     * {@code max_turns} while a required field still has no value.
     */
    private String turnLimit(
            AiTurnHandler.Payload payload,
            AiTurns.Offer offer,
            LeadQualification.Qualification before,
            List<String> required) {
        int turnsSoFar = events.turnsRecorded(payload.leadId(), offer.stageEntryId()) + 1;
        if (turnsSoFar < before.settings().maxTurns()) return null;
        LeadQualification.Qualification now =
                qualification.read(payload.leadId(), offer.stage()).orElse(before);
        boolean missing = required.stream().anyMatch(field -> !now.fields().containsKey(field));
        return missing ? MAX_TURNS_REACHED : null;
    }

    /** Whether the lead's values and this turn's clear ones together give every required field a value. */
    private static boolean completes(LeadQualification.Qualification lead, AiService.Turn turn, List<String> required) {
        List<String> clear = new ArrayList<>();
        for (AiService.ExtractedField field : turn.fields()) {
            if (field.confidence().compareTo(LeadFields.CONFIDENCE_THRESHOLD) >= 0) clear.add(field.name());
        }
        return required.stream().allMatch(field -> lead.fields().containsKey(field) || clear.contains(field));
    }

    /** Queues the reply as the AI's message (step 4.4b), keyed by the turn, so a repeat never sends it twice. */
    private boolean reply(ActionRequest request, AiTurnHandler.Payload payload, AiTurns.Offer offer, String text) {
        ClientMessages.Result queued = clientMessages.queue(
                ClientMessages.Send.fromAi(
                        payload.leadId(),
                        offer.conversationId(),
                        offer.stageEntryId(),
                        request.idempotencyKey() + ":reply",
                        ApprovalRules.mode(settings.approvalMode())),
                new ClientMessages.Message(text, null),
                ClientMessages.Choice.BY_WINDOW);
        if (queued instanceof ClientMessages.Refused refused) {
            log.warn(
                    "ai.turn_reply_refused lead_id={} action_id={} code={}",
                    payload.leadId(),
                    request.actionId(),
                    refused.code());
            return false;
        }
        return true;
    }

    /** An unusable answer: retried on the turn's first attempt only (section 11), then the turn fails for good. */
    private ActionOutcome unusable(ActionRequest request, AiTurnHandler.Payload payload, String code, String model) {
        boolean retry = request.attempt() == 1;
        log.warn(
                "ai.turn_unusable lead_id={} action_id={} attempt={} code={} retried={}",
                payload.leadId(),
                request.actionId(),
                request.attempt(),
                code,
                retry);
        return retry ? ActionOutcome.retryable(code) : ActionOutcome.permanent(code);
    }

    /**
     * A turn that does not happen, or whose answer is dropped: its code in the result, and no retry. A business or
     * platform pause is the exception: the turn is held (blocked) and the resume runs it on the latest messages.
     */
    private ActionOutcome skipped(
            ActionRequest request,
            AiTurnHandler.Payload payload,
            String code,
            AiService.Answered answered,
            AiService.TurnRequest turnRequest) {
        if (AiTurns.AUTOMATION_HELD.equals(code)) {
            log.info(
                    "ai.turn_held lead_id={} action_id={} attempt={}",
                    payload.leadId(),
                    request.actionId(),
                    request.attempt());
            return ActionOutcome.blocked(HeldAutomation.AUTOMATION_HELD);
        }
        log.info(
                "ai.turn_not_used lead_id={} action_id={} attempt={} reason={} answered={}",
                payload.leadId(),
                request.actionId(),
                request.attempt(),
                code,
                answered != null);
        ObjectNode result = answered == null ? JSON.createObjectNode() : result(code, answered, turnRequest);
        result.put("outcome", code);
        return ActionOutcome.succeeded(JSON.writeValueAsString(result));
    }

    private ActionOutcome alreadyAnswered(ActionRequest request, AiTurnHandler.Payload payload) {
        log.info(
                "ai.turn_already_answered lead_id={} action_id={} attempt={}",
                payload.leadId(),
                request.actionId(),
                request.attempt());
        ObjectNode result = JSON.createObjectNode();
        result.put("outcome", ALREADY_ANSWERED);
        return ActionOutcome.succeeded(JSON.writeValueAsString(result));
    }

    /** The result's common members: the outcome, the model, the prompt version and the tokens (IDs and counts only). */
    private static ObjectNode result(String outcome, AiService.Answered answered, AiService.TurnRequest turnRequest) {
        ObjectNode result = JSON.createObjectNode();
        result.put("outcome", outcome);
        result.put("model", answered.model());
        if (turnRequest != null) result.put("prompt_version", turnRequest.promptVersion());
        result.put("input_tokens", answered.usage().inputTokens());
        result.put("output_tokens", answered.usage().outputTokens());
        return result;
    }

    private static Map<LeadFields.Outcome, Integer> counts(LeadFields.Saved saved) {
        Map<LeadFields.Outcome, Integer> counts = new EnumMap<>(LeadFields.Outcome.class);
        for (LeadFields.Outcome outcome : LeadFields.Outcome.values()) counts.put(outcome, 0);
        saved.outcomes().values().forEach(outcome -> counts.merge(outcome, 1, Integer::sum));
        return counts;
    }

    private static void requireSystem() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the worker runs an AI turn");
    }
}
