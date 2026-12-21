package com.northstar.ai.internal;

import com.northstar.workflow.ActionHandler;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRecipient;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.RetryPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@value #TYPE} action (step 4.4c, workflow-spec.md sections 5, 10 and 11): one turn of the AI's conversation, its
 * one model call included, for one client message ({@link ConversationTurnsService}). The work is
 * {@link AiTurnRunner}'s, looked up when a turn runs: actions are built from every handler, and the turn creates
 * actions (its reply's send), so taking it at construction would make a cycle.
 *
 * <p>It messages nobody itself (its reply is a separate WhatsApp send), so an opt-out or a take over never cancels it:
 * the turn checks them itself. It is automated, so a paused business or platform holds it at its claim (section 13),
 * and it never waits for review (section 9).
 */
@Component
class AiTurnHandler implements ActionHandler {

    static final String TYPE = "ai.turn";

    /** Section 10's AI call: 3 attempts in all, waiting 10 seconds, then 60. */
    static final RetryPolicy RETRY_POLICY = RetryPolicy.of(Duration.ofSeconds(10), Duration.ofSeconds(60));

    /**
     * Under the 5-minute lease: the short transactions, the client's voice notes and images read (step 4.5b) and the
     * model's answer. An adapter's own client gives up before it (step 4.1b), so a slow answer is a retryable
     * {@code timeout} rather than one cut off here.
     */
    static final Duration TIMEOUT = Duration.ofMinutes(4);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ObjectProvider<AiTurnRunner> runner;

    AiTurnHandler(ObjectProvider<AiTurnRunner> runner) {
        this.runner = runner;
    }

    /** The turn's key: one per stage entry and client message (P1). */
    static String keyFor(UUID stageEntryId, UUID messageId) {
        return TYPE + ":" + stageEntryId + ":" + messageId;
    }

    /**
     * The key of a further turn for the same message (step 4.5b), started when this voice note's or image's download
     * ended after the message's own turn had run: that turn's key with the file's message, so once each (P1).
     */
    static String keyFor(UUID stageEntryId, UUID messageId, UUID mediaMessageId) {
        return keyFor(stageEntryId, messageId) + ":" + mediaMessageId;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public ActionRecipient recipient() {
        return ActionRecipient.NONE;
    }

    /** Every turn is automation: a paused business or platform holds it (step 4.2). */
    @Override
    public boolean automated(String payloadJson) {
        return true;
    }

    @Override
    public RetryPolicy retryPolicy() {
        return RETRY_POLICY;
    }

    @Override
    public Duration timeout() {
        return TIMEOUT;
    }

    @Override
    public ActionOutcome execute(ActionRequest request) {
        return runner.getObject().execute(request, Payload.parse(request.payloadJson()));
    }

    /** A turn that failed for good hands its lead to a person (section 11). */
    @Override
    public void closed(ClosedAction action) {
        runner.getObject().closed(action, Payload.parse(action.payloadJson()));
    }

    /**
     * The action's payload (IDs and a time only): the lead, the stage entry and when the lead entered its stage (a hand
     * back returns it to the same entry, at a new time), the client's message the turn answers, and the staff member's
     * latest message in the conversation when the turn was created (null: none).
     */
    record Payload(UUID leadId, UUID stageEntryId, Instant enteredAt, UUID messageId, UUID staffMessageId) {

        Payload {
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(enteredAt, "enteredAt");
            Objects.requireNonNull(messageId, "messageId");
        }

        String json() {
            ObjectNode payload = JSON.createObjectNode();
            payload.put("lead_id", leadId.toString());
            payload.put("stage_entry_id", stageEntryId.toString());
            payload.put("entered_at", enteredAt.toString());
            payload.put("message_id", messageId.toString());
            if (staffMessageId != null) payload.put("staff_message_id", staffMessageId.toString());
            return JSON.writeValueAsString(payload);
        }

        static Payload parse(String json) {
            JsonNode payload = JSON.readTree(json);
            return new Payload(
                    id(payload, "lead_id"),
                    id(payload, "stage_entry_id"),
                    Instant.parse(payload.get("entered_at").stringValue()),
                    id(payload, "message_id"),
                    id(payload, "staff_message_id"));
        }

        private static UUID id(JsonNode payload, String member) {
            JsonNode value = payload.get(member);
            return value != null && value.isString() ? UUID.fromString(value.stringValue()) : null;
        }
    }
}
