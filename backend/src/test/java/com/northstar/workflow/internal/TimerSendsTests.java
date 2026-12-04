package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.workflow.Actions;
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
 * A follow-up's own message and what follows its last attempt (step 3.6b, workflow-spec.md sections 8 and 15), from the
 * timer's firing through the engine to the send it queues, against Postgres with RLS on: the message for the lead under
 * the timer's key, text inside the window and the template outside it; nothing queued, visibly, for a lead with no
 * conversation or a template the business does not have; a send that never waits for review whatever the config's
 * approval says (step 3.7a), and a reply cancelling it before it goes out; W32; the final firing moving the lead to Lost or Needs Human, and a reply cancelling it; P1. Texts and
 * templates are neutral test values.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TimerSendsTests {

    private static final String TEXT = "Test nudge";

    /** 05:00 the next day in Kolkata: a follow-up's attempts at 4 h and 24 h fall outside quiet hours. */
    private static final Instant T0 = Instant.parse("2099-01-15T23:30:00Z");

    private final ProcessEngineEventHandler engine;
    private final FireTimerHandler fireJob;
    private final Actions actions;
    private final TestData data;
    private final JdbcClient admin;

    TimerSendsTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FireTimerHandler fireJob,
            @Autowired Actions actions,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.fireJob = fireJob;
        this.actions = actions;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    /**
     * Qualifying follows up 4 h and 24 h after its start with this message, then moves the lead as afterLast says, 48 h
     * after the start; a tap moves it to Scored.
     */
    private static String config(String message, String afterLast, boolean approval) {
        String follow = "\"type\": \"follow_up\", \"after_hours\": [4, 24], \"max_attempts\": 2"
                + (message == null ? "" : ", \"message\": " + message)
                + (afterLast == null ? "" : ", \"after_last\": \"" + afterLast + "\", \"after_last_hours\": 48");
        return """
                {"schema_version": 2, "template": "shoot_production", "approval_mode": APPROVAL,
                 "stages": [
                   {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "message.received"}]},
                   {"key": "qualifying", "name": "Qualifying", "approval": APPROVAL, "timers": [{FOLLOW}],
                    "exits": [{"to": "scored", "on": "button.clicked"}]},
                   {"key": "scored", "name": "Scored"},
                   {"key": "lost"},
                   {"key": "needs_human"}
                 ]}""".replace("APPROVAL", Boolean.toString(approval)).replace("FOLLOW", follow);
    }

    private static String text() {
        return "{\"text\": \"" + TEXT + "\"}";
    }

    private static String both(String template) {
        return "{\"text\": \"" + TEXT + "\", \"template\": {\"name\": \"" + template
                + "\", \"language\": \"en\", \"values\": [\"Test value\"]}}";
    }

    @Test
    void theConfigsAreOnesFormatV2Accepts() {
        for (String config : List.of(
                config(text(), "lost", false),
                config(both("test_nudge"), "needs_human", true),
                config(null, null, false))) {
            assertThat(ConfigValidator.validate(ConfigJson.stored(config), "shoot_production"))
                    .isEmpty();
        }
    }

    // The message

    @Test
    void eachAttemptSendsTheFollowUpsTextInsideTheWindowForTheLeadUnderItsTimersKey() {
        Shop shop = shop(config(text(), null, false));
        UUID lead = lead(shop, true);
        inboundAt(lead, "now() - interval '1 hour'");
        process(shop, event(shop, lead, "message.received", T0));
        UUID first = openTimer(lead);

        fireAndProcess(shop, first);

        UUID send = sendOf(first);
        assertThat(actionRow(send))
                .as("one send for the lead: its key, timer, stage entry, recipient, and no step")
                .isEqualTo("whatsapp.send|timer:" + first + "|" + first + "|" + entry(lead) + "|contact|none|pending");
        assertThat(messageRow(send)).isEqualTo("text|" + TEXT + "|" + lead);
        assertThat(status(first)).as("sent: no reason").isEqualTo("done|");
        assertThat(timelineReasons(lead)).containsExactly("");

        UUID second = openTimer(lead);
        inboundAt(lead, "now() - interval '25 hours'");
        process(shop, eventByKey(fire(shop, second)));
        assertThat(messageRow(sendOf(second)))
                .as("a text alone outside the window is queued and fails when it runs, visibly")
                .startsWith("text|");
    }

    @Test
    void outsideTheWindowTheTemplateGoesOutAndNothingIsQueuedForATemplateTheBusinessDoesNotHave() {
        Shop shop = shop(config(both("TEMPLATE"), null, false));
        UUID lead = lead(shop, true);
        inboundAt(lead, "now() - interval '25 hours'");
        process(shop, event(shop, lead, "message.received", T0));
        UUID first = openTimer(lead);

        fireAndProcess(shop, first);

        assertThat(messageRow(sendOf(first))).isEqualTo("template|Hello Test value|" + lead);

        Shop unknown = shop(config(both("test_missing"), null, false));
        UUID other = lead(unknown, true);
        inboundAt(other, "now() - interval '25 hours'");
        process(unknown, event(unknown, other, "message.received", T0));
        UUID refused = openTimer(other);

        fireAndProcess(unknown, refused);

        assertThat(status(refused)).isEqualTo("done|message_template_unknown");
        assertThat(timelineReasons(other)).containsExactly("message_template_unknown");
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", other))
                .isZero();
        assertThat(openTimer(other)).as("the next attempt still comes").isNotNull();
    }

    @Test
    void aLeadWithNoConversationOrAFollowUpWithNoMessageGetsNothingVisibly() {
        Shop shop = shop(config(text(), null, false));
        UUID manual = lead(shop, false);
        process(shop, event(shop, manual, "message.received", T0));
        UUID noConversation = openTimer(manual);
        fireAndProcess(shop, noConversation);
        assertThat(status(noConversation)).isEqualTo("done|no_conversation");

        Shop silent = shop(config(null, null, false));
        UUID lead = lead(silent, true);
        process(silent, event(silent, lead, "message.received", T0));
        UUID none = openTimer(lead);
        fireAndProcess(silent, none);
        assertThat(status(none)).isEqualTo("done|message_missing");
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", lead))
                .isZero();
    }

    @Test
    void P1_anAttemptsEventProcessedTwiceQueuesOneSend() {
        Shop shop = shop(config(text(), null, false));
        UUID lead = lead(shop, true);
        inboundAt(lead, "now() - interval '1 hour'");
        process(shop, event(shop, lead, "message.received", T0));
        UUID first = openTimer(lead);
        UUID fired = eventByKey(fire(shop, first));

        process(shop, fired);
        process(shop, fired);
        fire(shop, first);

        assertThat(count("select count(*) from northstar.actions where timer_id = :id", first))
                .isOne();
        assertThat(count("select count(*) from northstar.timers where lead_id = :id", lead))
                .isEqualTo(2);
    }

    // Approval, a reply, W32

    @Test
    void theSendNeverWaitsForReviewWhateverTheConfigSaysAndAReplyCancelsItBeforeItGoesOut() {
        // The config sets approval_mode and the stage's approval, and the business is in approval mode (step 3.7a).
        Shop shop = shop(config(text(), null, true));
        data.approvalMode(shop.tenant(), true);
        UUID lead = lead(shop, true);
        inboundAt(lead, "now() - interval '1 hour'");
        process(shop, event(shop, lead, "message.received", T0));
        UUID first = openTimer(lead);
        fireAndProcess(shop, first);
        UUID send = sendOf(first);
        assertThat(actionStatus(send))
                .as("a follow-up's send never waits (section 9); it records the business's mode")
                .isEqualTo("pending|approval|");

        process(shop, event(shop, lead, "message.received", T0.plus(5, ChronoUnit.HOURS)));

        assertThat(actionStatus(send)).isEqualTo("cancelled|approval|client_replied");
        assertThat(admin.sql("""
                                select m.status from northstar.messages m
                                join northstar.actions a on m.id = cast(a.payload ->> 'messageId' as uuid)
                                where a.id = :id""").param("id", send).query(String.class).single())
                .as("its message fails with it, as every cancelled send's does")
                .isEqualTo("failed");
    }

    @Test
    void W32_anOptedOutClientGetsNothing() {
        Shop shop = shop(config(text(), null, false));
        UUID lead = lead(shop, true);
        inboundAt(lead, "now() - interval '1 hour'");
        process(shop, event(shop, lead, "message.received", T0));
        UUID first = openTimer(lead);
        admin.sql("""
                        update northstar.contacts
                        set consent_state = 'opted_out', opt_out_at = now(), last_opt_out_at = now()
                        where id = (select contact_id from northstar.leads where id = :lead)""").param("lead", lead).update();

        fireAndProcess(shop, first);

        assertThat(actionStatus(sendOf(first)))
                .as("created cancelled, and never sent")
                .isEqualTo("cancelled|automatic|contact_opted_out");
    }

    // After the last attempt

    @Test
    void afterTheLastAttemptTheFinalFiringMovesTheLeadToLostOrNeedsHuman() {
        for (String afterLast : List.of("lost", "needs_human")) {
            Shop shop = shop(config(text(), afterLast, false));
            UUID lead = lead(shop, true);
            inboundAt(lead, "now() - interval '1 hour'");
            process(shop, event(shop, lead, "message.received", T0));
            fireAndProcess(shop, openTimer(lead));
            fireAndProcess(shop, openTimer(lead));
            UUID last = openTimer(lead);

            assertThat(timer(last))
                    .as("%s: attempt 3, 48 h after the start, past quiet hours", afterLast)
                    .isEqualTo("3|scheduled|2099-01-18T03:30:00Z");

            UUID fired = eventByKey(fire(shop, last));
            process(shop, fired);

            assertThat(outcome(fired)).isEqualTo("moved");
            assertThat(stage(lead)).isEqualTo(afterLast);
            assertThat(status(last)).isEqualTo("done|");
            assertThat(count("select count(*) from northstar.actions where timer_id = :id", last))
                    .as("the final firing sends nothing")
                    .isZero();
            assertThat(admin.sql("""
                                    select data->>'reason' from northstar.timeline_events
                                    where lead_id = :lead and type = 'stage_changed' and data->>'to' = :to""")
                            .param("lead", lead)
                            .param("to", afterLast)
                            .query(String.class)
                            .single())
                    .isEqualTo("client_unresponsive");
        }
    }

    @Test
    void aReplyCancelsTheFinalFiringAndNoneFollowsWhenThereIsNothingAfterTheLast() {
        Shop shop = shop(config(text(), "lost", false));
        UUID lead = lead(shop, true);
        inboundAt(lead, "now() - interval '1 hour'");
        process(shop, event(shop, lead, "message.received", T0));
        fireAndProcess(shop, openTimer(lead));
        fireAndProcess(shop, openTimer(lead));
        UUID last = openTimer(lead);

        process(shop, event(shop, lead, "message.received", T0.plus(30, ChronoUnit.HOURS)));

        assertThat(status(last)).isEqualTo("cancelled|client_replied");
        assertThat(stage(lead)).isEqualTo("qualifying");

        Shop stays = shop(config(text(), null, false));
        UUID other = lead(stays, true);
        inboundAt(other, "now() - interval '1 hour'");
        process(stays, event(stays, other, "message.received", T0));
        fireAndProcess(stays, openTimer(other));
        fireAndProcess(stays, openTimer(other));
        assertThat(count("select count(*) from northstar.timers where lead_id = :id and status = 'scheduled'", other))
                .as("after_last none: the lead stays, and nothing more is scheduled")
                .isZero();
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member owner, UUID version) {}

    /** A business in Kolkata with an approved template "Hello {{1}}" (TEMPLATE in the config is its name). */
    private Shop shop(String config) {
        TestData.Member owner = data.member("admin");
        // Automatic mode, the subject here being timers; a follow-up's send never waits anyway (step 3.7a).
        data.approvalMode(owner.tenantId(), false);
        String template = "test_nudge_" + UUID.randomUUID().toString().replace("-", "");
        admin.sql("""
                        insert into northstar.message_templates
                          (tenant_id, name, language, category, body, variables, status)
                        values (:t, :name, 'en', 'UTILITY', 'Hello {{1}}',
                                '{"format": "positional", "names": ["1"]}', 'approved')""").param("t", owner.tenantId()).param("name", template).update();
        UUID version = data.workflow(owner.tenantId(), config.replace("TEMPLATE", template))
                .versionId();
        return new Shop(owner.tenantId(), owner, version);
    }

    private UUID lead(Shop shop, boolean withConversation) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = withConversation ? data.conversation(shop.tenant(), contact, null) : null;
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

    private void inboundAt(UUID lead, String sqlTime) {
        admin.sql("update northstar.conversations set last_inbound_at = " + sqlTime
                        + " where id = (select conversation_id from northstar.leads where id = :lead)")
                .param("lead", lead)
                .update();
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

    private UUID openTimer(UUID lead) {
        return admin.sql("select id from northstar.timers where lead_id = :lead and status = 'scheduled'")
                .param("lead", lead)
                .query(UUID.class)
                .single();
    }

    /** attempt|status|fire time. */
    private String timer(UUID timer) {
        return admin.sql("""
                        select attempt || '|' || status || '|'
                               || to_char(fire_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
                        from northstar.timers where id = :id""").param("id", timer).query(String.class).single();
    }

    /** status|reason. */
    private String status(UUID timer) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    private UUID sendOf(UUID timer) {
        return admin.sql("select id from northstar.actions where timer_id = :id")
                .param("id", timer)
                .query(UUID.class)
                .single();
    }

    /** type|key|timer|stage entry|contact or none|step or none|status. */
    private String actionRow(UUID action) {
        return admin.sql("""
                        select type || '|' || idempotency_key || '|' || timer_id || '|' || stage_entry_id || '|'
                               || case when recipient_contact_id is null then 'none' else 'contact' end || '|'
                               || coalesce(cast(step_index as text), 'none') || '|' || status
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** status|mode|cancel reason. */
    private String actionStatus(UUID action) {
        return admin.sql("""
                        select status || '|' || mode || '|' || coalesce(cancel_reason, '')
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

    private List<String> timelineReasons(UUID lead) {
        return admin.sql("""
                        select coalesce(data->>'reason', '') from northstar.timeline_events
                        where lead_id = :lead and type = 'timer' order by occurred_at, id""").param("lead", lead).query(String.class).list();
    }

    private UUID entry(UUID lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    private UUID eventByKey(String key) {
        return admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private String outcome(UUID event) {
        return admin.sql("select coalesce(outcome, '') from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private long count(String sql, UUID id) {
        return admin.sql(sql).param("id", id).query(Long.class).single();
    }
}
