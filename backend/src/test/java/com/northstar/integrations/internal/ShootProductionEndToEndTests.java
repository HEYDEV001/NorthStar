package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.TestcontainersConfiguration.WhatsAppTestSecrets;
import com.northstar.ai.AiService;
import com.northstar.api.LogContext;
import com.northstar.fakes.FakeAiService;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.FakeClock;
import com.northstar.fakes.WebhookDelivery;
import com.northstar.fakes.WebhookScript;
import com.northstar.fakes.WhatsAppPayloads;
import com.northstar.integrations.internal.WhatsAppNumberConnector.Request;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.workflow.LeadScores;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.FireTimer;
import com.northstar.workflow.internal.FireTimerHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import com.northstar.workflow.internal.RecordingActionAlerts;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The default shoot_production template end to end (step 3.12, backend-roadmap.md Phase 3's gate; workflow-spec.md
 * sections 14 and 17), on its latest revision (1), as a business runs it: created through the API, a number connected
 * as the Phase 2 gate does, the workflow created from the template and published unchanged, the client writing through
 * signed webhooks, and every job the run queues for the business run as the worker would, with the app's own step
 * executors ({@code score}: revision 1 has no filter rule, and since step 4.6b the fake AI scores the lead) and
 * the fake Cloud API. A timer's job runs ahead of its time; one due
 * in quiet hours moves to their end and fires when run again (P22).
 *
 * <p>The AI (step 4.4c) is the fake {@code AiService}, scripted per lead: each client message in Qualifying starts a
 * turn, run here ahead of its 8 seconds, and the fake's answers take the lead to Scored. The forced failure of the gate is the
 * admin's edit of the business's copy (a follow-up's test text) whose send the fake Cloud API refuses for good. Texts
 * are neutral test values.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
class ShootProductionEndToEndTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A test minimum budget's reason, the business's own words. */
    private static final String MINIMUM_BUDGET_REASON = "Test minimum budget";

    private static final String REQUEST_ID = "shoot-production-e2e";
    private static final String NUDGE = "Test nudge";

    /** The jobs a run queues for its business, each run here as the worker would; timers are fired one by one. */
    private static final List<Class<?>> DRAINED =
            List.of(ProcessWhatsAppWebhook.class, ProcessEngineEvent.class, ExecuteAction.class);

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final WebhookScript script;
    private final FakeWhatsAppSender whatsApp;
    private final ProcessWhatsAppWebhookHandler inboundJob;
    private final ProcessEngineEventHandler engineJob;
    private final FireTimerHandler timerJob;
    private final ExecuteActionHandler actionJob;
    private final WhatsAppNumberConnector connector;
    private final RecordingActionAlerts alerts;
    private final FakeAiService ai;
    private final TestData data;
    private final JdbcClient admin;
    private final Set<UUID> ran = new HashSet<>();

    ShootProductionEndToEndTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired WhatsAppTestSecrets secrets,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired ProcessWhatsAppWebhookHandler inboundJob,
            @Autowired ProcessEngineEventHandler engineJob,
            @Autowired FireTimerHandler timerJob,
            @Autowired ExecuteActionHandler actionJob,
            @Autowired JdbcClient jdbc,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired TenantDirectory tenants,
            @Autowired AuditTrail audit,
            @Autowired CredentialStore credentials,
            @Autowired RecordingActionAlerts alerts,
            @Autowired FakeAiService ai,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.script = new WebhookScript(secrets.signer(), new FakeClock(Instant.now()));
        this.whatsApp = whatsApp;
        this.inboundJob = inboundJob;
        this.engineJob = engineJob;
        this.timerJob = timerJob;
        this.actionJob = actionJob;
        // The app's own credential store, never closed here: the connector is the 2.11 gate's, until Embedded Signup.
        this.connector = new WhatsAppNumberConnector(jdbc, transactionManager, tenants, audit, credentials);
        this.alerts = alerts;
        this.ai = ai;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void aLeadRunsTheTemplateFromItsFirstMessageToScored() {
        Business shop = business();
        String phone = phone();

        // The first message, delivered twice by Meta, opens one lead and moves it New → Qualifying, whose qualify step
        // opens the AI's conversation: the message starts one turn, 8 seconds after it.
        WhatsAppPayloads.Inbound first = message(shop, phone, "Hi");
        for (WebhookDelivery delivery : script.twice(first.json(), Duration.ofSeconds(30))) {
            assertThat(webhook(delivery)).hasStatusOk();
        }
        drain(shop);
        assertThat(count(
                        "select count(*) from northstar.events where dedupe_key = 'message.received:' || :id",
                        first.wamid()))
                .as("P1: one event for a message delivered twice")
                .isEqualTo(1);
        UUID lead = openLead(shop, phone);
        JsonNode read = lead(shop, lead);
        assertThat(read.get("stage").stringValue()).isEqualTo("qualifying");
        assertThat(read.get("workflowVersionId").stringValue())
                .isEqualTo(shop.version1().toString());
        assertThat(read.get("origin").stringValue()).isEqualTo("direct");
        assertThat(read.get("openTimers")).hasSize(1);
        assertThat(read.get("openTimers").get(0).get("type").stringValue()).isEqualTo("follow_up");
        assertThat(turns(lead))
                .as("one turn for the message, waiting its 8 seconds")
                .containsExactly("pending|");

        // The AI greets and asks; its reply goes out as the AI's message, for the lead.
        ai.script(lead, reply("Test question"));
        runTurns(shop, lead);
        assertThat(turns(lead)).containsExactly("succeeded|answered");
        assertThat(aiMessages(lead)).containsExactly("Test question|sent");
        assertThat(whatsApp.sent())
                .filteredOn(sent -> sent.tenantId().equals(shop.tenant()))
                .hasSize(1);

        // No reply: revision 1's two follow-ups fire and send nothing, visibly; the lead stays.
        UUID firstAttempt = openTimer(lead);
        fire(shop, firstAttempt);
        UUID secondAttempt = openTimer(lead);
        fire(shop, secondAttempt);
        assertThat(openTimers(lead))
                .as("two attempts and no after_last: nothing more")
                .isEmpty();
        assertThat(timer(firstAttempt)).isEqualTo("follow_up|1|done|message_missing");
        assertThat(timer(secondAttempt)).isEqualTo("follow_up|2|done|message_missing");
        assertThat(whatsApp.sent())
                .as("only the AI's reply")
                .filteredOn(sent -> sent.tenantId().equals(shop.tenant()))
                .hasSize(1);
        assertThat(attention(shop, "unsent_follow_up"))
                .containsExactlyInAnyOrder(
                        "unsent_follow_up|" + secondAttempt + "|acknowledge|" + lead + "|qualifying",
                        "unsent_follow_up|" + firstAttempt + "|acknowledge|" + lead + "|qualifying");
        assertThat(stageOf(shop, lead)).isEqualTo("qualifying");

        // The client's reply starts the follow-ups again, and the AI takes four of the five required fields from it.
        inbound(shop, phone, "Sorry, I was away");
        drain(shop);
        UUID restarted = openTimer(lead);
        assertThat(timer(restarted)).isEqualTo("follow_up|1|scheduled|");
        UUID away = latestClientMessage(lead);
        ai.script(
                lead,
                new AiService.Turn(
                        "Test question two",
                        List.of(
                                field("service", JSON.getNodeFactory().stringNode("Product shoot"), away),
                                field("date", JSON.getNodeFactory().stringNode("2099-03-14"), away),
                                field("time", JSON.getNodeFactory().stringNode("10:30"), away),
                                field("location", JSON.getNodeFactory().stringNode("Test studio"), away)),
                        List.of(),
                        null));
        runTurns(shop, lead);
        assertThat(stageOf(shop, lead)).as("the budget is still missing").isEqualTo("qualifying");
        assertThat(aiMessages(lead)).containsExactly("Test question|sent", "Test question two|sent");

        // A take over sends the lead to Needs Human and cancels them; the hand back returns it, scheduling nothing and
        // replaying no turn.
        UUID conversation =
                UUID.fromString(lead(shop, lead).get("conversationId").stringValue());
        assertThat(call(HttpMethod.POST, "/api/v1/conversations/" + conversation + "/take-over", shop.owner(), null))
                .hasStatusOk();
        drain(shop);
        assertThat(stageOf(shop, lead)).isEqualTo("needs_human");
        assertThat(timer(restarted)).startsWith("follow_up|1|cancelled|");
        assertThat(call(HttpMethod.POST, "/api/v1/conversations/" + conversation + "/hand-back", shop.owner(), null))
                .hasStatusOk();
        drain(shop);
        assertThat(stageOf(shop, lead)).isEqualTo("qualifying");
        assertThat(openTimers(lead)).as("a hand back schedules nothing again").isEmpty();
        assertThat(turns(lead)).hasSize(2);

        // The client gives the budget; the AI's answer completes the required fields, needs no reply, and moves the
        // lead.
        inbound(shop, phone, "Test budget answer");
        drain(shop);
        UUID budget = latestClientMessage(lead);
        ai.script(
                lead,
                new AiService.Turn(
                        null,
                        List.of(field("budget", JSON.getNodeFactory().numberNode(5_000_000L), budget)),
                        List.of(),
                        null));
        // Step 4.6b: Scored's score step scores the lead.
        ai.scriptScore(
                lead, new AiService.Score(82, List.of(LeadScores.Reason.CLEAR_NEEDS, LeadScores.Reason.READY_TO_BOOK)));
        runTurns(shop, lead);

        read = lead(shop, lead);
        assertThat(read.get("stage").stringValue()).isEqualTo("scored");
        assertThat(read.get("stageName").stringValue()).isEqualTo("Scored");
        assertThat(read.get("closedAt").isNull()).isTrue();
        assertThat(read.get("openTimers")).as("Scored has no timers").isEmpty();
        assertThat(admin.sql("""
                        select service || '|' || event_date || '|' || to_char(event_time, 'HH24:MI') || '|' || location
                               || '|' || budget_paise
                        from northstar.leads where id = :id""").param("id", lead).query(String.class).single())
                .isEqualTo("Product shoot|2099-03-14|10:30|Test studio|5000000");
        assertThat(stageChanges(shop, lead))
                .containsExactly(
                        "created|contact|>new",
                        "exit|contact|new>qualifying",
                        "needs_human|staff|qualifying>needs_human",
                        "hand_back|staff|needs_human>qualifying",
                        "exit|ai|qualifying>scored");
        assertThat(steps(lead))
                .as("the app's own executors: qualify opens the conversation; score has no filter rule to run and"
                        + " finishes once its score is used; the hand back runs none again")
                .containsExactly("qualify|finished|", "score|finished|");
        assertThat(read.get("junkRule").isNull()).isTrue();
        assertThat(read.get("score").intValue()).isEqualTo(82);
        assertThat(read.get("band").stringValue())
                .as("at or above the template's hot 75")
                .isEqualTo("hot");
        assertThat(read.get("scoreReasons").toString()).isEqualTo("[\"clear_needs\",\"ready_to_book\"]");
        assertThat(scoreHistory(lead)).containsExactly("82|hot|[\"clear_needs\", \"ready_to_book\"]|scoring/1");
        assertThat(ai.scoreCallsFor(lead)).singleElement().satisfies(call -> {
            assertThat(call.source()).isEqualTo(FakeAiService.Source.SCRIPTED);
            assertThat(call.request().promptVersion()).isEqualTo("scoring/1");
            assertThat(call.request().data().leadFields())
                    .as("the lead's fields only: never its contact, source, notes or an earlier score")
                    .containsOnlyKeys("service", "date", "time", "location", "budget");
            assertThat(call.request().data().messages()).isNotEmpty();
        });
        assertThat(aiMessages(lead)).as("the score is sent to no one").hasSize(2);
        assertThat(turns(lead)).containsExactly("succeeded|answered", "succeeded|answered", "succeeded|answered");
        assertThat(aiMessages(lead)).as("the last turn sent nothing").hasSize(2);
        assertThat(ai.callsFor(lead)).hasSize(3);
        assertThat(ai.unscriptedCalls())
                .noneMatch(call -> call.request().leadId().equals(lead));
        assertThat(queuedLeft(shop)).as("every job the run queued was run").isEmpty();
    }

    @Test
    void W36_aForcedFailureAfterTheAdminsEditAppearsInTheFailedActionsApi() {
        Business shop = business();
        String phone = phone();
        inbound(shop, phone, "Hi");
        drain(shop);
        UUID lead = openLead(shop, phone);
        UUID onVersion1 = openTimer(lead);

        // The admin edits the business's copy as onboarding will: format v2, the follow-up gains a test text.
        JsonNode workflow = json(call(HttpMethod.GET, "/api/v1/workflows/" + shop.workflow(), shop.owner(), null), 200);
        String edited = withFollowUpText(workflow.get("draft"));
        JsonNode saved = json(
                call(HttpMethod.PUT, "/api/v1/workflows/" + shop.workflow() + "/draft", shop.owner(), edited), 200);
        JsonNode version2 = json(
                call(
                        HttpMethod.POST,
                        "/api/v1/workflows/" + shop.workflow() + "/publish",
                        shop.owner(),
                        "{\"draftHash\": \"" + saved.get("draftHash").stringValue() + "\"}"),
                201);
        assertThat(version2.get("version").intValue()).isEqualTo(2);
        assertThat(lead(shop, lead).get("workflowVersionId").stringValue())
                .as("W36: the lead in progress stays on version 1")
                .isEqualTo(shop.version1().toString());
        assertThat(timer(onVersion1)).isEqualTo("follow_up|1|scheduled|");

        // Until the admin migrates it to the current version.
        JsonNode migration = json(
                call(
                        HttpMethod.POST,
                        "/api/v1/workflows/" + shop.workflow() + "/migrations",
                        shop.owner(),
                        "{\"targetVersion\": 2, \"leadIds\": [\"" + lead + "\"]}"),
                200);
        assertThat(migration.get("leads").get(0).get("outcome").stringValue()).isEqualTo("migrated");
        drain(shop);
        JsonNode read = lead(shop, lead);
        assertThat(read.get("workflowVersionId").stringValue())
                .isEqualTo(version2.get("id").stringValue());
        assertThat(read.get("stage").stringValue()).isEqualTo("qualifying");
        assertThat(timer(onVersion1)).startsWith("follow_up|1|cancelled|");

        // The new entry's follow-up fires and queues its text; Meta refuses it for good.
        UUID followUp = openTimer(lead);
        fire(shop, followUp, ProcessEngineEvent.class);
        UUID send = admin.sql("select id from northstar.actions where timer_id = :timer")
                .param("timer", followUp)
                .query(UUID.class)
                .single();
        UUID message = admin.sql("select cast(payload ->> 'messageId' as uuid) from northstar.actions where id = :id")
                .param("id", send)
                .query(UUID.class)
                .single();
        whatsApp.provider()
                .script(FakeWhatsAppSender.key(message), new FakeCall.Fail(MetaErrors.classify(400, 131026, null)));
        drain(shop);

        assertThat(whatsApp.sent(message)).isEmpty();
        assertThat(admin.sql(
                                "select status || '|' || coalesce(last_error_code, '') from northstar.actions where id = :id")
                        .param("id", send)
                        .query(String.class)
                        .single())
                .isEqualTo("failed|recipient_unreachable");
        assertThat(alerts.of(send))
                .as("the final-failure alert (logged as action.failed by the app; recorded in tests)")
                .containsExactly("failed|" + send + "|1|permanent|recipient_unreachable");

        JsonNode item = item(shop, "failed_action", send);
        assertThat(item.get("resolution").stringValue())
                .as("a follow-up's send is outside a step: acknowledged, never retried")
                .isEqualTo("acknowledge");
        assertThat(item.get("lead").get("id").stringValue()).isEqualTo(lead.toString());
        assertThat(item.get("lead").get("stage").stringValue()).isEqualTo("qualifying");
        assertThat(item.get("detail").get("type").stringValue()).isEqualTo("whatsapp.send");
        assertThat(item.get("detail").get("errorClass").stringValue()).isEqualTo("permanent");
        assertThat(item.get("detail").get("errorCode").stringValue()).isEqualTo("recipient_unreachable");

        assertThat(call(
                        HttpMethod.POST,
                        "/api/v1/attention/failed_action/" + send + "/acknowledge",
                        shop.owner(),
                        null))
                .hasStatusOk();
        assertThat(attention(shop, "failed_action"))
                .as("acknowledged, it leaves the list")
                .isEmpty();
        assertThat(stageOf(shop, lead)).as("a failed send never moves the lead").isEqualTo("qualifying");
        assertThat(queuedLeft(shop)).isEmpty();
    }

    @Test
    void W32_anOptOutCancelsTheFollowUpsAndNothingMoreIsSentOrMoved() {
        Business shop = business();
        String phone = phone();
        inbound(shop, phone, "Hi");
        drain(shop);
        UUID lead = openLead(shop, phone);
        UUID followUp = openTimer(lead);

        inbound(shop, phone, "STOP");
        drain(shop);

        assertThat(timer(followUp)).startsWith("follow_up|1|cancelled|");
        JsonNode read = lead(shop, lead);
        assertThat(read.get("stage").stringValue())
                .as("an opt-out never changes the stage")
                .isEqualTo("qualifying");
        assertThat(read.get("openTimers")).isEmpty();
        assertThat(read.get("contact").get("consentState").stringValue()).isEqualTo("opted_out");

        // The cancelled timer's job still runs when it falls due, and does nothing.
        runTimerJob(shop, followUp);
        assertThat(count("select count(*) from northstar.events where dedupe_key = 'timer.fired:' || :id", followUp))
                .isZero();
        assertThat(count("select count(*) from northstar.actions where timer_id = :id", followUp))
                .isZero();
        assertThat(queuedLeft(shop)).isEmpty();
    }

    @Test
    void W9_aLeadBelowTheMinimumBudgetGoesToJunkWithItsRuleAndARestoredOneIsNotFilteredAgain() {
        Business shop = business();

        // The admin adds a minimum budget as onboarding will (workflow-spec.md section 17): Junk and one filter rule.
        JsonNode workflow = json(call(HttpMethod.GET, "/api/v1/workflows/" + shop.workflow(), shop.owner(), null), 200);
        JsonNode saved = json(
                call(
                        HttpMethod.PUT,
                        "/api/v1/workflows/" + shop.workflow() + "/draft",
                        shop.owner(),
                        withMinimumBudget(workflow.get("draft"))),
                200);
        assertThat(saved.get("warnings")).isEmpty();
        json(
                call(
                        HttpMethod.POST,
                        "/api/v1/workflows/" + shop.workflow() + "/publish",
                        shop.owner(),
                        "{\"draftHash\": \"" + saved.get("draftHash").stringValue() + "\"}"),
                201);

        String phone = phone();
        inbound(shop, phone, "Hi");
        drain(shop);
        UUID lead = openLead(shop, phone);
        UUID first = latestClientMessage(lead);
        ai.script(
                lead,
                new AiService.Turn(
                        null,
                        List.of(
                                field("service", JSON.getNodeFactory().stringNode("Product shoot"), first),
                                field("date", JSON.getNodeFactory().stringNode("2099-03-14"), first),
                                field("time", JSON.getNodeFactory().stringNode("10:30"), first),
                                field("location", JSON.getNodeFactory().stringNode("Test studio"), first),
                                field("budget", JSON.getNodeFactory().numberNode(500_000L), first)),
                        List.of(),
                        null));
        runTurns(shop, lead);

        // W9: Scored's score step finds the rule true and the lead goes to Junk, with the rule and its reason.
        JsonNode junk = lead(shop, lead);
        assertThat(junk.get("stage").stringValue()).isEqualTo("junk");
        assertThat(junk.get("closedAt").isNull()).isFalse();
        assertThat(junk.get("junkRule").get("id").stringValue()).isEqualTo("min_budget");
        assertThat(junk.get("junkRule").get("reason").stringValue()).isEqualTo(MINIMUM_BUDGET_REASON);
        assertThat(band(lead)).isEqualTo("junk");
        assertThat(stageChanges(shop, lead))
                .containsExactly(
                        "created|contact|>new",
                        "exit|contact|new>qualifying",
                        "exit|ai|qualifying>scored",
                        "filter_rule|system|scored>junk");
        assertThat(steps(lead)).containsExactly("qualify|finished|", "score|finished|");
        assertThat(ai.scoreCallsFor(lead)).as("a junked lead is not scored").isEmpty();
        assertThat(timelineRuleId(shop, lead))
                .as("the timeline names the rule, never its reason")
                .isEqualTo("min_budget");

        // Staff restore it; the client writes again, the AI's turn completes Qualifying again, and no filter rule
        // runs on a lead a member has restored.
        JsonNode before = lead(shop, lead);
        assertThat(call(
                        HttpMethod.POST,
                        "/api/v1/leads/" + lead + "/stage",
                        shop.owner(),
                        "{\"to\": \"qualifying\", \"expectedVersion\": "
                                + before.get("version").intValue() + ", \"reason\": \"restored\"}"))
                .hasStatusOk();
        drain(shop);
        JsonNode restored = lead(shop, lead);
        assertThat(restored.get("stage").stringValue()).isEqualTo("qualifying");
        assertThat(restored.get("junkRule").isNull()).isTrue();
        assertThat(band(lead)).as("leaving Junk clears the band").isEqualTo("none");

        inbound(shop, phone, "Still keen");
        drain(shop);
        ai.script(lead, reply("Test reply"));
        ai.scriptScore(lead, new AiService.Score(30, List.of(LeadScores.Reason.JUST_BROWSING)));
        runTurns(shop, lead);
        assertThat(stageOf(shop, lead)).isEqualTo("scored");
        assertThat(stageChanges(shop, lead))
                .endsWith(
                        "filter_rule|system|scored>junk", "restore|staff|junk>qualifying", "exit|ai|qualifying>scored");
        assertThat(steps(lead))
                .containsExactly("qualify|finished|", "score|finished|", "qualify|finished|", "score|finished|");
        assertThat(band(lead)).as("scored, as a restored lead is (step 4.6b)").isEqualTo("cold");
        assertThat(scoreHistory(lead)).containsExactly("30|cold|[\"just_browsing\"]|scoring/1");
        assertThat(queuedLeft(shop)).isEmpty();
    }

    @Test
    void W2_aClientWritingAgainAfterLostOpensAReturningLeadThatMovesOn() {
        Business shop = business();
        String phone = phone();
        inbound(shop, phone, "Hi");
        drain(shop);
        UUID first = openLead(shop, phone);

        JsonNode before = lead(shop, first);
        assertThat(call(
                        HttpMethod.POST,
                        "/api/v1/leads/" + first + "/stage",
                        shop.owner(),
                        "{\"to\": \"lost\", \"expectedVersion\": "
                                + before.get("version").intValue() + ", \"reason\": \"not_interested\"}"))
                .hasStatusOk();
        drain(shop);
        JsonNode lost = lead(shop, first);
        assertThat(lost.get("stage").stringValue()).isEqualTo("lost");
        assertThat(lost.get("closedAt").isNull()).isFalse();
        assertThat(lost.get("openTimers"))
                .as("leaving Qualifying cancels its follow-ups")
                .isEmpty();

        inbound(shop, phone, "Hello again");
        drain(shop);
        UUID second = openLead(shop, phone);
        assertThat(second).isNotEqualTo(first);
        JsonNode returning = lead(shop, second);
        assertThat(returning.get("returning").booleanValue()).isTrue();
        assertThat(returning.get("stage").stringValue()).isEqualTo("qualifying");
        assertThat(returning.get("earlierLeads")).hasSize(1);
        assertThat(returning.get("earlierLeads").get(0).get("id").stringValue()).isEqualTo(first.toString());
        assertThat(stageChanges(shop, second))
                .containsExactly("created|contact|>new", "returning|system|new>qualifying");
        assertThat(queuedLeft(shop)).isEmpty();
    }

    @Test
    void P9_twoBusinessesRunTheTemplateSideBySideAndEachSeesOnlyItsOwn() {
        Business one = business();
        Business two = business();
        String phone = phone();

        // The same client writes to both businesses, each run step by step in turn.
        inbound(one, phone, "Hi");
        inbound(two, phone, "Hi");
        drain(one);
        drain(two);
        UUID leadOne = openLead(one, phone);
        UUID leadTwo = openLead(two, phone);
        fire(one, openTimer(leadOne));
        fire(two, openTimer(leadTwo));

        assertThat(stageOf(one, leadOne)).isEqualTo("qualifying");
        assertThat(stageOf(two, leadTwo)).isEqualTo("qualifying");
        assertThat(call(HttpMethod.GET, "/api/v1/leads/" + leadTwo, one.owner(), null))
                .hasStatus(404);
        assertThat(call(HttpMethod.GET, "/api/v1/leads/" + leadOne + "/timeline", two.owner(), null))
                .hasStatus(404);
        assertThat(attention(one, "unsent_follow_up"))
                .singleElement()
                .asString()
                .contains("|" + leadOne + "|");
        assertThat(attention(two, "unsent_follow_up"))
                .singleElement()
                .asString()
                .contains("|" + leadTwo + "|");
        assertThat(count("select count(*) from northstar.leads where tenant_id = :id", one.tenant()))
                .as("each business has its own contact and lead")
                .isOne();
        assertThat(queuedLeft(one)).isEmpty();
        assertThat(queuedLeft(two)).isEmpty();
    }

    // The business

    private record Business(UUID tenant, UUID owner, String number, UUID workflow, UUID version1) {}

    /**
     * A new user's business through the API, its number connected as the Phase 2 gate does, and the workflow created
     * from the template: its draft is the template's revision 1, published unchanged.
     */
    private Business business() {
        UUID owner = data.user();
        JsonNode created = json(
                call(HttpMethod.POST, "/api/v1/businesses", owner, "{\"name\": \"Shoot test " + suffix() + "\"}"), 201);
        assertThat(created.get("role").stringValue()).isEqualTo("admin");
        UUID tenant = UUID.fromString(created.get("business").get("id").stringValue());

        String number = "pn-" + UUID.randomUUID();
        connector.connect(
                new Request(tenant, number, "waba-" + UUID.randomUUID(), "+91 90000 00000"),
                ("EAAG-test-token-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));

        JsonNode workflow = json(
                call(
                        HttpMethod.POST,
                        "/api/v1/workflows",
                        owner,
                        "{\"name\": \"Shoots\", \"template\": \"shoot_production\"}"),
                201);
        assertThat(workflow.get("draft")).as("the template's revision 1").isEqualTo(JSON.readTree(revision1()));
        UUID id = UUID.fromString(workflow.get("id").stringValue());
        JsonNode published = json(
                call(
                        HttpMethod.POST,
                        "/api/v1/workflows/" + id + "/publish",
                        owner,
                        "{\"draftHash\": \"" + workflow.get("draftHash").stringValue() + "\"}"),
                201);
        assertThat(published.get("version").intValue()).isOne();
        return new Business(
                tenant, owner, number, id, UUID.fromString(published.get("id").stringValue()));
    }

    private static String revision1() {
        try (InputStream in =
                ShootProductionEndToEndTests.class.getResourceAsStream("/workflow-templates/shoot_production/1.json")) {
            if (in == null) throw new IllegalStateException("The template's revision 1 is on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Revision 1 as the admin edits it into format v2: each step a list of one, the follow-up with a test text. */
    private static String withFollowUpText(JsonNode draft) {
        ObjectNode config = (ObjectNode) draft.deepCopy();
        config.put("schema_version", 2);
        ArrayNode stages = (ArrayNode) config.get("stages");
        for (int i = 0; i < stages.size(); i++) {
            ObjectNode stage = (ObjectNode) stages.get(i);
            JsonNode type = stage.remove("step");
            if (type != null) {
                ObjectNode step = stage.putArray("steps").addObject().put("type", type.stringValue());
                JsonNode params = stage.remove("params");
                if (params != null) step.set("params", params);
            }
            JsonNode timers = stage.get("timers");
            for (int t = 0; timers != null && t < timers.size(); t++) {
                ((ObjectNode) timers.get(t)).putObject("message").put("text", NUDGE);
            }
        }
        return config.toString();
    }

    /** Revision 1 as the admin edits it with a test minimum budget: the Junk stage and one filter rule. */
    private static String withMinimumBudget(JsonNode draft) {
        ObjectNode config = (ObjectNode) draft.deepCopy();
        ((ArrayNode) config.get("stages")).addObject().put("key", "junk");
        ObjectNode rule = config.putArray("filter_rules").addObject();
        rule.put("id", "min_budget");
        rule.putObject("if").putArray("lt").add("budget").add(1_500_000L);
        rule.put("then", "junk");
        rule.put("reason", MINIMUM_BUDGET_REASON);
        return config.toString();
    }

    // The client

    private static String phone() {
        return "+91" + (9_000_000_000L + ThreadLocalRandom.current().nextLong(999_999_999L));
    }

    private static WhatsAppPayloads.Inbound message(Business business, String phone, String text) {
        return WhatsAppPayloads.inbound(business.number())
                .from(phone.substring(1))
                .sentAt(Instant.now().truncatedTo(ChronoUnit.SECONDS))
                .text(text);
    }

    /** The client writes: a signed webhook, answered 200 at once. */
    private void inbound(Business business, String phone, String text) {
        assertThat(webhook(script.deliver(message(business, phone, text).json())))
                .hasStatusOk();
    }

    private MvcTestResult webhook(WebhookDelivery delivery) {
        var request = mvc.post()
                .uri("/webhooks/whatsapp")
                .contentType(MediaType.APPLICATION_JSON)
                .content(delivery.body());
        delivery.headers().forEach(request::header);
        return request.exchange();
    }

    // The worker

    /**
     * Runs every job queued for the business (inbound webhooks, engine events and actions) as the worker would, until
     * none is left that has not run; a job queued by one that ran is run in turn. Timers run only through {@link #fire}.
     */
    private void drain(Business business, Class<?>... only) {
        List<Class<?>> kinds = only.length == 0 ? DRAINED : List.of(only);
        for (int round = 0; round < 50; round++) {
            List<QueuedJob> due = queued(business).stream()
                    .filter(job -> kinds.contains(job.kind()) && !ran.contains(job.id()))
                    .toList();
            if (due.isEmpty()) return;
            for (QueuedJob job : due) {
                ran.add(job.id());
                asWorker(() -> run(business, job));
            }
        }
        fail("The business's jobs kept queueing more for 50 rounds");
    }

    /** The jobs queued for the business that never ran here. */
    private List<String> queuedLeft(Business business) {
        return queued(business).stream()
                .filter(job -> DRAINED.contains(job.kind()) && !ran.contains(job.id()))
                .map(job -> job.kind().getSimpleName() + " " + job.subject())
                .toList();
    }

    private void run(Business business, QueuedJob job) {
        UUID tenant = business.tenant();
        if (job.kind() == ProcessWhatsAppWebhook.class) {
            inboundJob.run(new ProcessWhatsAppWebhook(tenant, job.subject()));
        } else if (job.kind() == ProcessEngineEvent.class) {
            engineJob.run(new ProcessEngineEvent(tenant, job.subject()));
        } else if (job.kind() == ExecuteAction.class) {
            actionJob.run(new ExecuteAction(tenant, job.subject()));
        } else {
            throw new IllegalStateException("Not a job this test runs: " + job.kind());
        }
    }

    private record QueuedJob(UUID id, Class<?> kind, UUID subject) {}

    /**
     * The business's jobs JobRunr holds as queued, or scheduled within a minute (an action due now), by the request
     * they carry: its tenant and the row it names.
     */
    private List<QueuedJob> queued(Business business) {
        List<QueuedJob> jobs = new ArrayList<>();
        admin.sql("""
                        select id, jobsignature, jobasjson from jobrunr.jobrunr_jobs
                        where jobasjson like :tenant
                          and (state = 'ENQUEUED' or (state = 'SCHEDULED' and scheduledat < now() + interval '1 minute'))
                        order by createdat, id""")
                .param("tenant", "%" + business.tenant() + "%")
                .query((row, n) -> {
                    String signature = row.getString("jobsignature");
                    for (Class<?> kind : List.of(
                            ProcessWhatsAppWebhook.class,
                            ProcessEngineEvent.class,
                            ExecuteAction.class,
                            FireTimer.class)) {
                        if (!signature.contains("(" + kind.getName() + ")")) continue;
                        JsonNode request =
                                JSON.readTree(row.getString("jobasjson")).findParent("tenantId");
                        if (request == null
                                || !business.tenant()
                                        .toString()
                                        .equals(request.get("tenantId").stringValue())) {
                            continue;
                        }
                        String subject = kind == ProcessWhatsAppWebhook.class
                                ? "webhookEventId"
                                : kind == ProcessEngineEvent.class
                                        ? "eventId"
                                        : kind == ExecuteAction.class ? "actionId" : "timerId";
                        jobs.add(new QueuedJob(
                                UUID.fromString(row.getString("id")),
                                kind,
                                UUID.fromString(request.get(subject).stringValue())));
                    }
                    return n;
                })
                .list();
        return jobs;
    }

    /**
     * Fires the timer ahead of its time through its own queued job, then runs what that queued. A timer due in quiet
     * hours moves to their end on the first run and fires on the next (P22).
     */
    private void fire(Business business, UUID timer, Class<?>... then) {
        for (int run = 0; run < 2; run++) {
            runTimerJob(business, timer);
            if (!timer(timer).contains("|scheduled|")) {
                drain(business, then);
                return;
            }
        }
        fail("The timer " + timer + " did not fire");
    }

    /** Runs the timer's latest queued job, which must exist. */
    private void runTimerJob(Business business, UUID timer) {
        String fireAt = admin.sql("select fire_at::text from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
        assertThat(admin.sql("""
                                select count(*) from jobrunr.jobrunr_jobs
                                where jobsignature like '%FireTimer)%' and jobasjson like :timer""")
                        .param("timer", "%" + timer + "%")
                        .query(Long.class)
                        .single())
                .as("the timer due at %s has its job", fireAt)
                .isPositive();
        asWorker(() -> timerJob.run(new FireTimer(business.tenant(), timer)));
    }

    private static void asWorker(Runnable work) {
        RequestAttributes bound = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.resetRequestAttributes();
        try {
            work.run();
        } finally {
            if (bound != null) RequestContextHolder.setRequestAttributes(bound);
        }
    }

    // The AI (step 4.4c), answered by the fake

    /**
     * Runs the lead's turns now, ahead of their 8 seconds, as the worker would once they are due: each pending turn is
     * made due as the database owner, then its job and what it queued run.
     */
    private void runTurns(Business business, UUID lead) {
        List<UUID> due = admin.sql("""
                        update northstar.actions set next_attempt_at = now()
                        where lead_id = :lead and type = 'ai.turn' and status = 'pending'
                        returning id""").param("lead", lead).query(UUID.class).list();
        assertThat(due).as("a turn to run").isNotEmpty();
        for (UUID turn : due) {
            asWorker(() -> actionJob.run(new ExecuteAction(business.tenant(), turn)));
        }
        drain(business);
    }

    /** The lead's turns, oldest first: status|the result's outcome. */
    private List<String> turns(UUID lead) {
        return admin.sql("""
                        select status || '|' || coalesce(result ->> 'outcome', '')
                        from northstar.actions where lead_id = :lead and type = 'ai.turn' order by created_at, id""").param("lead", lead).query(String.class).list();
    }

    /** The AI's messages to the lead's client, oldest first: text|status. */
    private List<String> aiMessages(UUID lead) {
        return admin.sql("""
                        select body || '|' || status from northstar.messages
                        where lead_id = :lead and sender_type = 'ai' order by created_at, id""").param("lead", lead).query(String.class).list();
    }

    private UUID latestClientMessage(UUID lead) {
        return admin.sql("""
                        select m.id from northstar.messages m
                        join northstar.leads l on l.tenant_id = m.tenant_id and l.conversation_id = m.conversation_id
                        where l.id = :lead and m.direction = 'in'
                        order by m.created_at desc, m.id desc limit 1""").param("lead", lead).query(UUID.class).single();
    }

    private static AiService.Turn reply(String text) {
        return new AiService.Turn(text, List.of(), List.of(), null);
    }

    private static AiService.ExtractedField field(String name, JsonNode value, UUID source) {
        return new AiService.ExtractedField(name, value, new BigDecimal("0.95"), source);
    }

    // The API

    private MvcTestResult call(HttpMethod method, String uri, UUID user, String body) {
        var request = mvc.method(method)
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID);
        if (method != HttpMethod.GET) request = request.header("Idempotency-Key", "key-" + UUID.randomUUID());
        if (body != null)
            request = request.contentType(MediaType.APPLICATION_JSON).content(body);
        return request.exchange();
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).hasStatus(status);
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private JsonNode lead(Business business, UUID lead) {
        return json(call(HttpMethod.GET, "/api/v1/leads/" + lead, business.owner(), null), 200);
    }

    private String stageOf(Business business, UUID lead) {
        return lead(business, lead).get("stage").stringValue();
    }

    /** The lead's stage changes through the API, oldest first: kind|actor|from>to. */
    private List<String> stageChanges(Business business, UUID lead) {
        JsonNode page = json(
                call(HttpMethod.GET, "/api/v1/leads/" + lead + "/timeline?limit=100", business.owner(), null), 200);
        List<String> changes = new ArrayList<>();
        for (JsonNode item : page.get("items")) {
            if (!"stage_changed".equals(item.get("type").stringValue())) continue;
            JsonNode data = item.get("data");
            changes.addFirst(item.get("summary").stringValue() + "|"
                    + item.get("actorType").stringValue() + "|"
                    + (data.hasNonNull("from") ? data.get("from").stringValue() : "") + ">"
                    + data.get("to").stringValue());
        }
        return changes;
    }

    /** The business's attention items of a kind: kind|id|resolution|lead|its stage. */
    private List<String> attention(Business business, String kind) {
        List<String> items = new ArrayList<>();
        for (JsonNode item : attentionItems(business)) {
            if (!kind.equals(item.get("kind").stringValue())) continue;
            items.add(kind + "|" + item.get("id").stringValue() + "|"
                    + item.get("resolution").stringValue() + "|"
                    + item.get("lead").get("id").stringValue() + "|"
                    + item.get("lead").get("stage").stringValue());
        }
        return items;
    }

    private JsonNode item(Business business, String kind, UUID id) {
        for (JsonNode item : attentionItems(business)) {
            if (kind.equals(item.get("kind").stringValue())
                    && id.toString().equals(item.get("id").stringValue())) {
                return item;
            }
        }
        return fail("No %s item %s in GET /attention", kind, id);
    }

    private JsonNode attentionItems(Business business) {
        return json(call(HttpMethod.GET, "/api/v1/attention?limit=100", business.owner(), null), 200)
                .get("items");
    }

    // The database, read as its owner

    private UUID openLead(Business business, String phone) {
        return admin.sql("""
                        select l.id from northstar.leads l
                        join northstar.contacts c on c.tenant_id = l.tenant_id and c.id = l.contact_id
                        where l.tenant_id = :t and c.normalized_phone = :phone and l.closed_at is null""")
                .param("t", business.tenant())
                .param("phone", phone)
                .query(UUID.class)
                .single();
    }

    private UUID openTimer(UUID lead) {
        return admin.sql("select id from northstar.timers where lead_id = :lead and status = 'scheduled'")
                .param("lead", lead)
                .query(UUID.class)
                .single();
    }

    private List<UUID> openTimers(UUID lead) {
        return admin.sql("select id from northstar.timers where lead_id = :lead and status = 'scheduled'")
                .param("lead", lead)
                .query(UUID.class)
                .list();
    }

    /** type|attempt|status|reason. */
    private String timer(UUID timer) {
        return admin.sql("""
                        select type || '|' || attempt || '|' || status || '|' || coalesce(reason, '')
                        from northstar.timers where id = :id""").param("id", timer).query(String.class).single();
    }

    /** The lead's band, or "none", read as the database owner (the leads API shows it from step 4.6b). */
    /** The lead's scores, oldest first: score|band|reasons|prompt version. */
    private List<String> scoreHistory(UUID lead) {
        return admin.sql("""
                        select score || '|' || band || '|' || reasons::text || '|' || prompt_version
                        from northstar.lead_score_history where lead_id = :id order by created_at, id""").param("id", lead).query(String.class).list();
    }

    private String band(UUID lead) {
        return admin.sql("select coalesce(band, 'none') from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    /** The rule_id of the lead's filter_rule stage change, through the API. */
    private String timelineRuleId(Business business, UUID lead) {
        JsonNode page = json(
                call(HttpMethod.GET, "/api/v1/leads/" + lead + "/timeline?limit=100", business.owner(), null), 200);
        for (JsonNode item : page.get("items")) {
            if ("filter_rule".equals(item.get("summary").stringValue())) {
                assertThat(item.get("data").toString()).doesNotContain(MINIMUM_BUDGET_REASON);
                return item.get("data").get("rule_id").stringValue();
            }
        }
        throw new AssertionError("No filter_rule stage change");
    }

    /** The lead's step runs, oldest first: type|status|reason. */
    private List<String> steps(UUID lead) {
        return admin.sql("""
                        select step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where lead_id = :lead order by created_at, id""").param("lead", lead).query(String.class).list();
    }

    private long count(String sql, Object id) {
        return admin.sql(sql).param("id", id).query(Long.class).single();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
