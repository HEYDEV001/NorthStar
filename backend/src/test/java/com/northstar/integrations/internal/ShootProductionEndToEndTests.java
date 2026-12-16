package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.TestcontainersConfiguration.WhatsAppTestSecrets;
import com.northstar.api.LogContext;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.FakeClock;
import com.northstar.fakes.WebhookDelivery;
import com.northstar.fakes.WebhookScript;
import com.northstar.fakes.WhatsAppPayloads;
import com.northstar.integrations.internal.WhatsAppNumberConnector.Request;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.TenantDirectory;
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
 * executors ({@code qualify} and {@code score} skipped as not built) and the fake Cloud API. A timer's job runs ahead of
 * its time; one due in quiet hours moves to their end and fires when run again (P22).
 *
 * <p>The AI is stood in for until step 4.4: to reach Scored the test writes the lead's required fields as the
 * database owner and records {@code ai.fields_extracted} itself, as 4.4 will. The forced failure of the gate is the
 * admin's edit of the business's copy (a follow-up's test text) whose send the fake Cloud API refuses for good. Texts
 * are neutral test values.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
class ShootProductionEndToEndTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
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
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void aLeadRunsTheTemplateFromItsFirstMessageToScored() {
        Business shop = business();
        String phone = phone();

        // The first message, delivered twice by Meta, opens one lead and moves it New → Qualifying.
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
        assertThat(whatsApp.sent()).noneMatch(sent -> sent.tenantId().equals(shop.tenant()));
        assertThat(attention(shop, "unsent_follow_up"))
                .containsExactlyInAnyOrder(
                        "unsent_follow_up|" + secondAttempt + "|acknowledge|" + lead + "|qualifying",
                        "unsent_follow_up|" + firstAttempt + "|acknowledge|" + lead + "|qualifying");
        assertThat(stageOf(shop, lead)).isEqualTo("qualifying");

        // The client's reply starts the follow-ups again.
        inbound(shop, phone, "Sorry, I was away");
        drain(shop);
        UUID restarted = openTimer(lead);
        assertThat(timer(restarted)).isEqualTo("follow_up|1|scheduled|");

        // A take over sends the lead to Needs Human and cancels them; the hand back returns it, scheduling nothing.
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

        // The AI's stand-in: with a required field missing the lead stays; with all five it moves to Scored.
        fields(
                lead,
                "service = 'Product shoot', event_date = date '2099-03-14', event_time = time '10:30',"
                        + " location = 'Test studio'");
        UUID incomplete = fieldsExtracted(shop, lead);
        assertThat(outcome(incomplete)).isEqualTo("condition_false");
        assertThat(stageOf(shop, lead)).isEqualTo("qualifying");
        fields(lead, "budget_paise = 5000000");
        UUID complete = fieldsExtracted(shop, lead);
        assertThat(outcome(complete)).isEqualTo("moved");
        drain(shop);

        read = lead(shop, lead);
        assertThat(read.get("stage").stringValue()).isEqualTo("scored");
        assertThat(read.get("stageName").stringValue()).isEqualTo("Scored");
        assertThat(read.get("closedAt").isNull()).isTrue();
        assertThat(read.get("openTimers")).as("Scored has no timers").isEmpty();
        assertThat(stageChanges(shop, lead))
                .containsExactly(
                        "created|contact|>new",
                        "exit|contact|new>qualifying",
                        "needs_human|staff|qualifying>needs_human",
                        "hand_back|staff|needs_human>qualifying",
                        "exit|ai|qualifying>scored");
        assertThat(steps(lead))
                .as(
                        "the app's own executors, qualify (4.4) and score (4.6) not built yet; the hand back runs none again")
                .containsExactly("qualify|skipped|not_built", "score|skipped|not_built");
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

    // The AI's stand-in (until step 4.4)

    private void fields(UUID lead, String assignments) {
        admin.sql("update northstar.leads set " + assignments + " where id = :id")
                .param("id", lead)
                .update();
    }

    /** Records ai.fields_extracted for the lead as step 4.4 will, and runs the engine on it; returns the event. */
    private UUID fieldsExtracted(Business business, UUID lead) {
        UUID event = admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload)
                        select tenant_id, id, 'ai.fields_extracted', 'ai.fields_extracted:' || gen_random_uuid(),
                               jsonb_build_object('action_id', gen_random_uuid(), 'stage_entry_id', stage_entry_id)
                        from northstar.leads where tenant_id = :t and id = :lead
                        returning id""")
                .param("t", business.tenant())
                .param("lead", lead)
                .query(UUID.class)
                .single();
        asWorker(() -> engineJob.run(new ProcessEngineEvent(business.tenant(), event)));
        return event;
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

    /** The lead's step runs, oldest first: type|status|reason. */
    private List<String> steps(UUID lead) {
        return admin.sql("""
                        select step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where lead_id = :lead order by created_at, id""").param("lead", lead).query(String.class).list();
    }

    private String outcome(UUID event) {
        return admin.sql("select coalesce(outcome, '') from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private long count(String sql, Object id) {
        return admin.sql(sql).param("id", id).query(Long.class).single();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
