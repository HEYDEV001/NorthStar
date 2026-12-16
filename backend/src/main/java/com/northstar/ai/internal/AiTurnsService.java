package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import com.northstar.ai.AiTurns;
import com.northstar.contacts.ContactConsent;
import com.northstar.contacts.ContactMessages;
import com.northstar.contacts.ConversationControl;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadStates;
import com.northstar.workflow.LeadStates.LeadState;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link AiTurns} (step 4.2, workflow-spec.md section 11, How step 4.2 builds this). MANDATORY: it joins the caller's
 * transaction, so a check's records commit with whatever the caller does with the turn.
 *
 * <p>The guard's reads take no lock. The check runs after the caller's engine locks (the contact shared, then the
 * conversation, then the lead), so a take over, an opt-out or a move committed before it is seen; a send it leads to is
 * still checked again when queued and when claimed (steps 2.5, 2.9c and 3.8c).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class AiTurnsService implements AiTurns {

    private static final Logger log = LoggerFactory.getLogger(AiTurnsService.class);

    private static final Pattern TOOL_CODE = Pattern.compile("[a-z0-9_]{1,64}");

    private static final int MAX_MODEL = 200;

    private final LeadStates leads;
    private final StageTools stageTools;
    private final ConversationControl conversations;
    private final ContactConsent consent;
    private final ContactMessages messages;
    private final AutomationSwitch automation;
    private final ToolCallRows rows;

    AiTurnsService(
            LeadStates leads,
            StageTools stageTools,
            ConversationControl conversations,
            ContactConsent consent,
            ContactMessages messages,
            AutomationSwitch automation,
            ToolCallRows rows) {
        this.leads = leads;
        this.stageTools = stageTools;
        this.conversations = conversations;
        this.consent = consent;
        this.messages = messages;
        this.automation = automation;
        this.rows = rows;
    }

    @Override
    public Guard guard(UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        requireSystem();
        Optional<LeadState> lead = leads.read(leadId);
        Decision decision = lead.map(this::decide).orElseGet(() -> new Decision(NOT_FOUND, null));
        if (decision.skip() != null) {
            log.info("ai.turn_skipped lead_id={} reason={}", leadId, decision.skip());
            return new Skip(decision.skip());
        }
        LeadState state = lead.get();
        return new Proceed(new Offer(
                state.stage(),
                state.stageEntryId(),
                state.conversationId(),
                decision.offer().modelTools(),
                decision.offer().fields()));
    }

    @Override
    public Check check(TurnContext context, AiService.Answered answered) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(answered, "answered");
        if (answered.model().length() > MAX_MODEL) throw new IllegalArgumentException("A model's name is too long");
        TenantContext scope = requireSystem();
        AiService.Turn turn = answered.turn();
        ToolCallRows.Turn record = new ToolCallRows.Turn(
                scope.tenantId(),
                context.leadId(),
                context.actionId(),
                context.attempt(),
                context.stage(),
                context.stageEntryId(),
                answered.model(),
                context.promptVersion());

        Optional<LeadState> lead = leads.read(context.leadId());
        if (lead.isEmpty()) {
            // Nothing is recorded: a lead the business does not have has no rows to name.
            log.info(
                    "ai.turn_skipped lead_id={} action_id={} attempt={} reason={}",
                    context.leadId(),
                    context.actionId(),
                    context.attempt(),
                    NOT_FOUND);
            return new Skipped(NOT_FOUND);
        }
        LeadState state = lead.get();
        String skip = !context.stageEntryId().equals(state.stageEntryId())
                ? STALE_ENTRY
                : decide(state).skip();
        if (skip != null) {
            rows.record(record, discarded(turn, skip));
            log.info(
                    "ai.turn_skipped lead_id={} action_id={} attempt={} reason={}",
                    context.leadId(),
                    context.actionId(),
                    context.attempt(),
                    skip);
            return new Skipped(skip);
        }

        StageTools.StageOffer offer = stageTools.offer(state.stage()).orElseThrow();
        List<Verdict> verdicts = verdicts(turn, state, offer);
        Refusal refusal = refusal(turn, verdicts);
        List<ToolCallRows.Part> parts = new ArrayList<>();
        for (Verdict verdict : verdicts) {
            if (refusal == null) {
                parts.add(new ToolCallRows.Part(verdict.kind(), verdict.name(), ToolCallRows.Outcome.ACCEPTED, null));
            } else if (verdict.code() != null) {
                parts.add(new ToolCallRows.Part(
                        verdict.kind(), verdict.name(), ToolCallRows.Outcome.REFUSED, verdict.code()));
            } else {
                parts.add(new ToolCallRows.Part(
                        verdict.kind(), verdict.name(), ToolCallRows.Outcome.DISCARDED, TURN_REFUSED));
            }
        }
        rows.record(record, parts);
        if (refusal == null) return new Accepted(turn);
        log.warn(
                "ai.turn_refused lead_id={} action_id={} attempt={} part_index={} kind={} name={} reason={}",
                context.leadId(),
                context.actionId(),
                context.attempt(),
                refusal.index(),
                refusal.kind(),
                refusal.name(),
                refusal.code());
        return new Refused(refusal.code(), refusal.index());
    }

    /** The first thing refused in a turn: its index, kind and name for the log, and its code. */
    private record Refusal(int index, String kind, String name, String code) {}

    /** The turn's first refusal, the reply before any part (step 4.4b), or null when the whole turn may be used. */
    private static Refusal refusal(AiService.Turn turn, List<Verdict> verdicts) {
        String reply = replyRefusal(turn.reply());
        if (reply != null) return new Refusal(REPLY_INDEX, "reply", "reply", reply);
        for (int index = 0; index < verdicts.size(); index++) {
            Verdict verdict = verdicts.get(index);
            if (verdict.code() != null) {
                return new Refusal(
                        index, verdict.kind().name().toLowerCase(Locale.ROOT), verdict.name(), verdict.code());
            }
        }
        return null;
    }

    private static String replyRefusal(String reply) {
        if (reply == null) return null;
        if (ArgumentSchema.hasNull(reply)) return REPLY_INVALID;
        return ReplyAmounts.states(reply) ? REPLY_STATES_AMOUNT : null;
    }

    /** A skip code, or the stage's offer when the turn may happen. */
    private record Decision(String skip, StageTools.StageOffer offer) {}

    /** The guard's checks, in order (workflow-spec.md section 11). */
    private Decision decide(LeadState lead) {
        if (lead.closed()) return new Decision(LEAD_CLOSED, null);
        if (!lead.versionSupported()) return new Decision(VERSION_UNSUPPORTED, null);
        Optional<StageTools.StageOffer> offer = stageTools.offer(lead.stage());
        if (offer.isEmpty()) return new Decision(STAGE_WITHOUT_AI, null);
        if (lead.stageEntryId() == null) return new Decision(NO_STAGE_ENTRY, null);
        if (lead.conversationId() == null) return new Decision(NO_CONVERSATION, null);
        if (conversations.automationPaused(lead.conversationId())) return new Decision(AUTOMATION_PAUSED, null);
        if (consent.hasOptedOut(lead.contactId())) return new Decision(CONTACT_OPTED_OUT, null);
        if (automation.held()) return new Decision(AUTOMATION_HELD, null);
        return new Decision(null, offer.get());
    }

    /** One part's verdict: its kind and name, and its refusal code (null: it passed). */
    private record Verdict(ToolCallRows.Kind kind, String name, String code) {}

    /** Every part checked on its own, in order: the fields, then the tool calls, then the escalation. */
    private List<Verdict> verdicts(AiService.Turn turn, LeadState lead, StageTools.StageOffer offer) {
        List<Verdict> verdicts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (AiService.ExtractedField field : turn.fields()) {
            verdicts.add(new Verdict(ToolCallRows.Kind.FIELD, field.name(), fieldRefusal(field, lead, offer, seen)));
        }
        for (AiService.ToolCall call : turn.toolCalls()) {
            verdicts.add(new Verdict(ToolCallRows.Kind.TOOL, call.name(), toolRefusal(call, lead, offer)));
        }
        if (turn.escalation() != null) {
            // Allowed in every stage the AI acts in (section 11's hand-off column).
            verdicts.add(
                    new Verdict(ToolCallRows.Kind.ESCALATION, turn.escalation().code(), null));
        }
        return verdicts;
    }

    private String fieldRefusal(
            AiService.ExtractedField field, LeadState lead, StageTools.StageOffer offer, Set<String> seen) {
        if (!offer.fields()) return FIELDS_NOT_ALLOWED;
        Optional<ArgumentSchema> rule = FieldRules.rule(field.name());
        if (rule.isEmpty()) return FIELD_NOT_ALLOWED;
        if (!seen.add(field.name())) return FIELD_DUPLICATE;
        if (!rule.get().accepts(field.value())) return FIELD_VALUE_INVALID;
        if (!messages.isClientMessage(lead.conversationId(), field.sourceMessageId())) return SOURCE_MESSAGE_UNKNOWN;
        return null;
    }

    private static String toolRefusal(AiService.ToolCall call, LeadState lead, StageTools.StageOffer offer) {
        StageTools.Registered tool = offer.tools().get(call.name());
        if (tool == null) return TOOL_NOT_OFFERED;
        if (!tool.schema().accepts(call.arguments())) return ARGUMENTS_INVALID;
        String refusal = tool.handler().refusal(lead, call.arguments().deepCopy());
        if (refusal != null && !TOOL_CODE.matcher(refusal).matches()) {
            throw new IllegalStateException("A tool's refusal is a fixed code: " + call.name());
        }
        return refusal;
    }

    /** Every part of a turn that no longer applies, discarded with the skip's code. */
    private static List<ToolCallRows.Part> discarded(AiService.Turn turn, String code) {
        List<ToolCallRows.Part> parts = new ArrayList<>();
        for (AiService.ExtractedField field : turn.fields()) {
            parts.add(
                    new ToolCallRows.Part(ToolCallRows.Kind.FIELD, field.name(), ToolCallRows.Outcome.DISCARDED, code));
        }
        for (AiService.ToolCall call : turn.toolCalls()) {
            parts.add(new ToolCallRows.Part(ToolCallRows.Kind.TOOL, call.name(), ToolCallRows.Outcome.DISCARDED, code));
        }
        if (turn.escalation() != null) {
            parts.add(new ToolCallRows.Part(
                    ToolCallRows.Kind.ESCALATION, turn.escalation().code(), ToolCallRows.Outcome.DISCARDED, code));
        }
        return parts;
    }

    private static TenantContext requireSystem() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor checks an AI turn");
        return context;
    }
}
