package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
import com.northstar.fakes.WhatsAppPayloads;
import com.northstar.jobs.Jobs;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.json.JsonMapper;

/**
 * The engine on the events the app really records (step 3.4a, workflow-spec.md section 6), on the default template's
 * revision 1: an inbound lead moves New → Qualifying on its first message; a lead entered by hand records
 * {@code lead.created}, waits in New and moves when the client writes; a take over through the inbox sends the lead to
 * Needs Human and pauses the engine, and the hand back returns it with nothing replayed; an opt-out never changes the
 * stage. Every recorded event queues its processing job, which the tests run as the worker would.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class EngineEventsEndToEndTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final WhatsAppWebhookIntake intake;
    private final ProcessWhatsAppWebhookHandler inboundJob;
    private final ProcessEngineEventHandler engineJob;
    private final TestData data;
    private final JdbcClient admin;

    EngineEventsEndToEndTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired WhatsAppWebhookIntake intake,
            @Autowired ProcessWhatsAppWebhookHandler inboundJob,
            @Autowired ProcessEngineEventHandler engineJob,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.intake = intake;
        this.inboundJob = inboundJob;
        this.engineJob = engineJob;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void anInboundLeadMovesToQualifyingOnItsFirstMessage() {
        Business business = business();
        String phone = phone();

        UUID first = inbound(business, phone, "Hi");
        UUID lead = openLead(business, phone);
        assertThat(stage(lead)).isEqualTo("new");
        assertThat(queued(first))
                .as("recording the event queued its processing job")
                .isTrue();

        engine(business, first);
        assertThat(outcome(first)).isEqualTo("moved");
        assertThat(stage(lead)).isEqualTo("qualifying");
        assertThat(rows(lead))
                .containsExactly(
                        "created|contact|>new|message.received",
                        "exit|contact|" + first + "|new>qualifying|message.received");

        UUID second = inbound(business, phone, "Are you free in December?");
        engine(business, second);
        assertThat(outcome(second))
                .as("Qualifying has no exit on message.received")
                .isEqualTo("no_exit");
        assertThat(stage(lead)).isEqualTo("qualifying");
    }

    @Test
    void aManualLeadWaitsInNewUntilTheClientWritesAndThenMoves() {
        Business business = business();
        String phone = phone();

        MvcTestResult entered = mvc.post()
                .uri("/api/v1/leads")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(business.adminUser()))
                .header(LogContext.REQUEST_ID_HEADER, "engine-events-test")
                .header("Idempotency-Key", "key-" + UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.createObjectNode().put("phone", phone).toString())
                .exchange();
        assertThat(entered).hasStatus(201);
        UUID lead = openLead(business, phone);
        UUID created = event(lead, "lead.created");
        assertThat(queued(created)).isTrue();

        engine(business, created);
        assertThat(outcome(created))
                .as("revision 1 has no exit on lead.created")
                .isEqualTo("no_exit");
        assertThat(stage(lead)).isEqualTo("new");

        UUID message = inbound(business, phone, "Hello");
        assertThat(openLead(business, phone))
                .as("the message joins the manual lead (W1)")
                .isEqualTo(lead);
        engine(business, message);
        assertThat(outcome(message)).isEqualTo("moved");
        assertThat(stage(lead)).isEqualTo("qualifying");
    }

    @Test
    void aTakeOverPausesTheEngineAndTheHandBackReturnsTheLeadWithNothingReplayed() {
        Business business = business();
        String phone = phone();

        // The first message is stored, and the conversation taken over before the engine gets to it.
        UUID first = inbound(business, phone, "Hi");
        UUID lead = openLead(business, phone);
        UUID conversation = conversationOf(lead);
        assertThat(inbox(business, conversation, "take-over")).hasStatusOk();
        UUID takeOver = staffAction(lead, "take_over");

        engine(business, first);
        assertThat(outcome(first)).as("read when processed: paused").isEqualTo("automation_paused");
        assertThat(outcome(takeOver)).isEqualTo("moved");
        assertThat(stage(lead)).isEqualTo("needs_human");
        assertThat(rows(lead).getLast())
                .isEqualTo("needs_human|staff:" + business.adminMembership() + "|" + takeOver
                        + "|new>needs_human|staff.action");

        UUID whilePaused = inbound(business, phone, "Hello?");
        engine(business, whilePaused);
        assertThat(outcome(whilePaused)).isEqualTo("automation_paused");
        assertThat(stage(lead)).isEqualTo("needs_human");

        assertThat(inbox(business, conversation, "hand-back")).hasStatusOk();
        UUID handBack = staffAction(lead, "hand_back");
        engine(business, handBack);
        assertThat(outcome(handBack)).isEqualTo("moved");
        assertThat(stage(lead))
                .as("back to the stage it came from; the first message's move to Qualifying is not replayed")
                .isEqualTo("new");
        assertThat(outcome(first)).isEqualTo("automation_paused");
    }

    @Test
    void anOptOutIsRecordedAndNeverChangesTheStage() {
        Business business = business();
        String phone = phone();
        UUID first = inbound(business, phone, "Hi");
        UUID lead = openLead(business, phone);
        engine(business, first);
        assertThat(stage(lead)).isEqualTo("qualifying");

        UUID stop = inbound(business, phone, "STOP");
        assertThat(type(stop)).isEqualTo("optout.received");
        engine(business, stop);

        assertThat(outcome(stop)).isEqualTo("opted_out");
        assertThat(stage(lead)).isEqualTo("qualifying");
    }

    // Helpers

    private record Business(UUID tenant, String number, UUID adminUser, UUID adminMembership) {}

    /** A business with a WhatsApp number and the default template's revision 1 published. */
    private Business business() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        String number = data.whatsAppNumber(tenant);
        data.workflow(tenant, revision1());
        return new Business(tenant, number, owner.userId(), owner.membershipId());
    }

    private static String revision1() {
        try (InputStream in =
                EngineEventsEndToEndTests.class.getResourceAsStream("/workflow-templates/shoot_production/1.json")) {
            if (in == null) throw new IllegalStateException("The template's revision 1 is on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String phone() {
        return "+91" + (9_000_000_000L + ThreadLocalRandom.current().nextLong(999_999_999L));
    }

    /** Delivers a text message from the phone and runs its inbound job; returns the engine event it recorded. */
    private UUID inbound(Business business, String phone, String text) {
        WhatsAppPayloads.Inbound message = WhatsAppPayloads.inbound(business.number())
                .from(phone.substring(1))
                .sentAt(Instant.now().truncatedTo(ChronoUnit.SECONDS))
                .text(text);
        intake.receive(message.json().getBytes(StandardCharsets.UTF_8));
        UUID row = admin.sql(
                        "select id from northstar.webhook_events where provider = 'whatsapp' and provider_event_id = :e")
                .param("e", "message:" + message.wamid())
                .query(UUID.class)
                .single();
        asWorker(() -> inboundJob.run(new ProcessWhatsAppWebhook(business.tenant(), row)));
        return admin.sql("""
                        select id from northstar.events
                        where tenant_id = :t and dedupe_key in ('message.received:' || :w, 'optout.received:' || :w)""")
                .param("t", business.tenant())
                .param("w", message.wamid())
                .query(UUID.class)
                .single();
    }

    private MvcTestResult inbox(Business business, UUID conversation, String path) {
        return mvc.post()
                .uri("/api/v1/conversations/" + conversation + "/" + path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(business.adminUser()))
                .header(LogContext.REQUEST_ID_HEADER, "engine-events-test")
                .exchange();
    }

    /** Runs the event's processing job as the worker would. */
    private void engine(Business business, UUID event) {
        asWorker(() -> engineJob.run(new ProcessEngineEvent(business.tenant(), event)));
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

    private boolean queued(UUID event) {
        return admin.sql("select count(*) from jobrunr.jobrunr_jobs where id = :id")
                        .param("id", Jobs.jobId("engine-event", event).toString())
                        .query(Long.class)
                        .single()
                > 0;
    }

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

    private UUID conversationOf(UUID lead) {
        return admin.sql("select conversation_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private UUID event(UUID lead, String type) {
        return admin.sql("select id from northstar.events where lead_id = :lead and type = :type")
                .param("lead", lead)
                .param("type", type)
                .query(UUID.class)
                .single();
    }

    private UUID staffAction(UUID lead, String action) {
        return admin.sql("""
                        select id from northstar.events
                        where lead_id = :lead and type = 'staff.action' and payload ->> 'action' = :action""")
                .param("lead", lead)
                .param("action", action)
                .query(UUID.class)
                .single();
    }

    private String outcome(UUID event) {
        return admin.sql("select coalesce(outcome, '') from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private String type(UUID event) {
        return admin.sql("select type from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    /** summary|actor (staff:membership)|ref (events only)|from>to|trigger, oldest first. */
    private List<String> rows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || actor_type
                               || coalesce(':' || actor_membership_id::text, '') || '|'
                               || case when ref_table = 'events' then ref_id::text || '|' else '' end
                               || coalesce(data->>'from', '') || '>' || (data->>'to') || '|'
                               || coalesce(data->>'trigger', '')
                        from northstar.timeline_events where lead_id = :lead and type = 'stage_changed'
                        order by occurred_at, id""").param("lead", lead).query(String.class).list();
    }
}
