package com.northstar.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.ai.AiService.AllowedField;
import com.northstar.ai.AiService.Answered;
import com.northstar.ai.AiService.Author;
import com.northstar.ai.AiService.Business;
import com.northstar.ai.AiService.ConversationMessage;
import com.northstar.ai.AiService.EscalationReason;
import com.northstar.ai.AiService.ExtractedField;
import com.northstar.ai.AiService.Failed;
import com.northstar.ai.AiService.FaqEntry;
import com.northstar.ai.AiService.MessageKind;
import com.northstar.ai.AiService.Score;
import com.northstar.ai.AiService.ScoreData;
import com.northstar.ai.AiService.ScoreRequest;
import com.northstar.ai.AiService.ScoreResult;
import com.northstar.ai.AiService.Scored;
import com.northstar.ai.AiService.Tool;
import com.northstar.ai.AiService.ToolCall;
import com.northstar.ai.AiService.Turn;
import com.northstar.ai.AiService.TurnData;
import com.northstar.ai.AiService.TurnRequest;
import com.northstar.ai.AiService.Unusable;
import com.northstar.ai.AiService.Usage;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.LeadScores;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The AiService contract's records on their own (step 4.1a, integration-specs.md section 6): shape checks, copies,
 * the fixed escalation codes, the failure classes a turn may have, and toString showing no text. No Spring.
 */
class AiServiceContractTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SECRET = "SECRET-TEXT-9876";
    private static final LocalDate TODAY = LocalDate.of(2027, 1, 10);
    private static final OffsetDateTime AT = OffsetDateTime.parse("2027-01-10T18:00:00+05:30");
    private static final TurnData NO_DATA = data(List.of(), Map.of(), List.of());

    @Test
    void aRequestKeepsCopiesOfWhatItWasGiven() {
        List<ConversationMessage> messages = new ArrayList<>(List.of(clientSays("hello")));
        Map<String, JsonNode> fields = new LinkedHashMap<>();
        ObjectNode location = JSON.createObjectNode().put("city", "Pune");
        fields.put("location", location);
        ObjectNode schema = objectSchema();
        List<Tool> tools = new ArrayList<>(List.of(new Tool("update_allowed_fields", "Sets fields", schema)));

        TurnRequest request = request(messages, fields, tools);
        messages.add(clientSays("later"));
        fields.put("budget", JSON.getNodeFactory().numberNode(5));
        location.put("city", "Mumbai");
        schema.put("type", "array");
        tools.clear();

        assertThat(request.data().messages()).hasSize(1);
        assertThat(request.data().leadFields()).containsOnlyKeys("location");
        assertThat(request.data().leadFields().get("location").get("city").asString())
                .isEqualTo("Pune");
        assertThat(request.tools())
                .singleElement()
                .satisfies(tool ->
                        assertThat(tool.inputSchema().get("type").asString()).isEqualTo("object"));
        assertThatThrownBy(() -> request.data().messages().add(clientSays("x")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> request.data().leadFields().put("x", location))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aRequestRefusesTheWrongShape() {
        UUID lead = UUID.randomUUID();
        assertThatThrownBy(() -> new TurnRequest(" ", lead, "qualifying", "v1", "Be brief.", NO_DATA, List.of()))
                .as("a blank key")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        new TurnRequest("k".repeat(201), lead, "qualifying", "v1", "Be brief.", NO_DATA, List.of()))
                .as("a key longer than an action's")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new TurnRequest("k".repeat(200), lead, "qualifying", "v1", "Be brief.", NO_DATA, List.of())
                        .idempotencyKey())
                .hasSize(200);
        assertThatThrownBy(() -> new TurnRequest("k", lead, "Qualifying", "v1", "Be brief.", NO_DATA, List.of()))
                .as("a stage that is not snake_case")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TurnRequest("k", lead, "qualifying", "v1", " ", NO_DATA, List.of()))
                .as("no instructions")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> data(
                        List.of(), Map.of("Shoot Date", JSON.getNodeFactory().stringNode("x")), List.of()))
                .as("a lead field name that is not snake_case")
                .isInstanceOf(IllegalArgumentException.class);
        Tool tool = new Tool("get_lead", "Reads the lead", objectSchema());
        assertThatThrownBy(
                        () -> new TurnRequest("k", lead, "qualifying", "v1", "Be brief.", NO_DATA, List.of(tool, tool)))
                .as("a tool offered twice")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Tool("get_lead", "Reads the lead", JSON.createArrayNode()))
                .as("a schema that is not an object")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Business("Studio", null, " ", false, List.of()))
                .as("a turn always has a language")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AllowedField("Shoot Date", objectSchema()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AllowedField("date", JSON.createArrayNode()))
                .as("a format that is not a schema object")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FaqEntry("Where?", " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ConversationMessage(UUID.randomUUID(), null, AT, MessageKind.TEXT, "hi"))
                .isInstanceOf(NullPointerException.class);
        assertThat(new ConversationMessage(UUID.randomUUID(), Author.CLIENT, AT, MessageKind.TEXT, "").text())
                .as("a message without text (media) is empty, not null")
                .isEmpty();
    }

    @Test
    void aConfidenceIsFromZeroToOneWithAtMostTwoDecimals() {
        for (String ok : List.of("0", "0.00", "0.8", "0.85", "1", "1.00", "0.800")) {
            assertThat(field(new BigDecimal(ok)).confidence()).as(ok).isEqualByComparingTo(ok);
        }
        for (String refused : List.of("-0.01", "1.01", "0.805", "2")) {
            assertThatThrownBy(() -> field(new BigDecimal(refused)))
                    .as(refused)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> field(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(
                        () -> new ExtractedField("date", JSON.getNodeFactory().stringNode("x"), BigDecimal.ONE, null))
                .as("a field names the message it came from")
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void aTurnsReplyIsNoneOrOneToAWhatsAppTextsLength() {
        assertThat(new Turn(null, List.of(), List.of(), null).reply()).isNull();
        assertThat(new Turn("x".repeat(4096), List.of(), List.of(), null).reply())
                .hasSize(4096);
        assertThatThrownBy(() -> new Turn("x".repeat(4097), List.of(), List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Turn("  ", List.of(), List.of(), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Turn.NEUTRAL)
                .isEqualTo(new Turn(null, List.of(), List.of(), null))
                .satisfies(turn -> assertThat(turn.escalation()).isNull());
    }

    @Test
    void aToolCallsArgumentsAreAJsonObject() {
        ObjectNode arguments = JSON.createObjectNode().put("stage", "scored");
        ToolCall call = new ToolCall("propose_stage_change", arguments);
        arguments.put("stage", "booked");
        assertThat(call.arguments().get("stage").asString()).as("a copy").isEqualTo("scored");
        assertThatThrownBy(() -> new ToolCall(
                        "propose_stage_change", JSON.getNodeFactory().stringNode("scored")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ToolCall("ProposeStageChange", JSON.createObjectNode()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void escalationReasonsAreTheFixedCodes() {
        assertThat(Arrays.stream(EscalationReason.values()).map(EscalationReason::code))
                .containsExactly(
                        "low_confidence",
                        "complaint",
                        "asked_for_person",
                        "not_in_faq",
                        "out_of_catalogue",
                        "no_open_slot",
                        "negotiation",
                        "payment_problem",
                        "refund_question",
                        "reschedule_or_cancel",
                        "money_question",
                        "other");
        for (EscalationReason reason : EscalationReason.values()) {
            assertThat(EscalationReason.fromCode(reason.code())).isEqualTo(reason);
        }
        assertThatThrownBy(() -> EscalationReason.fromCode("The client seems upset"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTurnFailsAsRetryableOrPermanentOnly() {
        assertThat(new Failed((ActionOutcome.Failed) ActionOutcome.retryable("http_503")))
                .isNotNull();
        assertThat(new Failed((ActionOutcome.Failed) ActionOutcome.permanent("provider_key_rejected")))
                .isNotNull();
        assertThatThrownBy(() -> new Failed((ActionOutcome.Failed) ActionOutcome.auth("token_expired")))
                .as("the LLM key is Northstar's: nothing to reconnect")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Failed((ActionOutcome.Failed) ActionOutcome.blocked("paused")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Unusable("Output was not JSON", "m", new Usage(1, 1)))
                .as("an unusable output has a fixed code")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Usage(-1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Answered(Turn.NEUTRAL, " ", new Usage(0, 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aScoreIsZeroToAHundredWithOneToFiveFixedReasonsEachOnce() {
        assertThat(new Score(0, List.of(LeadScores.Reason.NOT_A_REAL_ENQUIRY)).score())
                .isZero();
        assertThat(new Score(100, List.of(Arrays.copyOf(LeadScores.Reason.values(), 5))).reasons())
                .hasSize(5);
        assertThatThrownBy(() -> new Score(101, List.of(LeadScores.Reason.ENGAGED)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Score(-1, List.of(LeadScores.Reason.ENGAGED)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Score(50, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Score(50, List.of(Arrays.copyOf(LeadScores.Reason.values(), 6))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Score(50, List.of(LeadScores.Reason.ENGAGED, LeadScores.Reason.ENGAGED)))
                .as("each reason once")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Arrays.stream(LeadScores.Reason.values()).map(LeadScores.Reason::code))
                .as("the scoring prompt's list, in its order (approved 18 Dec 2026)")
                .containsExactly(
                        "clear_needs",
                        "vague_needs",
                        "ready_to_book",
                        "just_browsing",
                        "engaged",
                        "disengaged",
                        "comparing_providers",
                        "suspicious_content",
                        "not_a_real_enquiry");
        assertThatThrownBy(() -> LeadScores.Reason.fromCode("very_keen"))
                .as("an adapter treats it as output that fails the schema")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Scored(new Score(50, List.of(LeadScores.Reason.ENGAGED)), " ", new Usage(0, 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat((ScoreResult) new Unusable("score_invalid", "m", new Usage(1, 1)))
                .isNotNull();
        assertThat((ScoreResult) new Failed((ActionOutcome.Failed) ActionOutcome.retryable("http_503")))
                .isNotNull();
    }

    @Test
    void aScoreRequestSendsNoContactAndShowsNoText() {
        ScoreRequest request = new ScoreRequest(
                "step:entry:0:score_lead",
                UUID.randomUUID(),
                "scoring/1",
                "Instructions " + SECRET,
                new ScoreData(
                        TODAY,
                        "Name " + SECRET,
                        Map.of("location", JSON.getNodeFactory().stringNode(SECRET)),
                        List.of(new ConversationMessage(
                                UUID.randomUUID(), Author.CLIENT, AT, MessageKind.TEXT, SECRET))));
        Score score = new Score(88, List.of(LeadScores.Reason.SUSPICIOUS_CONTENT));

        assertThat(List.of(request.toString(), request.data().toString(), score.toString()))
                .allSatisfy(text -> assertThat(text).doesNotContain(SECRET, "suspicious_content"));
        assertThat(score.toString()).doesNotContain("88");
        assertThat(Arrays.stream(ScoreData.class.getRecordComponents()).map(component -> component.getName()))
                .as("never the client's name or phone, the source, notes, an earlier score or band, or the FAQ")
                .containsExactly("today", "businessName", "leadFields", "messages");
        assertThatThrownBy(() -> new ScoreData(
                        TODAY, "Fixture", Map.of("Budget", JSON.getNodeFactory().numberNode(1)), List.of()))
                .as("only a lead field's name")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScoreData(TODAY, " ", Map.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScoreRequest("", UUID.randomUUID(), "scoring/1", "x", request.data()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toStringShowsNoText() {
        UUID message = UUID.randomUUID();
        TurnRequest request = new TurnRequest(
                "step:entry:0:qualify",
                UUID.randomUUID(),
                "qualifying",
                "v1",
                "Instructions " + SECRET,
                new TurnData(
                        TODAY,
                        new Business("Name " + SECRET, "Tone " + SECRET, "Language " + SECRET, false, List.of(SECRET)),
                        List.of(new FaqEntry("Q " + SECRET, "A " + SECRET)),
                        Map.of("location", JSON.getNodeFactory().stringNode(SECRET)),
                        List.of("location"),
                        List.of(new AllowedField("location", objectSchema())),
                        List.of(new ConversationMessage(message, Author.CLIENT, AT, MessageKind.TEXT, SECRET))),
                List.of(new Tool("get_lead", "Tool " + SECRET, objectSchema())));
        Turn turn = new Turn(
                "Reply " + SECRET,
                List.of(new ExtractedField(
                        "location", JSON.getNodeFactory().stringNode(SECRET), new BigDecimal("0.9"), message)),
                List.of(new ToolCall(
                        "update_allowed_fields", JSON.createObjectNode().put("location", SECRET))),
                EscalationReason.COMPLAINT);
        Answered answered = new Answered(turn, "model-x", new Usage(10, 2));

        for (Object record : List.<Object>of(
                request,
                turn,
                answered,
                request.data(),
                request.data().business(),
                request.data().faq().getFirst(),
                request.data().messages().getFirst())) {
            assertThat(record.toString()).as(record.getClass().getSimpleName()).doesNotContain(SECRET);
        }
        assertThat(request.toString())
                .contains("qualifying", "location", "get_lead", "messages=1")
                .doesNotContain("Instructions");
        assertThat(answered.toString()).contains("complaint", "location", "0.9", "update_allowed_fields", "model-x");
    }

    private static TurnRequest request(
            List<ConversationMessage> messages, Map<String, JsonNode> fields, List<Tool> tools) {
        return new TurnRequest(
                "step:entry:0:qualify",
                UUID.randomUUID(),
                "qualifying",
                "v1",
                "Be brief.",
                data(List.of(), fields, messages),
                tools);
    }

    private static TurnData data(List<FaqEntry> faq, Map<String, JsonNode> fields, List<ConversationMessage> messages) {
        return new TurnData(
                TODAY,
                new Business("Fixture studio", null, "English", false, List.of()),
                faq,
                fields,
                List.of(),
                List.of(),
                messages);
    }

    private static ConversationMessage clientSays(String text) {
        return new ConversationMessage(UUID.randomUUID(), Author.CLIENT, AT, MessageKind.TEXT, text);
    }

    @Test
    void aFieldIsALeadFieldOrABusinessRequirement() {
        // Step 4.2: requirements.<key> (workflow-spec.md section 7), with the key in stage-key form.
        for (String name : List.of("service", "budget", "requirements.car", "requirements.a" + "b".repeat(49))) {
            assertThat(new ExtractedField(
                                    name, JSON.getNodeFactory().stringNode("x"), BigDecimal.ONE, UUID.randomUUID())
                            .name())
                    .isEqualTo(name);
        }
        for (String name : List.of(
                "requirements.",
                "requirements.Car",
                "requirements.1car",
                "requirements.car.make",
                "notes.car",
                "requirements.a" + "b".repeat(50),
                "Service")) {
            assertThatThrownBy(() -> new ExtractedField(
                            name, JSON.getNodeFactory().stringNode("x"), BigDecimal.ONE, UUID.randomUUID()))
                    .as(name)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new Tool("requirements.car", "A tool", objectSchema()))
                .as("a tool's name is snake_case only")
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ExtractedField field(BigDecimal confidence) {
        return new ExtractedField(
                "shoot_date", JSON.getNodeFactory().stringNode("2027-01-10"), confidence, UUID.randomUUID());
    }

    private static ObjectNode objectSchema() {
        return JSON.createObjectNode().put("type", "object");
    }
}
