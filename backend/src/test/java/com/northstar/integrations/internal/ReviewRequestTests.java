package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.FireTimer;
import com.northstar.workflow.internal.FireTimerHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The {@code review_request} step (step 3.6c, workflow-spec.md sections 5 and 8) from the engine's event to Meta,
 * against Postgres with RLS on, the worker's real credential store and the fake Cloud API: its timer, due
 * {@code delay_hours} (default 24) after the step starts and moved past the business's quiet hours in its timezone
 * (P22); the step waiting for it, then its one send under the step's key, text or template by the window when it fires,
 * then the steps after it; W33's template after a text the window refused when it ran; a send that never waits for review whatever the config's
 * approval says (step 3.7a); a client's
 * message leaving it; an opt-out cancelling it and stopping the step (W32); a lead with no conversation when it fires;
 * P1. The texts and templates are neutral test values, never a business's.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
class ReviewRequestTests {

    private static final String TEXT = "Test review request text";

    /** 12:00 in Kolkata, where every test business is. */
    private static final Instant T0 = Instant.parse("2099-01-15T06:30:00Z");

    private final ProcessEngineEventHandler engine;
    private final FireTimerHandler fireJob;
    private final ExecuteActionHandler executeAction;
    private final FakeWhatsAppSender whatsApp;
    private final CredentialStore credentials;
    private final TestData data;
    private final JdbcClient admin;

    ReviewRequestTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FireTimerHandler fireJob,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired CredentialStore credentials,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.fireJob = fireJob;
        this.executeAction = executeAction;
        this.whatsApp = whatsApp;
        this.credentials = credentials;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    /**
     * New moves to Completed on a message; Completed's steps are the review request, with these params (null: none),
     * then close with no message.
     */
    private static String config(String params, boolean approval) {
        return "{\"schema_version\": 2, \"template\": \"shoot_production\""
                + (approval ? ", \"approval_mode\": true" : "")
                + ", \"stages\": ["
                + "{\"key\": \"new\", \"name\": \"New\", \"exits\": [{\"to\": \"completed\", \"on\": \"message.received\"}]},"
                + "{\"key\": \"completed\"" + (approval ? ", \"approval\": true" : "")
                + ", \"steps\": [{\"type\": \"review_request\""
                + (params == null ? "" : ", \"params\": {" + params + "}")
                + "}, {\"type\": \"close\"}]},"
                + "{\"key\": \"needs_human\"}]}";
    }

    private static String text() {
        return "\"message\": {\"text\": \"" + TEXT + "\"}";
    }

    private static String both() {
        return "\"message\": {\"text\": \"" + TEXT + "\", \"template\": {\"name\": \"TEMPLATE\", \"language\": \"en\","
                + " \"values\": [\"Test value\"]}}";
    }

    // When

    @Test
    void P22_theRequestIsDueDelayHoursAfterTheStepStartsTwentyFourByDefaultAndMovedPastQuietHours() {
        Shop byDefault = shop(text(), false);
        enterCompleted(byDefault);

        UUID timer = timerOf(byDefault);
        assertThat(timerRow(timer))
                .as("the step's own key, index and action name; 24 h after the step started, 12:00 in Kolkata")
                .isEqualTo("review_request|step:" + entry(byDefault) + ":0:send_review_request|0|send_review_request|1"
                        + "|scheduled|2099-01-16T06:30:00Z|2099-01-16T06:30:00Z");
        assertThat(runs(byDefault)).as("waiting for its timer").containsExactly("0|review_request|started|");
        assertThat(sends(byDefault)).isEmpty();

        Shop atMidnight = shop(text() + ", \"delay_hours\": 12", false);
        enterCompleted(atMidnight);

        assertThat(timerRow(timerOf(atMidnight)))
                .as("due at 00:00 in Kolkata, fired at 09:00 when quiet hours end")
                .endsWith("|scheduled|2099-01-15T18:30:00Z|2099-01-16T03:30:00Z");
    }

    // The send

    @Test
    void whenItsTimerFiresTheTextGoesOutUnderTheStepsKeyAndTheNextStepWaitsForIt() {
        Shop shop = shop(text(), true);
        enterCompleted(shop);
        UUID timer = timerOf(shop);

        process(shop, event(shop, "message.received", T0.plus(1, ChronoUnit.HOURS)));
        assertThat(timerRow(timer)).as("a client's message leaves it").contains("|scheduled|");

        fireAndProcess(shop, timer);

        UUID send = sends(shop).getFirst();
        assertThat(sendRow(send))
                .as("one send for the lead, as the step's: its key, index and action name, and no timer")
                .isEqualTo("whatsapp.send|step:" + entry(shop) + ":0:send_review_request|" + shop.lead()
                        + "|0|send_review_request|none|pending|contact");
        assertThat(messageRow(send)).isEqualTo("text|" + TEXT + "|" + shop.lead());
        assertThat(timerStatus(timer)).isEqualTo("done|");
        assertThat(runs(shop)).as("close waits for the review request").containsExactly("0|review_request|started|");

        process(shop, succeed(shop, send));

        assertThat(runs(shop)).containsExactly("0|review_request|finished|", "1|close|finished|");
        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
        assertThat(count("select count(*) from northstar.timers where lead_id = :id", shop.lead()))
                .as("one message: nothing follows it")
                .isOne();
    }

    @Test
    void outsideTheWindowWhenItFiresTheTemplateGoesOut() {
        Shop shop = shop(both(), false);
        enterCompleted(shop);

        fireAndProcess(shop, timerOf(shop));

        assertThat(messageRow(sends(shop).getFirst())).isEqualTo("template|Hello Test value|" + shop.lead());
    }

    @Test
    void W33_aTextTheWindowRefusedWhenItRanIsFollowedByTheTemplate() {
        Shop shop = shop(both(), true);
        enterCompleted(shop);
        fireAndProcess(shop, timerOf(shop));
        UUID text = sends(shop).getFirst();
        assertThat(messageRow(text)).as("chosen while the window was open").startsWith("text|");
        inboundAt(shop, "now() - interval '25 hours'");

        process(shop, fail(shop, text));

        List<UUID> sends = sends(shop);
        assertThat(sends).hasSize(2);
        assertThat(sendRow(sends.get(1)))
                .isEqualTo("whatsapp.send|step:" + entry(shop) + ":0:send_review_request:template|" + shop.lead()
                        + "|0|send_review_request|none|pending|contact");
        assertThat(messageRow(sends.get(1))).isEqualTo("template|Hello Test value|" + shop.lead());
        assertThat(runs(shop)).as("waiting for the template instead").containsExactly("0|review_request|started|");
    }

    @Test
    void theRequestNeverWaitsForReviewWhateverTheConfigsApprovalSays() {
        // The config sets approval_mode and the stage's approval; the business is in approval mode (step 3.7a).
        Shop shop = shop(text(), true, true);
        enterCompleted(shop);

        fireAndProcess(shop, timerOf(shop));

        assertThat(admin.sql("select status || '|' || mode || '|' || coalesce(approval, 'none') from northstar.actions"
                                + " where id = :id")
                        .param("id", sends(shop).getFirst())
                        .query(String.class)
                        .single())
                .as("send_review_request never waits (section 9), and records the business's mode")
                .isEqualTo("pending|approval|none");
        assertThat(runs(shop)).containsExactly("0|review_request|started|");
    }

    // Nothing sent

    @Test
    void W32_anOptOutCancelsTheTimerAndStopsTheStepAndItsJobDoesNothing() {
        Shop shop = shop(text(), true);
        enterCompleted(shop);
        UUID timer = timerOf(shop);

        process(shop, event(shop, "optout.received", T0.plus(1, ChronoUnit.HOURS)));

        assertThat(timerStatus(timer)).isEqualTo("cancelled|contact_opted_out");
        assertThat(runs(shop)).containsExactly("0|review_request|stopped|timer_cancelled");

        fireJob.run(new FireTimer(shop.tenant(), timer));
        assertThat(count("select count(*) from northstar.events where dedupe_key = 'timer.fired:' || :id", timer))
                .isZero();
        assertThat(sends(shop)).isEmpty();
    }

    @Test
    void aLeadWithNoConversationWhenItFiresGetsNothingAndTheStepStopsVisibly() {
        Shop shop = shop(text(), true);
        UUID manual = lead(shop, null);
        process(shop, event(shop, manual, "message.received", T0));
        UUID timer = admin.sql("select id from northstar.timers where lead_id = :lead")
                .param("lead", manual)
                .query(UUID.class)
                .single();

        fireAndProcess(shop, timer);

        assertThat(timerStatus(timer)).isEqualTo("done|no_conversation");
        assertThat(runsOf(manual)).containsExactly("0|review_request|stopped|no_conversation");
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", manual))
                .isZero();
        assertThat(admin.sql("""
                                select data->>'reason' from northstar.timeline_events
                                where lead_id = :lead and type = 'timer'""").param("lead", manual).query(String.class).single())
                .isEqualTo("no_conversation");
    }

    @Test
    void P1_itsTimerFiredAndProcessedTwiceQueuesOneSend() {
        Shop shop = shop(text(), true);
        enterCompleted(shop);
        UUID timer = timerOf(shop);
        UUID fired = eventByKey(fire(shop, timer));

        process(shop, fired);
        process(shop, fired);
        fire(shop, timer);
        process(shop, event(shop, "message.received", T0.plus(30, ChronoUnit.HOURS)));

        assertThat(sends(shop)).hasSize(1);
        assertThat(count("select count(*) from northstar.timers where lead_id = :id", shop.lead()))
                .isOne();
        assertThat(runs(shop)).containsExactly("0|review_request|started|");
    }

    // Helpers

    private record Shop(UUID tenant, UUID conversation, UUID version, UUID lead) {}

    private Shop shop(String params, boolean windowOpen) {
        return shop(params, windowOpen, false);
    }

    /** A connected business in Kolkata with an approved template "Hello {{1}}" (TEMPLATE in the params is its name). */
    private Shop shop(String params, boolean windowOpen, boolean approval) {
        UUID tenant = data.tenant();
        connect(tenant);
        String template = "test_review_" + UUID.randomUUID().toString().replace("-", "");
        admin.sql("""
                        insert into northstar.message_templates
                          (tenant_id, name, language, category, body, variables, status)
                        values (:t, :name, 'en', 'MARKETING', 'Hello {{1}}',
                                '{"format": "positional", "names": ["1"]}', 'approved')""").param("t", tenant).param("name", template).update();
        UUID version = data.workflow(tenant, config(params.replace("TEMPLATE", template), approval))
                .versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        Shop partial = new Shop(tenant, conversation, version, null);
        Shop shop = new Shop(tenant, conversation, version, lead(partial, conversation, contact));
        inboundAt(shop, windowOpen ? "now() - interval '1 hour'" : "now() - interval '25 hours'");
        return shop;
    }

    private UUID lead(Shop shop, UUID conversation) {
        return lead(shop, conversation, data.contact(shop.tenant()));
    }

    private UUID lead(Shop shop, UUID conversation, UUID contact) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", shop.version())
                .query(UUID.class)
                .single();
    }

    /** Stores a business token through the worker's store and connects WhatsApp with it. */
    private void connect(UUID tenant) {
        UUID credential = UUID.randomUUID();
        SystemScope.call(tenant, () -> {
            try (Secret secret = Secret.ofUtf8("EAAG-test-token-" + UUID.randomUUID())) {
                return credentials.insertIfAbsent(credential, "whatsapp", secret, null);
            }
        });
        admin.sql("""
                        insert into northstar.integrations (tenant_id, provider, status, credential_id)
                        values (:t, 'whatsapp', 'connected', :c)""").param("t", tenant).param("c", credential).update();
    }

    private void inboundAt(Shop shop, String sqlTime) {
        admin.sql("update northstar.conversations set last_inbound_at = " + sqlTime + " where id = :id")
                .param("id", shop.conversation())
                .update();
    }

    /** The client writes at T0: the lead moves to Completed and its review request starts. */
    private void enterCompleted(Shop shop) {
        process(shop, event(shop, "message.received", T0));
        assertThat(admin.sql("select stage from northstar.leads where id = :id")
                        .param("id", shop.lead())
                        .query(String.class)
                        .single())
                .isEqualTo("completed");
    }

    private UUID event(Shop shop, String type, Instant receivedAt) {
        return event(shop, shop.lead(), type, receivedAt);
    }

    private UUID event(Shop shop, UUID lead, String type, Instant receivedAt) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, '{}', :at)
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .param("at", OffsetDateTime.ofInstant(receivedAt, ZoneOffset.UTC))
                .query(UUID.class)
                .single();
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    /** Runs the timer's job; returns its event's dedupe key. */
    private String fire(Shop shop, UUID timer) {
        fireJob.run(new FireTimer(shop.tenant(), timer));
        return "timer.fired:" + timer;
    }

    private void fireAndProcess(Shop shop, UUID timer) {
        process(shop, eventByKey(fire(shop, timer)));
    }

    /** Runs the send, which the fake Cloud API accepts, and returns its action.succeeded event. */
    private UUID succeed(Shop shop, UUID action) {
        executeAction.run(new ExecuteAction(shop.tenant(), action));
        return eventByKey("action.succeeded:" + action);
    }

    /** Runs the send, which fails for good when it runs, and returns its action.failed event. */
    private UUID fail(Shop shop, UUID action) {
        executeAction.run(new ExecuteAction(shop.tenant(), action));
        return eventByKey("action.failed:" + action);
    }

    private UUID timerOf(Shop shop) {
        return admin.sql("select id from northstar.timers where lead_id = :lead")
                .param("lead", shop.lead())
                .query(UUID.class)
                .single();
    }

    /** type|key|step index|step action|attempt|status|due|fire. */
    private String timerRow(UUID timer) {
        return admin.sql("""
                        select type || '|' || timer_key || '|' || step_index || '|' || step_action || '|' || attempt
                               || '|' || status
                               || '|' || to_char(due_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
                               || '|' || to_char(fire_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
                        from northstar.timers where id = :id""").param("id", timer).query(String.class).single();
    }

    /** status|reason. */
    private String timerStatus(UUID timer) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    private UUID entry(Shop shop) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", shop.lead())
                .query(UUID.class)
                .single();
    }

    private List<String> runs(Shop shop) {
        return runsOf(shop.lead());
    }

    /** index|type|status|reason of the lead's current stage entry, in step order. */
    private List<String> runsOf(UUID lead) {
        return admin.sql("""
                        select r.step_index || '|' || r.step_type || '|' || r.status || '|' || coalesce(r.reason, '')
                        from northstar.step_runs r
                        join northstar.leads l on l.stage_entry_id = r.stage_entry_id
                        where l.id = :lead order by r.step_index""").param("lead", lead).query(String.class).list();
    }

    /** The lead's sends, oldest first. */
    private List<UUID> sends(Shop shop) {
        return admin.sql("""
                        select id from northstar.actions where lead_id = :lead and type = 'whatsapp.send'
                        order by created_at, id""").param("lead", shop.lead()).query(UUID.class).list();
    }

    /** type|key|lead|step index|step action|timer or none|status|contact or none */
    private String sendRow(UUID action) {
        return admin.sql("""
                        select type || '|' || idempotency_key || '|' || lead_id || '|' || step_index || '|'
                               || step_action || '|' || coalesce(cast(timer_id as text), 'none') || '|' || status || '|'
                               || case when recipient_contact_id is null then 'none' else 'contact' end
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** type|body|lead of the send's message. */
    private String messageRow(UUID action) {
        return admin.sql("""
                        select m.type || '|' || coalesce(m.body, '') || '|' || m.lead_id
                        from northstar.messages m
                        join northstar.actions a on m.id = cast(a.payload ->> 'messageId' as uuid)
                        where a.id = :id""").param("id", action).query(String.class).single();
    }

    private UUID messageOf(UUID action) {
        return admin.sql("select cast(payload ->> 'messageId' as uuid) from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
                .single();
    }

    private UUID eventByKey(String key) {
        return admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private long count(String sql, UUID id) {
        return admin.sql(sql).param("id", id).query(Long.class).single();
    }
}
