package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.FakeProvider;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.Actions;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.internal.FakeStepExecutors.Create;
import com.northstar.workflow.internal.FakeStepExecutors.Does;
import com.northstar.workflow.internal.FakeStepExecutors.Real;
import com.northstar.workflow.internal.FakeStepExecutors.Send;
import com.northstar.workflow.internal.FakeStepExecutors.Throw;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Every step type of workflow-spec.md section 5 through the engine's event processor (step 3.5c), with a fake executor
 * for each ({@link FakeStepExecutors}; {@code close}'s, {@code review_request}'s and, since step 3.9c, {@code job}'s wrap the app's real ones), against
 * Postgres with RLS on: each type's every action created for the lead with its key, stage entry and recipient, and each
 * one moving the lead along an exit waiting for it (P1: the event processed twice creates each once); a step with no
 * actions of its own finishing at once; a failed action stopping the run; a quote waiting for review in approval mode
 * (step 3.7a), then the review, the run and the exit; a step's own message queued for its lead, or stopping the step as {@code message_missing}; an executor
 * that throws leaving nothing behind, its event tried again; and close's fake running the real executor unless a test
 * plans otherwise.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
class EngineStepTypesTests {

    /** The actions that message the client, as each type's executor will send them; the rest message no one. */
    private static final Set<String> TO_THE_CLIENT = Set.of(
            "send_quote",
            "send_payment_link",
            "send_invoice",
            "send_delivery",
            "send_review_request",
            "send_thank_you");

    private final ProcessEngineEventHandler job;
    private final ExecuteActionHandler executeAction;
    private final StepExecutors executors;
    private final Actions actions;
    private final Approvals approvals;
    private final FakeProvider provider;
    private final FakeStepExecutors.FakeSteps steps;
    private final TestData data;
    private final JdbcClient admin;

    EngineStepTypesTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired StepExecutors executors,
            @Autowired Actions actions,
            @Autowired Approvals approvals,
            @Autowired FakeProvider provider,
            @Autowired FakeStepExecutors.FakeSteps steps,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.executeAction = executeAction;
        this.executors = executors;
        this.actions = actions;
        this.approvals = approvals;
        this.provider = provider;
        this.steps = steps;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void everyStepTypeHasOneExecutorHereAFakeWrappingTheRealOneForCloseTheReviewRequestTheJobQualifyAndScore() {
        for (String type : ConfigFormatV1.STEPS.keySet()) {
            StepExecutor executor = executors.get(type).orElseThrow();
            assertThat(executor).as(type).isInstanceOf(FakeStepExecutors.Fake.class);
            StepExecutor real = ((FakeStepExecutors.Fake) executor).real();
            if ("close".equals(type)) {
                assertThat(real).isInstanceOf(CloseStep.class);
            } else if ("review_request".equals(type)) {
                assertThat(real).isInstanceOf(ReviewRequestStep.class);
            } else if ("job".equals(type)) {
                assertThat(real).as("since step 3.9c").isInstanceOf(JobStep.class);
            } else if ("qualify".equals(type)) {
                assertThat(real).as("since step 4.4c").isInstanceOf(QualifyStep.class);
            } else if ("score".equals(type)) {
                assertThat(real).as("since step 4.6a").isInstanceOf(ScoreStep.class);
            } else {
                assertThat(real).as("%s is not built yet", type).isNull();
            }
        }
    }

    // Every type's actions

    @Test
    void everyStepTypesActionsAreCreatedForItsLeadAndEachMovesItAlongAnExitWaitingForIt() {
        int tried = 0;
        for (String type :
                ConfigFormatV2.STEP_ACTIONS.keySet().stream().sorted().toList()) {
            List<String> names =
                    ConfigFormatV2.STEP_ACTIONS.get(type).stream().sorted().toList();
            for (String name : names) {
                String config = config(
                        "\"steps\": [" + step(type) + "], \"exits\": [{\"to\": \"done\", \"on\": \"action.succeeded\","
                                + " \"action\": \"" + name + "\"}]");
                assertThat(ConfigValidator.validate(ConfigJson.stored(config), "shoot_production"))
                        .as("%s %s", type, name)
                        .isEmpty();
                Shop shop = shop(config);
                UUID lead = lead(shop, true);
                steps.plan(
                        lead,
                        type,
                        names.stream().map(EngineStepTypesTests::create).toArray(Does[]::new));
                UUID message = event(shop, lead, "message.received");

                process(shop, message);
                process(shop, message);

                assertThat(stage(lead)).as("%s %s", type, name).isEqualTo("work");
                UUID entry = entry(lead);
                assertThat(runs(entry)).as("%s %s", type, name).containsExactly("0|" + type + "|started|");
                for (String each : names) {
                    assertThat(actionRow(action(entry, 0, each)))
                            .as("%s %s: P1, once however often its event is processed", type, each)
                            .isEqualTo("step:" + entry + ":0:" + each + "|" + lead + "|" + entry + "|0|" + each
                                    + "|pending|" + (TO_THE_CLIENT.contains(each) ? "contact" : "none"));
                }
                assertThat(count("select count(*) from northstar.actions where lead_id = :id", lead))
                        .isEqualTo(names.size());

                UUID succeeded = succeed(shop, action(entry, 0, name));
                process(shop, succeeded);

                assertThat(outcome(succeeded)).as("%s %s", type, name).isEqualTo("moved");
                assertThat(stage(lead)).as("%s %s", type, name).isEqualTo("done");
                assertThat(moveRows(lead))
                        .containsExactly(
                                "exit|new>work|message.received|events", "exit|work>done|action.succeeded|events");
                tried++;
            }
        }
        assertThat(tried)
                .as("every action name of section 5 (13 since step 3.9c: the job's tasks are no action; 14 since"
                        + " step 4.6b's score_lead)")
                .isEqualTo(14);
    }

    @Test
    void aStepWithNoActionsOfItsOwnFinishesAtOnceAndTheNextOneStarts() {
        Shop shop = shop(config("\"steps\": [{\"type\": \"qualify\"}, {\"type\": \"batch_assign\"},"
                + " {\"type\": \"invoice\"}, {\"type\": \"quote\"}]"));
        UUID lead = lead(shop, true);

        process(shop, event(shop, lead, "message.received"));

        assertThat(runs(entry(lead)))
                .as("qualify and batch_assign have no action names; invoice creates none unplanned; quote sends")
                .containsExactly(
                        "0|qualify|finished|", "1|batch_assign|finished|", "2|invoice|finished|", "3|quote|started|");
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", lead))
                .isOne();
    }

    // A failure, a review

    @Test
    void aStepsActionThatFailsForGoodStopsTheRunAndMovesNothing() {
        Shop shop = shop(config("\"steps\": [" + step("payment") + ", {\"type\": \"invoice\"}],"
                + " \"exits\": [{\"to\": \"done\", \"on\": \"action.succeeded\", \"action\": \"send_payment_link\"}]"));
        UUID lead = lead(shop, true);
        steps.plan(lead, "payment", create("send_payment_link"));
        steps.plan(lead, "invoice", create("send_invoice"));
        process(shop, event(shop, lead, "message.received"));
        UUID entry = entry(lead);
        provider.script("step:" + entry + ":0:send_payment_link", FakeCall.rejected("invalid_request"));

        executeAction.run(new ExecuteAction(shop.tenant(), action(entry, 0, "send_payment_link")));
        UUID failed = eventByKey("action.failed:" + action(entry, 0, "send_payment_link"));
        process(shop, failed);

        assertThat(outcome(failed)).as("no exit waits for a failure").isEqualTo("no_exit");
        assertThat(stage(lead)).isEqualTo("work");
        assertThat(runs(entry)).as("the invoice never starts").containsExactly("0|payment|stopped|action_failed");
    }

    @Test
    void anActionWhoseRowSaysSoWaitsForTheReviewThenRunsAndMovesTheLead() {
        // No approval in the config: the business's approval mode and send_quote's row decide (step 3.7a).
        Shop shop = shop(config("\"steps\": [{\"type\": \"quote\"}], \"exits\": [{\"to\": \"done\","
                + " \"on\": \"action.succeeded\", \"action\": \"send_quote\"}]"));
        data.approvalMode(shop.tenant(), true);
        UUID lead = lead(shop, true);

        process(shop, event(shop, lead, "message.received"));
        UUID entry = entry(lead);
        UUID quote = action(entry, 0, "send_quote");

        assertThat(statusAndMode(quote)).isEqualTo("needs_review|approval");
        assertThat(runs(entry)).containsExactly("0|quote|started|");

        TenantScope.call(
                new TenantContext(shop.tenant(), shop.owner().userId(), Role.ADMIN), () -> approvals.approve(quote));
        assertThat(statusAndMode(quote)).isEqualTo("pending|approval");
        UUID succeeded = succeed(shop, quote);
        process(shop, succeeded);

        assertThat(outcome(succeeded)).isEqualTo("moved");
        assertThat(stage(lead)).isEqualTo("done");
    }

    // A step's own message

    @Test
    void aStepsOwnMessageIsQueuedForItsLeadOrStopsTheStepWhenItHasNone() {
        Shop shop = shop(config(
                "\"steps\": [{\"type\": \"review_request\", \"params\": {\"message\": {\"text\": \"Test text\"}}}]"));
        UUID lead = lead(shop, true);
        steps.plan(lead, "review_request", new Send("send_review_request"));

        process(shop, event(shop, lead, "message.received"));

        UUID entry = entry(lead);
        assertThat(admin.sql("""
                                select a.type || '|' || a.idempotency_key || '|' || a.status || '|'
                                       || (a.recipient_contact_id is not null) || '|' || m.lead_id || '|' || m.body
                                from northstar.actions a
                                join northstar.messages m on m.id = cast(a.payload ->> 'messageId' as uuid)
                                where a.lead_id = :lead""").param("lead", lead).query(String.class).single())
                .as("one send for the lead, under the step's key, of the step's own words")
                .isEqualTo(
                        "whatsapp.send|step:" + entry + ":0:send_review_request|pending|true|" + lead + "|Test text");
        assertThat(runs(entry)).containsExactly("0|review_request|started|");

        Shop none = shop(config("\"steps\": [{\"type\": \"review_request\"}]"));
        UUID silent = lead(none, true);
        steps.plan(silent, "review_request", new Send("send_review_request"));
        process(none, event(none, silent, "message.received"));

        assertThat(runs(entry(silent))).containsExactly("0|review_request|stopped|message_missing");
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", silent))
                .isZero();
    }

    @Test
    void closesFakeRunsTheRealExecutorUnlessATestPlansMore() {
        String config = config(
                "\"steps\": [{\"type\": \"close\", \"params\": {\"message\": {\"text\": \"Test text\"}}}],"
                        + " \"exits\": [{\"to\": \"done\", \"on\": \"action.succeeded\", \"action\": \"send_purchase_event\"}]");
        Shop shop = shop(config);
        UUID unplanned = lead(shop, true);
        UUID planned = lead(shop, true);
        steps.plan(planned, "close", new Real(), create("send_purchase_event"));

        process(shop, event(shop, unplanned, "message.received"));
        process(shop, event(shop, planned, "message.received"));

        assertThat(stepActions(unplanned)).containsExactly("whatsapp.send|send_thank_you");
        assertThat(stepActions(planned))
                .as("the real thank-you, and the Purchase event step 7.3 adds")
                .containsExactlyInAnyOrder("whatsapp.send|send_thank_you", "test.fake|send_purchase_event");
        UUID succeeded = succeed(shop, action(entry(planned), 0, "send_purchase_event"));
        process(shop, succeeded);
        assertThat(stage(planned)).isEqualTo("done");
    }

    // An executor that throws

    @Test
    void anExecutorThatThrowsLeavesNothingBehindAndItsEventIsTriedAgain() {
        Shop shop = shop(config("\"steps\": [{\"type\": \"delivery\"}]"));
        UUID lead = lead(shop, true);
        steps.plan(lead, "delivery", create("send_delivery"), new Throw());
        UUID message = event(shop, lead, "message.received");

        process(shop, message);

        assertThat(attempt(message)).isEqualTo("1|processing_failed|unprocessed");
        assertLeftAsItWas(lead);

        steps.plan(lead, "delivery", create("send_quote"));
        retryNow(message);
        process(shop, message);

        assertThat(attempt(message))
                .as("an action name of another type is a bug too")
                .isEqualTo("2|processing_failed|unprocessed");
        assertLeftAsItWas(lead);

        steps.plan(lead, "delivery", create("send_delivery"));
        retryNow(message);
        process(shop, message);

        assertThat(admin.sql("select outcome from northstar.events where id = :id")
                        .param("id", message)
                        .query(String.class)
                        .single())
                .isEqualTo("moved");
        assertThat(runs(entry(lead))).containsExactly("0|delivery|started|");
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", lead))
                .isOne();
    }

    private void assertLeftAsItWas(UUID lead) {
        assertThat(stage(lead)).as("the move rolled back with the step").isEqualTo("new");
        assertThat(count("select count(*) from northstar.step_runs where lead_id = :id", lead))
                .isZero();
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", lead))
                .isZero();
        assertThat(count("select count(*) from northstar.timeline_events where lead_id = :id and type = 'step'", lead))
                .isZero();
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member owner) {}

    private Shop shop(String config) {
        TestData.Member owner = data.member("admin");
        // Automatic mode, so that every type's actions run; approval is its own test below (step 3.7a).
        data.approvalMode(owner.tenantId(), false);
        data.workflow(owner.tenantId(), config);
        return new Shop(owner.tenantId(), owner);
    }

    /** New moves to Work on a message; Work holds these members (its steps, exits, approval); Done ends it. */
    private static String config(String work) {
        return """
                {"schema_version": 2, "template": "shoot_production",
                 "stages": [
                   {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
                   {"key": "work", "name": "Work", WORK},
                   {"key": "done", "name": "Done"},
                   {"key": "needs_human"}
                 ]}""".replace("WORK", work);
    }

    /** A step of this type with the parameters it requires (a payment's kind). */
    private static String step(String type) {
        if ("payment".equals(type)) return "{\"type\": \"payment\", \"params\": {\"kind\": \"full\"}}";
        // A delivery waits for staff in automatic mode too, unless its step says otherwise (step 3.7a, section 9).
        if ("delivery".equals(type)) return "{\"type\": \"delivery\", \"params\": {\"requires_approval\": false}}";
        return "{\"type\": \"" + type + "\"}";
    }

    /** Creates the named action as its executor will: to the client for a send to the client, else to no one. */
    private static Does create(String name) {
        boolean toClient = TO_THE_CLIENT.contains(name);
        return new Create(name, toClient ? FakeActionHandlers.CONTACT_TYPE : FakeActionHandlers.TYPE, toClient);
    }

    /** A lead in New for a new contact, with a conversation or none, on the business's current version. */
    private UUID lead(Shop shop, boolean withConversation) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = withConversation ? data.conversation(shop.tenant(), contact, null) : null;
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        select :t, :contact, :conversation, current_version_id, 'new', 'direct', gen_random_uuid()
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .query(UUID.class)
                .single();
    }

    private UUID event(Shop shop, UUID lead, String type) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private void process(Shop shop, UUID event) {
        job.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    /** Runs the action, which the fake provider answers with success, and returns its action.succeeded event. */
    private UUID succeed(Shop shop, UUID action) {
        executeAction.run(new ExecuteAction(shop.tenant(), action));
        return eventByKey("action.succeeded:" + action);
    }

    /** Makes a failed event's next attempt due now. */
    private void retryNow(UUID event) {
        admin.sql("update northstar.events set next_attempt_at = now() - interval '1 second' where id = :id")
                .param("id", event)
                .update();
    }

    /** attempts|error code|processed or not, of an event. */
    private String attempt(UUID event) {
        return admin.sql("""
                        select attempts || '|' || coalesce(error_code, '') || '|'
                               || case when processed_at is null then 'unprocessed' else 'processed' end
                        from northstar.events where id = :id""").param("id", event).query(String.class).single();
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    private UUID entry(UUID lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    /** index|type|status|reason, in step order. */
    private List<String> runs(UUID entry) {
        return admin.sql("""
                        select step_index || '|' || step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where stage_entry_id = :entry order by step_index""").param("entry", entry).query(String.class).list();
    }

    private UUID action(UUID entry, int index, String name) {
        return admin.sql("""
                        select id from northstar.actions
                        where stage_entry_id = :entry and step_index = :index and step_action = :name""")
                .param("entry", entry)
                .param("index", index)
                .param("name", name)
                .query(UUID.class)
                .single();
    }

    /** key|lead|stage entry|step index|step action|status|contact or none. */
    private String actionRow(UUID action) {
        return admin.sql("""
                        select idempotency_key || '|' || lead_id || '|' || stage_entry_id || '|' || step_index || '|'
                               || step_action || '|' || status || '|'
                               || case when recipient_contact_id is null then 'none' else 'contact' end
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** type|step action of each of the lead's actions. */
    private List<String> stepActions(UUID lead) {
        return admin.sql("select type || '|' || step_action from northstar.actions where lead_id = :lead")
                .param("lead", lead)
                .query(String.class)
                .list();
    }

    private String statusAndMode(UUID action) {
        return admin.sql("select status || '|' || mode from northstar.actions where id = :id")
                .param("id", action)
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

    /** summary|from>to|trigger|ref table of each stage change after the lead's creation, oldest first. */
    private List<String> moveRows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || (data->>'from') || '>' || (data->>'to') || '|'
                               || coalesce(data->>'trigger', '') || '|' || coalesce(ref_table, '')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'stage_changed' and data->>'from' is not null
                        order by occurred_at, id""").param("lead", lead).query(String.class).list();
    }

    private long count(String sql, UUID id) {
        return admin.sql(sql).param("id", id).query(Long.class).single();
    }
}
