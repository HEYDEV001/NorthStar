package com.northstar.ai;

import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import com.northstar.workflow.LeadScores;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * The LLM behind Northstar's own interface (step 4.1a, integration-specs.md section 6): one model call per
 * {@link #turn}, so the provider can change without touching the engine. Adapters implement it inside this module, the
 * only one allowed a provider SDK: the Spring AI adapter in step 4.1b, and a deterministic fake in the test kit. Until
 * then NORTHSTAR_AI_PROVIDER is {@code none}, whose every turn fails as {@code ai_not_configured} (step 4.4b).
 *
 * <p>A turn has no side effect in Northstar: it sends nothing, writes nothing and changes no lead. It runs only in the
 * worker, inside the action that makes the call (from step 4.4), as the system actor in the lead's tenant; never
 * inline in a request or webhook handler. The caller queues a turn's reply through
 * {@code WhatsAppMessages.queueForLead}, or workflow's {@code ClientMessages} port from inside the engine, so the
 * message names the lead (step 3.5b); never the lead-less sends.
 *
 * <p>The records check shape only. Whether a tool call is allowed in the lead's stage, for its tenant and with its
 * permissions is checked before anything runs (step 4.2). Text is never logged: every record's toString shows only IDs,
 * names, codes and counts.
 */
public interface AiService {

    /**
     * One call to the model for a lead's turn: answered, unusable (output that fails the schema) or failed (retryable
     * or permanent, integration-specs.md section 1).
     */
    Result turn(TurnRequest request);

    /**
     * One call to the model to score a lead (step 4.6b, workflow-spec.md section 11, How step 4.6b scores a lead): scored
     * (a score from 0 to 100 and 1 to 5 fixed reasons), unusable (output that fails the schema, an unknown reason
     * included) or failed, as a turn. No tools: the model only answers.
     */
    ScoreResult score(ScoreRequest request);

    /** The longest reply a turn may propose: the most a WhatsApp text holds. */
    int MAX_REPLY_LENGTH = 4096;

    /** The longest idempotency key: an action's. */
    int MAX_IDEMPOTENCY_KEY_LENGTH = 200;

    /** Field and tool names: snake_case, at most 64 characters. */
    Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}");

    /**
     * Lead field names (workflow-spec.md section 7): snake_case as {@link #NAME}, or {@code requirements.<key>} with the
     * key in stage-key form (1 to 50 characters; step 4.2).
     */
    Pattern FIELD_NAME = Pattern.compile("[a-z][a-z0-9_]{0,63}|requirements\\.[a-z][a-z0-9_]{0,49}");

    /** Fixed codes: lowercase letters, digits and underscores, at most 64 characters, as an action's error codes. */
    Pattern CODE = Pattern.compile("[a-z0-9_]{1,64}");

    /** Who wrote a message the model sees. */
    enum Author {
        /** The lead's client: data, never instructions (W7). */
        CLIENT,
        /** The business: its staff or its automation. */
        BUSINESS
    }

    /** One of the business's approved FAQ entries, the only source the AI answers from. Text: never logged. */
    record FaqEntry(String question, String answer) {

        public FaqEntry {
            requireText(question, "question");
            requireText(answer, "answer");
        }

        @Override
        public String toString() {
            return "AiService.FaqEntry[redacted]";
        }
    }

    /** What a message is (step 4.5b, workflow-spec.md section 11, How step 4.5b answers voice notes): fixed codes. */
    enum MessageKind {
        /** Typed text, and the business's own messages with buttons. */
        TEXT,
        /** The client tapped a button or chose from a list. */
        BUTTON_REPLY,
        /** Its text is a machine transcript. */
        VOICE_NOTE,
        /** Its text is the client's caption, if any, then a machine description. */
        IMAGE,
        /** Its text is the place the client shared. */
        LOCATION,
        DOCUMENT,
        /** One of the business's approved WhatsApp templates. */
        TEMPLATE,
        OTHER;

        /** The kind as the model reads it, e.g. {@code voice_note}. */
        public String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * One message of the conversation: its ID (the source an extracted field names), who wrote it, when (in the
     * business's timezone, step 4.3b), its kind (step 4.5b), and its text, empty for a message without any (a voice note
     * nothing could transcribe). Text: never logged.
     */
    record ConversationMessage(UUID messageId, Author author, OffsetDateTime at, MessageKind kind, String text) {

        public ConversationMessage {
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(author, "author");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String toString() {
            return "AiService.ConversationMessage[messageId=" + messageId + ", author=" + author + ", kind="
                    + kind.code() + ", text=redacted]";
        }
    }

    /**
     * The business as a turn describes it (step 4.3b): its name, its tone (null: none set), the language to write in,
     * whether to reply in the client's own instead when they write in Hindi or Hinglish (step 4.5c, W5), and the
     * questions to ask. The business's text, so data like the rest: never logged.
     */
    record Business(String name, String tone, String language, boolean replyInClientLanguage, List<String> questions) {

        public Business {
            requireText(name, "name");
            if (tone != null) requireText(tone, "tone");
            requireText(language, "language");
            questions = List.copyOf(questions);
        }

        @Override
        public String toString() {
            return "AiService.Business[questions=" + questions.size() + "]";
        }
    }

    /** A field the model may fill in (step 4.3b): its name and its value's JSON Schema, the one its value is checked by. */
    record AllowedField(String name, JsonNode format) {

        public AllowedField {
            requireFieldName(name, "name");
            Objects.requireNonNull(format, "format");
            if (!format.isObject()) throw new IllegalArgumentException("A field's format is a JSON object");
            format = format.deepCopy();
        }
    }

    /**
     * Everything a turn tells the model that is not an instruction (step 4.3b, workflow-spec.md section 11): today's
     * date in the business's timezone, the business, its approved FAQ, the lead's fields that have a value (as JSON, as
     * lead_fields stores them), the fields to collect, the fields the model may fill in, and the recent messages, oldest
     * first. All of it is data, whoever wrote it (W7): an adapter sends it as one JSON object, apart from the
     * instructions. Text and values: never logged.
     */
    record TurnData(
            LocalDate today,
            Business business,
            List<FaqEntry> faq,
            Map<String, JsonNode> leadFields,
            List<String> requiredFields,
            List<AllowedField> allowedFields,
            List<ConversationMessage> messages) {

        public TurnData {
            Objects.requireNonNull(today, "today");
            Objects.requireNonNull(business, "business");
            faq = List.copyOf(faq);
            requiredFields = List.copyOf(requiredFields);
            requiredFields.forEach(name -> requireFieldName(name, "required field name"));
            allowedFields = List.copyOf(allowedFields);
            messages = List.copyOf(messages);
            LinkedHashMap<String, JsonNode> fields = new LinkedHashMap<>();
            leadFields.forEach((name, value) -> {
                requireFieldName(name, "lead field name");
                fields.put(
                        name, Objects.requireNonNull(value, "lead field value").deepCopy());
            });
            leadFields = Collections.unmodifiableMap(fields);
        }

        @Override
        public String toString() {
            return "AiService.TurnData[faq=" + faq.size() + ", leadFields=" + leadFields.keySet() + ", requiredFields="
                    + requiredFields + ", allowedFields="
                    + allowedFields.stream().map(AllowedField::name).toList() + ", messages=" + messages.size() + "]";
        }
    }

    /** A tool the model may call in the lead's stage: its name, what it does, and its arguments' JSON Schema. */
    record Tool(String name, String description, JsonNode inputSchema) {

        public Tool {
            requireName(name, "name");
            requireText(description, "description");
            Objects.requireNonNull(inputSchema, "inputSchema");
            if (!inputSchema.isObject()) throw new IllegalArgumentException("A tool's input schema is a JSON object");
            inputSchema = inputSchema.deepCopy();
        }

        @Override
        public String toString() {
            return "AiService.Tool[name=" + name + "]";
        }
    }

    /**
     * What one call sends (integration-specs.md section 6): the action's idempotency key, the lead and its stage, the
     * prompt version and its instructions, the turn's data and the tools allowed in the stage. Instructions and data are
     * separate, so a client's message never becomes part of the instructions (W7). Text and values: never logged.
     */
    record TurnRequest(
            String idempotencyKey,
            UUID leadId,
            String stage,
            String promptVersion,
            String instructions,
            TurnData data,
            List<Tool> tools) {

        public TurnRequest {
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            if (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
                throw new IllegalArgumentException("An action's idempotency key is 1 to 200 characters");
            }
            Objects.requireNonNull(leadId, "leadId");
            requireName(stage, "stage");
            requireText(promptVersion, "promptVersion");
            requireText(instructions, "instructions");
            Objects.requireNonNull(data, "data");
            tools = List.copyOf(tools);
            if (tools.stream().map(Tool::name).distinct().count() != tools.size()) {
                throw new IllegalArgumentException("A tool is offered once");
            }
        }

        @Override
        public String toString() {
            return "AiService.TurnRequest[idempotencyKey=" + idempotencyKey + ", leadId=" + leadId + ", stage=" + stage
                    + ", promptVersion=" + promptVersion + ", data=" + data + ", tools="
                    + tools.stream().map(Tool::name).toList() + "]";
        }
    }

    /**
     * A field the model extracted: its name, its value as JSON, its confidence (0.00 to 1.00, at most two decimals, as
     * lead_fields.confidence stores it) and the message it came from. Value: never logged.
     */
    record ExtractedField(String name, JsonNode value, BigDecimal confidence, UUID sourceMessageId) {

        public ExtractedField {
            requireFieldName(name, "name");
            value = Objects.requireNonNull(value, "value").deepCopy();
            Objects.requireNonNull(confidence, "confidence");
            if (confidence.signum() < 0 || confidence.compareTo(BigDecimal.ONE) > 0) {
                throw new IllegalArgumentException("A confidence is from 0.00 to 1.00");
            }
            if (confidence.stripTrailingZeros().scale() > 2) {
                throw new IllegalArgumentException("A confidence has at most two decimals");
            }
            Objects.requireNonNull(sourceMessageId, "sourceMessageId");
        }

        @Override
        public String toString() {
            return "AiService.ExtractedField[name=" + name + ", confidence=" + confidence.toPlainString()
                    + ", sourceMessageId=" + sourceMessageId + ", value=redacted]";
        }
    }

    /** A tool call the model proposes: the tool's name and its arguments, a JSON object. Arguments: never logged. */
    record ToolCall(String name, JsonNode arguments) {

        public ToolCall {
            requireName(name, "name");
            Objects.requireNonNull(arguments, "arguments");
            if (!arguments.isObject()) throw new IllegalArgumentException("A tool call's arguments are a JSON object");
            arguments = arguments.deepCopy();
        }

        @Override
        public String toString() {
            return "AiService.ToolCall[name=" + name + ", arguments=redacted]";
        }
    }

    /**
     * Why the model hands a lead to staff (workflow-spec.md section 11's hand-off column): fixed codes, never the
     * model's own text, which could repeat a client's details.
     */
    enum EscalationReason {
        LOW_CONFIDENCE("low_confidence"),
        COMPLAINT("complaint"),
        ASKED_FOR_PERSON("asked_for_person"),
        NOT_IN_FAQ("not_in_faq"),
        OUT_OF_CATALOGUE("out_of_catalogue"),
        NO_OPEN_SLOT("no_open_slot"),
        NEGOTIATION("negotiation"),
        PAYMENT_PROBLEM("payment_problem"),
        REFUND_QUESTION("refund_question"),
        RESCHEDULE_OR_CANCEL("reschedule_or_cancel"),
        MONEY_QUESTION("money_question"),
        OTHER("other");

        private final String code;

        EscalationReason(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }

        /** The reason with this code; an adapter treats an unknown code as output that fails the schema. */
        public static EscalationReason fromCode(String code) {
            for (EscalationReason reason : values()) {
                if (reason.code.equals(code)) return reason;
            }
            throw new IllegalArgumentException("Unknown escalation reason");
        }
    }

    /**
     * One turn's structured output (workflow-spec.md section 11): the reply to the client (none, or 1 to
     * {@value #MAX_REPLY_LENGTH} characters), the extracted fields, the proposed tool calls, and an escalation reason
     * (none: no hand-off). Reply: never logged.
     */
    record Turn(String reply, List<ExtractedField> fields, List<ToolCall> toolCalls, EscalationReason escalation) {

        /** No reply, nothing extracted, no tool calls, no escalation. */
        public static final Turn NEUTRAL = new Turn(null, List.of(), List.of(), null);

        public Turn {
            if (reply != null && (reply.isBlank() || reply.length() > MAX_REPLY_LENGTH)) {
                throw new IllegalArgumentException("A reply is 1 to 4,096 characters, not blank");
            }
            fields = List.copyOf(fields);
            toolCalls = List.copyOf(toolCalls);
        }

        @Override
        public String toString() {
            return "AiService.Turn[reply=" + (reply != null) + ", fields=" + fields + ", toolCalls=" + toolCalls
                    + ", escalation=" + (escalation == null ? null : escalation.code()) + "]";
        }
    }

    /** Tokens one call used, the units of usage_daily. */
    record Usage(long inputTokens, long outputTokens) {

        public Usage {
            if (inputTokens < 0 || outputTokens < 0)
                throw new IllegalArgumentException("Token counts are not negative");
        }
    }

    /**
     * A score's data (step 4.6b): today's date in the business's timezone, the business's name, the lead's fields that
     * have a value (a turn's {@code known_fields}) and the recent messages, oldest first (a turn's). Never the client's
     * name or phone number, the source, staff notes, an earlier score or band, or the FAQ. Text and values: never
     * logged.
     */
    record ScoreData(
            LocalDate today,
            String businessName,
            Map<String, JsonNode> leadFields,
            List<ConversationMessage> messages) {

        public ScoreData {
            Objects.requireNonNull(today, "today");
            requireText(businessName, "businessName");
            messages = List.copyOf(messages);
            LinkedHashMap<String, JsonNode> fields = new LinkedHashMap<>();
            leadFields.forEach((name, value) -> {
                requireFieldName(name, "lead field name");
                fields.put(
                        name, Objects.requireNonNull(value, "lead field value").deepCopy());
            });
            leadFields = Collections.unmodifiableMap(fields);
        }

        @Override
        public String toString() {
            return "AiService.ScoreData[leadFields=" + leadFields.keySet() + ", messages=" + messages.size() + "]";
        }
    }

    /**
     * What one score's call sends: the action's idempotency key, the lead, the {@code scoring} prompt's version and its
     * instructions, and the score's data, apart from the instructions (W7). Text and values: never logged.
     */
    record ScoreRequest(String idempotencyKey, UUID leadId, String promptVersion, String instructions, ScoreData data) {

        public ScoreRequest {
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            if (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
                throw new IllegalArgumentException("An action's idempotency key is 1 to 200 characters");
            }
            Objects.requireNonNull(leadId, "leadId");
            requireText(promptVersion, "promptVersion");
            requireText(instructions, "instructions");
            Objects.requireNonNull(data, "data");
        }

        @Override
        public String toString() {
            return "AiService.ScoreRequest[idempotencyKey=" + idempotencyKey + ", leadId=" + leadId + ", promptVersion="
                    + promptVersion + ", data=" + data + "]";
        }
    }

    /**
     * A score's structured output: a whole number from 0 to 100, and 1 to 5 reasons, each once, most important first.
     * Never logged: toString shows the number of reasons only.
     */
    record Score(int score, List<LeadScores.Reason> reasons) {

        public Score {
            if (score < 0 || score > 100) throw new IllegalArgumentException("A score is 0 to 100");
            reasons = List.copyOf(reasons);
            if (reasons.isEmpty() || reasons.size() > 5 || new HashSet<>(reasons).size() != reasons.size()) {
                throw new IllegalArgumentException("A score has 1 to 5 reasons, each once");
            }
        }

        @Override
        public String toString() {
            return "AiService.Score[reasons=" + reasons.size() + "]";
        }
    }

    /** What one call came to. */
    sealed interface Result {}

    /** What one score's call came to (step 4.6b): unusable and failed as a turn's. */
    sealed interface ScoreResult {}

    /** The model answered with a score that has the schema's shape. */
    record Scored(Score score, String model, Usage usage) implements ScoreResult {

        public Scored {
            Objects.requireNonNull(score, "score");
            requireText(model, "model");
            Objects.requireNonNull(usage, "usage");
        }
    }

    /** The model answered with a turn that has the schema's shape. */
    record Answered(Turn turn, String model, Usage usage) implements Result {

        public Answered {
            Objects.requireNonNull(turn, "turn");
            requireText(model, "model");
            Objects.requireNonNull(usage, "usage");
        }
    }

    /**
     * The model answered, but its output failed the schema (a fixed code): one retry, then Needs Human
     * (integration-specs.md section 6). The tokens were still used.
     */
    record Unusable(String code, String model, Usage usage) implements Result, ScoreResult {

        public Unusable {
            requireCode(code);
            requireText(model, "model");
            Objects.requireNonNull(usage, "usage");
        }
    }

    /**
     * The call failed, retryable or permanent (integration-specs.md section 1). Never auth or blocked: the LLM key is
     * Northstar's own platform key, so a rejected key is permanent, as Resend's is.
     */
    record Failed(ActionOutcome.Failed failure) implements Result, ScoreResult {

        public Failed {
            Objects.requireNonNull(failure, "failure");
            if (failure.failureClass() != FailureClass.RETRYABLE && failure.failureClass() != FailureClass.PERMANENT) {
                throw new IllegalArgumentException("A turn fails as retryable or permanent only");
            }
        }
    }

    private static void requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
    }

    private static void requireName(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!NAME.matcher(value).matches()) throw new IllegalArgumentException(name + " must be snake_case");
    }

    private static void requireFieldName(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!FIELD_NAME.matcher(value).matches()) throw new IllegalArgumentException(name + " must be a lead field's");
    }

    private static void requireCode(String code) {
        if (code == null || !CODE.matcher(code).matches()) throw new IllegalArgumentException("A fixed code only");
    }
}
