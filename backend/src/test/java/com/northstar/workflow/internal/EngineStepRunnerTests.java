package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.FakeProvider;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.Actions;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.StepRun;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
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
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The step runner (step 3.5a, workflow-spec.md sections 2, 3, 5 and 6) through the engine's event processor, against
 * Postgres with RLS on, with the fake executors ({@link FakeStepExecutors}; score creates nothing, schedule hold_slot,
 * quote send_quote): steps in order, each after the previous one finishes; skipped by a condition, waiting on an
 * unknown one (a type not built is {@link StepExecutorsTests}'s, as every type has a fake here); stopped by a failed or
 * cancelled action; a step's action moving the lead (action.succeeded), a late one moving nothing and a
 * restored stage entry moving it after all; Needs Human's flag and pause; a closing lead's sends cancelled; nothing
 * started while automation is paused; a lead with no conversation; P1, P10 and W36.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
@ExtendWith(OutputCaptureExtension.class)
class EngineStepRunnerTests {

    /**
     * Scored runs score (nothing of its own), schedule (hold_slot) and quote (send_quote, to the client), and moves to
     * Quoted when the quote is sent; Quoted's job step creates nothing. A repeat customer skips the schedule step.
     */
    static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New",
                "exits": [{"to": "scored", "on": "message.received"}, {"to": "scored", "on": "lead.created"}]},
               {"key": "scored", "name": "Scored",
                "steps": [{"type": "score"}, {"type": "schedule"}, {"type": "quote", "params": {"validity_days": 7}}],
                "exits": [{"to": "quoted", "on": "action.succeeded", "action": "send_quote"}]},
               {"key": "quoted", "name": "Quoted", "steps": [{"type": "job"}]},
               {"key": "lost"},
               {"key": "needs_human"}
             ],
             "step_conditions": [{"step": "schedule", "skip_if": {"eq": ["is_repeat_customer", true]}}]}""";

    private final ProcessEngineEventHandler job;
    private final ExecuteActionHandler executeAction;
    private final StepRunner runner;
    private final EngineEventRows eventRows;
    private final WorkflowGraphs graphs;
    private final LeadMoves moves;
    private final Actions actions;
    private final FakeProvider provider;
    private final ClosedActionRecorder closed;
    private final FakeStepExecutors.FakeSteps steps;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    EngineStepRunnerTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired StepRunner runner,
            @Autowired EngineEventRows eventRows,
            @Autowired WorkflowGraphs graphs,
            @Autowired LeadMoves moves,
            @Autowired Actions actions,
            @Autowired FakeProvider provider,
            @Autowired ClosedActionRecorder closed,
            @Autowired FakeStepExecutors.FakeSteps steps,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.executeAction = executeAction;
        this.runner = runner;
        this.eventRows = eventRows;
        this.graphs = graphs;
        this.moves = moves;
        this.actions = actions;
        this.provider = provider;
        this.closed = closed;
        this.steps = steps;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private record Shop(UUID tenant, TestData.Member owner, UUID workflow, UUID version) {}

    private Shop shop(String config) {
        TestData.Member owner = data.member("admin");
        // Automatic mode: the subject is the runner, and the quote's send would otherwise wait for review (step 3.7a).
        data.approvalMode(owner.tenantId(), false);
        TestData.Published published = data.workflow(owner.tenantId(), config);
        return new Shop(owner.tenantId(), owner, published.workflowId(), published.versionId());
    }

    @Test
    void theConfigIsOneFormatV2Accepts() {
        assertThat(ConfigValidator.validate(ConfigJson.stored(CONFIG), "shoot_production"))
                .isEmpty();
    }

    // In order, each after the previous one

    @Test
    void stepsRunInOrderEachAfterThePreviousFinishesAndTheQuotesSendMovesTheLead() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new", true);

        process(shop, event(shop, lead, "message.received", "{}"));

        assertThat(stage(lead)).isEqualTo("scored");
        UUID scored = entry(lead);
        assertThat(runs(scored)).containsExactly("0|score|finished|", "1|schedule|started|");
        UUID hold = action(scored, 1, "hold_slot");
        assertThat(actionRow(hold))
                .as("its key, lead, stage entry and step; an internal action has no recipient")
                .isEqualTo("step:" + scored + ":1:hold_slot|" + lead + "|" + scored + "|1|hold_slot|pending|none");

        UUID holdDone = succeed(shop, hold);
        process(shop, holdDone);

        assertThat(outcome(holdDone)).as("no exit waits for hold_slot").isEqualTo("no_exit");
        assertThat(stage(lead)).isEqualTo("scored");
        assertThat(runs(scored)).containsExactly("0|score|finished|", "1|schedule|finished|", "2|quote|started|");
        UUID quote = action(scored, 2, "send_quote");
        assertThat(actionRow(quote)).endsWith("|2|send_quote|pending|contact");

        UUID quoteDone = succeed(shop, quote);
        process(shop, quoteDone);

        assertThat(outcome(quoteDone)).isEqualTo("moved");
        assertThat(stage(lead)).isEqualTo("quoted");
        assertThat(moveRows(lead))
                .containsExactly(
                        "exit|new>scored|message.received|events", "exit|scored>quoted|action.succeeded|events");
        assertThat(runs(entry(lead)))
                .as("job creates nothing: finished at once")
                .containsExactly("0|job|finished|");
        assertThat(stepRows(lead))
                .containsExactly(
                        "started|scored|0|score|",
                        "finished|scored|0|score|",
                        "started|scored|1|schedule|",
                        "finished|scored|1|schedule|",
                        "started|scored|2|quote|",
                        "started|quoted|0|job|",
                        "finished|quoted|0|job|");
        StepRun quoteRun = runOf(lead, "quote");
        assertThat(quoteRun.paramsJson()).isEqualTo("{\"validity_days\":7}");
        assertThat(quoteRun.conversationId()).isNotNull();
        assertThat(quoteRun.stageEntryId()).isEqualTo(scored);
    }

    @Test
    void aConditionSkipsAStepAndAnUnknownOneMakesItWait(CapturedOutput output) {
        Shop shop = shop(CONFIG);
        UUID returning = data.contact(shop.tenant());
        admin.sql("""
                        insert into northstar.leads (tenant_id, contact_id, workflow_version_id, stage, origin, closed_at)
                        values (:t, :c, :v, 'completed', 'direct', now())""")
                .param("t", shop.tenant())
                .param("c", returning)
                .param("v", shop.version())
                .update();
        UUID repeat = leadOf(shop, returning, "new", true);

        process(shop, event(shop, repeat, "message.received", "{}"));

        assertThat(runs(entry(repeat)))
                .as("a repeat customer skips the schedule step, and the quote starts at once")
                .containsExactly("0|score|finished|", "1|schedule|skipped|condition_false", "2|quote|started|");

        Shop unknown = shop(CONFIG.replace(
                "{\"step\": \"schedule\", \"skip_if\": {\"eq\": [\"is_repeat_customer\", true]}}",
                "{\"step\": \"quote\", \"enabled_if\": {\"gte\": [\"amount_due\", 0]}}"));
        UUID lead = lead(unknown, "new", true);
        process(unknown, event(unknown, lead, "message.received", "{}"));
        process(unknown, succeed(unknown, action(entry(lead), 1, "hold_slot")));

        assertThat(runs(entry(lead)))
                .as("the amount due cannot be known yet: the quote waits")
                .containsExactly("0|score|finished|", "1|schedule|finished|");
        assertThat(output.getAll())
                .contains("step.waiting lead_id=" + lead + " stage_entry_id=" + entry(lead)
                        + " step_index=2 step_type=quote reason=condition_unknown");
    }

    @Test
    void aFailedOrCancelledActionStopsTheRunAtItsStep() {
        Shop shop = shop(CONFIG);
        UUID failing = lead(shop, "new", true);
        process(shop, event(shop, failing, "message.received", "{}"));
        UUID hold = action(entry(failing), 1, "hold_slot");
        provider.script("step:" + entry(failing) + ":1:hold_slot", FakeCall.rejected("invalid_request"));

        run(shop, hold);
        UUID failed = eventByKey("action.failed:" + hold);
        process(shop, failed);

        assertThat(outcome(failed)).isEqualTo("no_exit");
        assertThat(runs(entry(failing))).containsExactly("0|score|finished|", "1|schedule|stopped|action_failed");

        UUID optedOut = lead(shop, "new", true);
        admin.sql("""
                        update northstar.contacts
                        set consent_state = 'opted_out', opt_out_at = now(), last_opt_out_at = now()
                        where id = (select contact_id from northstar.leads where id = :lead)""").param("lead", optedOut).update();
        process(shop, event(shop, optedOut, "message.received", "{}"));
        process(shop, succeed(shop, action(entry(optedOut), 1, "hold_slot")));

        assertThat(runs(entry(optedOut)))
                .as("the quote's send is cancelled at creation for an opted-out client")
                .containsExactly("0|score|finished|", "1|schedule|finished|", "2|quote|stopped|action_cancelled");
    }

    @Test
    void P1_anEventProcessedTwiceAndStepsRunTwiceCreateOneActionAndOneRunEach() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new", true);
        UUID message = event(shop, lead, "message.received", "{}");

        process(shop, message);
        process(shop, message);
        for (int i = 0; i < 2; i++) {
            asSystem(shop, () -> {
                EngineEventRows.LeadRef ref = eventRows.lead(lead).orElseThrow();
                runner.drive(
                        lead,
                        ref,
                        graphs.forLead(shop.tenant(), shop.version(), lead).orElseThrow(),
                        Instant.now());
                return null;
            });
        }

        assertThat(runs(entry(lead))).containsExactly("0|score|finished|", "1|schedule|started|");
        assertThat(admin.sql("select count(*) from northstar.actions where lead_id = :lead")
                        .param("lead", lead)
                        .query(Long.class)
                        .single())
                .isEqualTo(1L);
        assertThat(steps.runs().stream().filter(run -> run.leadId().equals(lead)))
                .as("each executor started once")
                .hasSize(2);
    }

    // Stage entries

    @Test
    void aLateResultMovesNothingAndTheRestoredEntryStillMovesOnAfterTheHandBack() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new", true);
        process(shop, event(shop, lead, "message.received", "{}"));
        UUID scored = entry(lead);
        process(shop, succeed(shop, action(scored, 1, "hold_slot")));
        UUID quote = action(scored, 2, "send_quote");

        memberMove(shop, lead, "needs_human", MoveReason.CLIENT_REQUEST);
        assertThat(conversation(lead)).isEqualTo("needs_human=true|paused=true|taken_over=false");
        UUID late = succeed(shop, quote);
        process(shop, late);

        assertThat(outcome(late))
                .as("its entry is Scored's, the lead is in Needs Human")
                .isEqualTo("stale_entry");
        assertThat(stage(lead)).isEqualTo("needs_human");

        memberMove(shop, lead, "scored", MoveReason.HANDED_BACK);

        assertThat(stage(lead))
                .as("the hand back restores Scored's entry, where the quote has been sent")
                .isEqualTo("quoted");
        assertThat(conversation(lead)).isEqualTo("needs_human=false|paused=false|taken_over=false");
        assertThat(moveRows(lead))
                .containsExactly(
                        "exit|new>scored|message.received|events",
                        "needs_human|scored>needs_human|staff.action|events",
                        "hand_back|needs_human>scored|staff.action|events",
                        "exit|scored>quoted|action.succeeded|events");
        assertThat(admin.sql("select count(*) from northstar.actions where lead_id = :lead")
                        .param("lead", lead)
                        .query(Long.class)
                        .single())
                .as("nothing ran twice")
                .isEqualTo(2L);
    }

    // Side stages

    @Test
    void needsHumanFlagsAndPausesTheConversationAndATakeOverKeepsItPausedWhenTheLeadLeaves() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new", true);
        process(shop, event(shop, lead, "message.received", "{}"));
        takeOver(lead, shop.owner().membershipId());

        process(shop, event(shop, lead, "staff.action", staffAction("take_over", shop)));

        assertThat(stage(lead)).isEqualTo("needs_human");
        assertThat(conversation(lead)).isEqualTo("needs_human=true|paused=true|taken_over=true");

        memberMove(shop, lead, "scored", MoveReason.HANDED_BACK);

        assertThat(stage(lead)).isEqualTo("scored");
        assertThat(conversation(lead))
                .as("the flag is cleared; the member's take over keeps automation paused")
                .isEqualTo("needs_human=false|paused=true|taken_over=true");
    }

    @Test
    void aClosingStageCancelsTheLeadsActionsToTheClientAndLeavesItsOwnWork() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new", true);
        process(shop, event(shop, lead, "message.received", "{}"));
        process(shop, succeed(shop, action(entry(lead), 1, "hold_slot")));
        UUID quote = action(entry(lead), 2, "send_quote");
        UUID internal = asSystem(
                shop,
                () -> actions.create(new NewAction(
                                FakeActionHandlers.TYPE,
                                "test:" + UUID.randomUUID(),
                                ActionMode.AUTOMATIC,
                                ActionApproval.NONE,
                                "{}",
                                lead,
                                null,
                                null))
                        .action()
                        .id());

        memberMove(shop, lead, "lost", MoveReason.CLIENT_DECLINED);

        assertThat(status(quote)).isEqualTo("cancelled|lead_closed");
        assertThat(closed.of(quote)).containsExactly("cancelled|lead_closed|true");
        assertThat(status(internal))
                .as("an action that messages nobody finishes")
                .isEqualTo("pending|");
    }

    @Test
    void enteringCompletedLeavesTheLeadsSendsToTheClient() {
        Shop shop = shop("""
                {"schema_version": 2, "template": "shoot_production",
                 "stages": [
                   {"key": "new", "name": "New", "exits": [{"to": "completed", "on": "message.received"}]},
                   {"key": "completed"},
                   {"key": "needs_human"}
                 ]}""");
        UUID lead = lead(shop, "new", true);
        UUID contact = admin.sql("select contact_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
        UUID send = asSystem(
                shop,
                () -> actions.create(new NewAction(
                                FakeActionHandlers.CONTACT_TYPE,
                                "test:" + UUID.randomUUID(),
                                ActionMode.AUTOMATIC,
                                ActionApproval.NONE,
                                "{}",
                                lead,
                                null,
                                contact))
                        .action()
                        .id());

        process(shop, event(shop, lead, "message.received", "{}"));

        assertThat(stage(lead)).isEqualTo("completed");
        assertThat(status(send))
                .as("only Junk, Lost and Cancelled cancel the lead's sends (section 3, step 3.6a)")
                .isEqualTo("pending|");
    }

    @Test
    void whileAutomationIsPausedNoStepStartsAndTheRestRunOnceItResumes() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new", true);
        takeOver(lead, shop.owner().membershipId());

        memberMove(shop, lead, "scored", MoveReason.CLIENT_REQUEST);

        assertThat(stage(lead)).isEqualTo("scored");
        assertThat(runs(entry(lead))).as("taken over: nothing starts").isEmpty();

        admin.sql("""
                        update northstar.conversations
                        set automation_paused = false, taken_over_by_membership_id = null, taken_over_at = null
                        where id = (select conversation_id from northstar.leads where id = :lead)""").param("lead", lead).update();
        UUID handBack = event(shop, lead, "staff.action", staffAction("hand_back", shop));
        process(shop, handBack);

        assertThat(outcome(handBack)).as("the lead was not in Needs Human").isEqualTo("unchanged");
        assertThat(runs(entry(lead)))
                .as("the stage's steps run once automation resumes")
                .containsExactly("0|score|finished|", "1|schedule|started|");
    }

    @Test
    void aLeadWithNoConversationHasNothingToFlagAndItsStepsStillRun() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new", false);

        process(
                shop,
                event(
                        shop,
                        lead,
                        "lead.created",
                        "{\"origin\": \"manual\", \"membership_id\": \""
                                + shop.owner().membershipId() + "\"}"));

        assertThat(stage(lead)).isEqualTo("scored");
        assertThat(runs(entry(lead))).containsExactly("0|score|finished|", "1|schedule|started|");
        assertThat(runOf(lead, "schedule").conversationId()).isNull();

        memberMove(shop, lead, "needs_human", MoveReason.CLIENT_REQUEST);
        memberMove(shop, lead, "scored", MoveReason.HANDED_BACK);

        assertThat(stage(lead)).isEqualTo("scored");
        assertThat(processedOutcomes(lead))
                .as("nothing failed")
                .doesNotContain("failed")
                .contains("member_move");
    }

    // Versions and context

    @Test
    void W36_aLeadRunsTheStepsOfItsOwnVersion() {
        Shop shop = shop(CONFIG);
        UUID onV1 = lead(shop, "new", true);
        UUID version2 = data.publish(
                shop.tenant(),
                shop.workflow(),
                2,
                CONFIG.replace(
                        "\"steps\": [{\"type\": \"score\"}, {\"type\": \"schedule\"}, {\"type\": \"quote\","
                                + " \"params\": {\"validity_days\": 7}}]",
                        "\"steps\": [{\"type\": \"quote\"}]"));
        UUID onV2 = lead(new Shop(shop.tenant(), shop.owner(), shop.workflow(), version2), "new", true);

        process(shop, event(shop, onV1, "message.received", "{}"));
        process(shop, event(shop, onV2, "message.received", "{}"));

        assertThat(runs(entry(onV1))).containsExactly("0|score|finished|", "1|schedule|started|");
        assertThat(runs(entry(onV2))).as("version 2 quotes at once").containsExactly("0|quote|started|");
    }

    @Test
    void P10_theStepRunnerNeedsATenantContext() {
        EngineEventRows.LeadRef lead =
                new EngineEventRows.LeadRef(UUID.randomUUID(), null, UUID.randomUUID(), "scored", UUID.randomUUID());
        WorkflowGraph graph = WorkflowGraph.parse(CONFIG).graph();

        assertThatThrownBy(() -> runner.drive(UUID.randomUUID(), lead, graph, Instant.now()))
                .isInstanceOf(MissingTenantContextException.class);
    }

    // Helpers

    /** A lead in this stage for a new contact (with a conversation, or none), with a stage entry of its own. */
    private UUID lead(Shop shop, String stage, boolean withConversation) {
        return leadOf(shop, data.contact(shop.tenant()), stage, withConversation);
    }

    private UUID leadOf(Shop shop, UUID contact, String stage, boolean withConversation) {
        UUID conversation = withConversation ? data.conversation(shop.tenant(), contact, null) : null;
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :contact, :conversation, :version, :stage, 'direct', gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", shop.version())
                .param("stage", stage)
                .query(UUID.class)
                .single();
    }

    private UUID event(Shop shop, UUID lead, String type, String payload) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, cast(:payload as jsonb), now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .param("payload", payload)
                .query(UUID.class)
                .single();
    }

    private static String staffAction(String action, Shop shop) {
        return "{\"action\": \"" + action + "\", \"membership_id\": \""
                + shop.owner().membershipId() + "\"}";
    }

    private void process(Shop shop, UUID eventId) {
        asWorker(() -> job.run(new ProcessEngineEvent(shop.tenant(), eventId)));
    }

    private void run(Shop shop, UUID actionId) {
        asWorker(() -> executeAction.run(new ExecuteAction(shop.tenant(), actionId)));
    }

    /** Runs the action, which the fake provider answers with success, and returns its action.succeeded event. */
    private UUID succeed(Shop shop, UUID actionId) {
        run(shop, actionId);
        return eventByKey("action.succeeded:" + actionId);
    }

    /** A member's move by the business's admin, then the engine's processing of its staff.action event. */
    private void memberMove(Shop shop, UUID lead, String to, MoveReason reason) {
        int version = admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead)
                .query(Integer.class)
                .single();
        asAdmin(shop, () -> moves.move(lead, to, version, reason, false));
        UUID moved = admin.sql("""
                        select id from northstar.events
                        where lead_id = :lead and type = 'staff.action' and processed_at is null
                        order by received_at desc limit 1""").param("lead", lead).query(UUID.class).single();
        process(shop, moved);
    }

    private void takeOver(UUID lead, UUID membership) {
        admin.sql("""
                        update northstar.conversations
                        set automation_paused = true, taken_over_by_membership_id = :m, taken_over_at = now()
                        where id = (select conversation_id from northstar.leads where id = :lead)""").param("m", membership).param("lead", lead).update();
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

    private <T> T asSystem(Shop shop, Supplier<T> work) {
        return SystemScope.call(shop.tenant(), () -> transactions.execute(status -> work.get()));
    }

    private <T> T asAdmin(Shop shop, Supplier<T> work) {
        TenantContext context = new TenantContext(shop.tenant(), shop.owner().userId(), Role.ADMIN);
        return TenantScope.call(context, () -> transactions.execute(status -> work.get()));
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

    /** status|cancel reason. */
    private String status(UUID action) {
        return admin.sql("select status || '|' || coalesce(cancel_reason, '') from northstar.actions where id = :id")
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

    private List<String> processedOutcomes(UUID lead) {
        return admin.sql("select outcome from northstar.events where lead_id = :lead and processed_at is not null")
                .param("lead", lead)
                .query(String.class)
                .list();
    }

    /** needs_human|automation_paused|taken over, of the lead's conversation. */
    private String conversation(UUID lead) {
        return admin.sql("""
                        select 'needs_human=' || c.needs_human || '|paused=' || c.automation_paused
                               || '|taken_over=' || (c.taken_over_at is not null)
                        from northstar.conversations c join northstar.leads l on l.conversation_id = c.id
                        where l.id = :lead""").param("lead", lead).query(String.class).single();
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

    /** summary|stage|index|type|reason of each step row, oldest first. */
    private List<String> stepRows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || (data->>'stage') || '|' || (data->>'step_index') || '|'
                               || (data->>'step_type') || '|' || coalesce(data->>'reason', '')
                        from northstar.timeline_events where lead_id = :lead and type = 'step'
                        order by occurred_at, id""").param("lead", lead).query(String.class).list();
    }

    private StepRun runOf(UUID lead, String type) {
        return steps.runs().stream()
                .filter(run -> run.leadId().equals(lead) && run.stepType().equals(type))
                .findFirst()
                .orElseThrow();
    }
}
