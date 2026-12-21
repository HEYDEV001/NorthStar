package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.ai.AiService.ExtractedField;
import com.northstar.ai.AiService.Turn;
import com.northstar.ai.AiService.TurnRequest;
import com.northstar.ai.AiTurns;
import com.northstar.fakes.FakeAiService;
import com.northstar.jobs.SystemScope;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.HoldingMessages;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The language of a turn (step 4.5c, W5; workflow-spec.md section 11, How step 4.5c chooses the language), against the
 * real database with RLS on, through the engine's own jobs and the action executor, with the fake {@code AiService}:
 * what the model is told with the setting off and on, its Hindi and Hinglish answers used like any other, the amount
 * check reading them, and field values only in English letters. The model itself chooses the language, so its answers
 * here are scripted. The setting's endpoint is {@code ReplyLanguageApiTests}', the holding message
 * {@code HoldingMessageTests}'.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class ReplyLanguageTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String CONFIG = """
            {"schema_version": 1, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying", "step": "qualify",
                "params": {"required_fields": ["service", "location", "date"]},
                "exits": [{"to": "scored", "on": "ai.fields_extracted", "if": {"all_required_fields": true}}]},
               {"key": "scored", "name": "Scored"},
               {"key": "needs_human"}
             ]}""";

    private static final String RULE =
            "If `reply_in_client_language` is true and the client writes in Hindi, or in Hindi in English letters, reply"
                    + " the same way. For any other language, use the business's language.";

    private static final String DEVANAGARI = "मुझे मुंबई में शादी का शूट चाहिए";
    private static final String HINGLISH = "mujhe Mumbai mein shaadi ka shoot chahiye";
    private static final String TAMIL = "எனக்கு ஒரு திருமண ஷூட் வேண்டும்";

    private final EngineEvents events;
    private final FakeAiService ai;
    private final ProcessEngineEventHandler engineJob;
    private final ExecuteActionHandler actionJob;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    ReplyLanguageTests(
            @Autowired EngineEvents events,
            @Autowired FakeAiService ai,
            @Autowired ProcessEngineEventHandler engineJob,
            @Autowired ExecuteActionHandler actionJob,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.events = events;
        this.ai = ai;
        this.engineJob = engineJob;
        this.actionJob = actionJob;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    // What the model is told

    @Test
    void W5_offByDefaultTheModelIsToldTheBusinesssLanguageOnly() {
        Lead lead = lead(null);
        client(lead, DEVANAGARI);
        ai.script(lead.id(), reply("Where will it be?"));
        run(lead);

        TurnRequest request = asked(lead);
        JsonNode business = business(request);
        assertThat(business.get("reply_in_client_language").booleanValue())
                .as("a new business has not turned it on")
                .isFalse();
        assertThat(business.get("language").stringValue()).isEqualTo("English");
        assertThat(request.promptVersion()).isEqualTo("qualifying/2");
        assertThat(aiMessages(lead)).containsExactly("Where will it be?|queued");
    }

    @Test
    void W5_onTheModelIsToldSoWhateverTheClientWritesInAndItsReplyGoesAsWritten() {
        record Case(String said, String replied) {}
        String instructions = null;
        for (Case example : List.of(
                new Case(DEVANAGARI, "ज़रूर! शूट किस तारीख को है?"),
                new Case(HINGLISH, "Zaroor! Shoot kis date ko hai?"),
                new Case(TAMIL, "Sure! Which date is the shoot?"))) {
            Lead lead = lead(true);
            UUID message = client(lead, example.said());
            ai.script(
                    lead.id(),
                    reply(
                            example.replied(),
                            field("service", "Wedding shoot", message),
                            field("location", "Mumbai", message)));
            run(lead);

            TurnRequest request = asked(lead);
            JsonNode document = JSON.readTree(TurnDocument.write(request.data()));
            assertThat(document.get("business").get("reply_in_client_language").booleanValue())
                    .as(example.said())
                    .isTrue();
            assertThat(document.get("business").get("language").stringValue())
                    .as("the business's own, for any other language")
                    .isEqualTo("English");
            assertThat(document.get("conversation").get(0).get("text").stringValue())
                    .as("the client's words, as written")
                    .isEqualTo(example.said());
            assertThat(request.instructions()).contains(RULE);
            if (instructions != null) {
                assertThat(request.instructions())
                        .as("the same instructions every time")
                        .isEqualTo(instructions);
            }
            instructions = request.instructions();

            assertThat(aiMessages(lead)).containsExactly(example.replied() + "|queued");
            assertThat(fields(lead)).as("extraction still structured").isEqualTo("Wedding shoot|Mumbai|");
        }
    }

    @Test
    void W5_theQuestionsAreAnsweredInHindiAndTheLeadMovesOnAsInEnglish() {
        Lead lead = lead(true);
        UUID first = client(lead, DEVANAGARI);
        ai.script(
                lead.id(),
                reply(
                        "शूट किस तारीख को है?",
                        field("service", "Wedding shoot", first),
                        field("location", "Mumbai", first)));
        run(lead);
        UUID second = client(lead, "५ फरवरी २०२७");
        ai.script(lead.id(), reply(null, field("date", "2027-02-05", second)));
        run(lead);

        assertThat(fields(lead)).isEqualTo("Wedding shoot|Mumbai|2027-02-05");
        assertThat(stage(lead)).isEqualTo("scored");
    }

    // The amount check

    @Test
    void W5_anAmountInAHindiOrHinglishReplyIsNeverSentAndTheHandOverIsInHindi() {
        for (String amount : List.of(
                "यह पचास हज़ार में होगा", "कीमत ५०,००० रुपये है", "Yeh 50 hazaar mein ho jayega", "Bas 500 rupaye")) {
            Lead lead = lead(true);
            client(lead, DEVANAGARI);
            ai.script(lead.id(), reply(amount), reply(amount));
            UUID turn = lastTurn(lead);
            run(lead);
            assertThat(state(turn)).as(amount).isEqualTo("pending|1|" + AiTurns.REPLY_STATES_AMOUNT + "|");
            assertThat(aiMessages(lead)).as(amount).isEmpty();
            run(lead);

            assertThat(state(turn)).as(amount).isEqualTo("failed|2|" + AiTurns.REPLY_STATES_AMOUNT + "|");
            assertThat(stage(lead)).isEqualTo("needs_human");
            assertThat(aiMessages(lead)).as(amount).isEmpty();
            assertThat(admin.sql("""
                                    select body from northstar.messages
                                    where lead_id = :lead and sender_type = 'system'""")
                            .param("lead", lead.id())
                            .query(String.class)
                            .list())
                    .containsExactly(HoldingMessages.HINDI);
        }
    }

    // Field values

    @Test
    void W5_aFieldValueInAnotherScriptIsRefusedAndTheNextAnswerInEnglishLettersIsUsed() {
        for (Boolean setting : new Boolean[] {null, true}) {
            Lead lead = lead(setting);
            UUID message = client(lead, DEVANAGARI);
            ai.script(
                    lead.id(),
                    reply("Test question", field("location", "मुंबई", message)),
                    reply("Test question", field("location", "Mumbai", message)));
            UUID turn = lastTurn(lead);
            run(lead);
            assertThat(state(turn)).isEqualTo("pending|1|" + AiTurns.TOOL_REFUSED + "|");
            assertThat(fields(lead)).as("nothing of it is used").isEqualTo("||");
            assertThat(admin.sql("""
                                    select name || '|' || outcome || '|' || code from northstar.ai_tool_calls
                                    where action_id = :id""").param("id", turn).query(String.class).list())
                    .containsExactly("location|refused|" + AiTurns.FIELD_VALUE_INVALID);

            run(lead);
            assertThat(state(turn)).isEqualTo("succeeded|2||answered");
            assertThat(fields(lead)).isEqualTo("|Mumbai|");
        }
    }

    @Test
    void W5_aTextValueHasNoLettersButLatinOnes() {
        for (String field : List.of("service", "location", "requirements.car")) {
            for (String allowed : List.of(
                    "Wedding shoot",
                    "Café São Paulo",
                    "Taj Lands End, Mumbai (19.04294, 72.81924)",
                    "3 days\nand 2 nights",
                    "10 µm & ₹ 🎥",
                    "  x")) {
                assertThat(accepts(field, allowed)).as(field + ": " + allowed).isTrue();
            }
            for (String refused : List.of("मुंबई", "Mumbai मुंबई", "மும்பை", "Москва", "東京", " \n\t", "")) {
                assertThat(accepts(field, refused)).as(field + ": " + refused).isFalse();
            }
        }
    }

    // Logs

    @Test
    void logsNeverHoldAWordOfEither(CapturedOutput output) {
        Lead lead = lead(true);
        client(lead, "गुप्त संदेश");
        ai.script(lead.id(), reply("गुप्त जवाब"));
        run(lead);
        assertThat(aiMessages(lead)).containsExactly("गुप्त जवाब|queued");
        assertThat(output.getOut()).contains(lead.id().toString()).doesNotContain("गुप्त");
    }

    // Fixtures

    private record Lead(UUID tenant, UUID id, UUID contact, UUID conversation) {}

    /** A lead in New of a business in automatic mode with no locale; {@code setting} null: never set. */
    private Lead lead(Boolean setting) {
        UUID tenant = data.member("admin").tenantId();
        data.approvalMode(tenant, false);
        if (setting != null) {
            admin.sql("update northstar.tenants set reply_in_client_language = :on where id = :id")
                    .param("on", setting)
                    .param("id", tenant)
                    .update();
        }
        UUID version = data.workflow(tenant, CONFIG).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        UUID id = data.lead(tenant, version, contact, conversation, null);
        admin.sql("update northstar.leads set stage_entry_id = gen_random_uuid() where id = :id")
                .param("id", id)
                .update();
        return new Lead(tenant, id, contact, conversation);
    }

    /** The client writes, and the engine processes it: returns the message. */
    private UUID client(Lead lead, String text) {
        UUID message = admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, direction, sender_type, provider_message_id, type, body, sent_at,
                           created_at)
                        values (:t, :c, 'in', 'contact', :wamid, 'text', :body, now(), clock_timestamp())
                        returning id""")
                .param("t", lead.tenant())
                .param("c", lead.conversation())
                .param("wamid", "wamid.TEST" + UUID.randomUUID())
                .param("body", text)
                .query(UUID.class)
                .single();
        admin.sql("""
                        update northstar.conversations set last_inbound_at = now(), last_contact_message_at = now()
                        where id = :id""").param("id", lead.conversation()).update();
        SystemScope.call(lead.tenant(), () -> {
            transactions.executeWithoutResult(status -> events.recordMessageReceived(new EngineEvents.MessageReceived(
                    "wamid.EVENT" + UUID.randomUUID(),
                    lead.id(),
                    EngineEvents.LeadOutcome.JOINED,
                    UUID.randomUUID(),
                    lead.contact(),
                    lead.conversation(),
                    message,
                    "text",
                    Instant.now())));
            return null;
        });
        settle(lead);
        return message;
    }

    private void settle(Lead lead) {
        for (int round = 0; round < 20; round++) {
            List<UUID> waiting =
                    admin.sql("""
                            select id from northstar.events
                            where lead_id = :lead and processed_at is null order by received_at, id""").param("lead", lead.id()).query(UUID.class).list();
            if (waiting.isEmpty()) return;
            waiting.forEach(event -> engineJob.run(new ProcessEngineEvent(lead.tenant(), event)));
        }
    }

    private UUID lastTurn(Lead lead) {
        return admin.sql("""
                        select id from northstar.actions where lead_id = :lead and type = 'ai.turn'
                        order by created_at desc, id desc limit 1""").param("lead", lead.id()).query(UUID.class).single();
    }

    /** Runs the lead's latest turn now, ahead of its wait, then the engine on what it recorded. */
    private void run(Lead lead) {
        UUID turn = lastTurn(lead);
        admin.sql("update northstar.actions set next_attempt_at = now() where id = :id and status = 'pending'")
                .param("id", turn)
                .update();
        actionJob.run(new ExecuteAction(lead.tenant(), turn));
        settle(lead);
    }

    /** status|attempts|last error code|the result's outcome. */
    private String state(UUID turn) {
        return admin.sql("""
                        select status || '|' || attempts || '|' || coalesce(last_error_code, '') || '|'
                               || coalesce(result ->> 'outcome', '')
                        from northstar.actions where id = :id""").param("id", turn).query(String.class).single();
    }

    private String stage(Lead lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead.id())
                .query(String.class)
                .single();
    }

    /** The AI's messages to the client, oldest first: text|status. */
    private List<String> aiMessages(Lead lead) {
        return admin.sql("""
                        select body || '|' || status from northstar.messages
                        where lead_id = :lead and sender_type = 'ai' order by created_at, id""").param("lead", lead.id()).query(String.class).list();
    }

    /** service|location|date. */
    private String fields(Lead lead) {
        return admin.sql("""
                        select coalesce(service, '') || '|' || coalesce(location, '') || '|'
                               || coalesce(event_date::text, '')
                        from northstar.leads where id = :id""").param("id", lead.id()).query(String.class).single();
    }

    private TurnRequest asked(Lead lead) {
        return ai.callsFor(lead.id()).getLast().request();
    }

    private static JsonNode business(TurnRequest request) {
        return JSON.readTree(TurnDocument.write(request.data())).get("business");
    }

    private static boolean accepts(String field, String value) {
        return FieldRules.rule(field)
                .orElseThrow()
                .accepts(JSON.getNodeFactory().stringNode(value));
    }

    private static Turn reply(String text, ExtractedField... fields) {
        return new Turn(text, List.of(fields), List.of(), null);
    }

    private static ExtractedField field(String name, String value, UUID source) {
        return new ExtractedField(name, JSON.getNodeFactory().stringNode(value), new BigDecimal("0.95"), source);
    }
}
