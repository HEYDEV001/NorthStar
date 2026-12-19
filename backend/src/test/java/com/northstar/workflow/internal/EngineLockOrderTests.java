package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.ai.AiService;
import com.northstar.api.ApiException;
import com.northstar.contacts.ContactConsent;
import com.northstar.contacts.ConversationControl;
import com.northstar.contacts.OutboundContent;
import com.northstar.fakes.FakeAiService;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.Gate;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.Attention;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.DeleteReason;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.HeldAutomation;
import com.northstar.workflow.LeadAdministration;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.LeadScores;
import com.northstar.workflow.LeadTasks;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.OutboundCancellation;
import com.northstar.workflow.ReassignReason;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The engine's lock order (step 3.5a, workflow-spec.md section 6) against everything else that locks one contact's
 * rows: the engine moving a lead whose new stage starts a step (contact shared, conversation, lead, action), a writer in
 * the inbound job's order (contact, conversation, then the lead), a take over (contact shared, conversation) and an
 * opt-out's cancellation (contact, then actions), all at once, five rounds. Since step 3.5b also a step that sends the
 * client its message (the message and its send, after the lead), against the same paths and a delivery status of the
 * lead's earlier message (that message, then the lead's key for its event). Since step 3.7b also a member's decision on
 * the lead's action waiting for review (the lead, then the action, then its closing), against the engine, a take over
 * and an opt-out. Since step 3.7c also a member's edit of the lead's send waiting for review (the send's contact
 * shared and its conversation, then the lead, the action, its replacement and the draft's closing), against the same
 * paths. Since step 3.7d also the decided action's first approval reminder firing (the reminder alone, reading the
 * action), against the decision, which cancels its reminders after the action. Since step 3.8b also a member's Retry
 * of a step stopped on its failed send (the send's contact shared and its conversation, then the lead, the run, the
 * replaced action and its replacement) and a member's Skip of a step stopped with a draft waiting (the lead's
 * conversation, then the lead, the run and the draft), against the engine, a take over and an opt-out. Since step 3.8c
 * also a resume of the business's automation (its row, then its held actions, skipping any locked), against the engine,
 * a take over, an opt-out and a claim of the held send. Since step 3.9a also an admin's reassignment of the lead (the new
 * assignee's membership shared, the contact shared, the conversation, the lead) and an admin's deletion of it (the
 * contact shared, the conversation, the lead, its timers, its actions and their messages), against the engine, a take
 * over, an opt-out and, for the deletion, a decision on the lead's draft. Since step 3.9b also a member's task change
 * (the lead, then an owner's membership shared, then the task), against a reassignment that moves the lead's open
 * tasks, a deletion and the engine's move to Lost that both cancel them, a take over and an opt-out. Since step 3.9c
 * also the engine's job step opening a task (the lead's row for every event, then the task, then its overdue timer), a
 * task's overdue timer firing (the timer alone, reading the task) and that task's completion (the lead, the task, then
 * its timer), against a reassignment, a deletion, a take over and an opt-out. Since step 3.11 also an admin's migration
 * of the lead (the engine's processing lock, the contact shared, the conversation, the lead, its timers and its draft),
 * against the engine, a take over and an opt-out. Since step 4.4c also an AI turn applying its answer (the contact
 * shared, the conversation, the lead, then its fields, its reply and its event), against the engine, a take over, an
 * opt-out (the contact, then its actions) and a member's stage move (the lead). Since step 4.6b also an AI score
 * applying its answer (the contact shared, the conversation, the lead, then its history row), against the same four. Since
 * step 4.7 also the engine handling the AI's hand-over (the contact shared, the conversation, the lead, then the
 * holding message and its send, then the conversation's pause) against a member's reply (the contact shared, the
 * conversation, its send, then the contact's holding messages), a take over, an opt-out and a member's stage move.
 * Each path takes its locks in the same
 * order, so none deadlocks: every one finishes, and the engine's event gets exactly one outcome.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
class EngineLockOrderTests {

    private static final int ROUNDS = 5;

    private final ProcessEngineEventHandler job;
    private final FireTimerHandler fireJob;
    private final Approvals approvals;
    private final Attention attention;
    private final AutomationSwitch automation;
    private final HeldAutomation held;
    private final ExecuteActionHandler executeAction;
    private final ClientMessages clients;
    private final ConversationControl control;
    private final OutboundCancellation cancellation;
    private final LeadAdministration leads;
    private final LeadTasks tasks;
    private final WorkflowMigrationService migrations;
    private final EngineEvents events;
    private final LeadMoves moves;
    private final ContactConsent consent;
    private final FakeAiService ai;
    private final FakeStepExecutors.FakeSteps steps;
    private final WhatsAppMessages whatsApp;
    private final TransactionTemplate transactions;
    private final JdbcClient appJdbc;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    EngineLockOrderTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired FireTimerHandler fireJob,
            @Autowired Approvals approvals,
            @Autowired Attention attention,
            @Autowired AutomationSwitch automation,
            @Autowired HeldAutomation held,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired ClientMessages clients,
            @Autowired ConversationControl control,
            @Autowired OutboundCancellation cancellation,
            @Autowired LeadAdministration leads,
            @Autowired LeadTasks tasks,
            @Autowired WorkflowMigrationService migrations,
            @Autowired EngineEvents events,
            @Autowired LeadMoves moves,
            @Autowired ContactConsent consent,
            @Autowired FakeAiService ai,
            @Autowired FakeStepExecutors.FakeSteps steps,
            @Autowired WhatsAppMessages whatsApp,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired JdbcClient appJdbc,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.fireJob = fireJob;
        this.approvals = approvals;
        this.attention = attention;
        this.automation = automation;
        this.held = held;
        this.executeAction = executeAction;
        this.clients = clients;
        this.control = control;
        this.cancellation = cancellation;
        this.leads = leads;
        this.tasks = tasks;
        this.migrations = migrations;
        this.events = events;
        this.moves = moves;
        this.consent = consent;
        this.ai = ai;
        this.steps = steps;
        this.whatsApp = whatsApp;
        this.transactions = new TransactionTemplate(transactionManager);
        this.appJdbc = appJdbc;
        this.postgres = postgres;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void theEngineTheInboundOrderATakeOverAndAnOptOutOnOneContactNeverDeadlock() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, EngineStepRunnerTests.CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                               stage_entry_id)
                            values (:t, :c, :v, :version, 'new', 'direct', gen_random_uuid()) returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .query(UUID.class)
                    .single();
            UUID message = admin.sql("""
                            insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                            values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')
                            returning id""")
                    .param("t", tenant)
                    .param("lead", lead)
                    .param("key", "message.received:" + UUID.randomUUID())
                    .query(UUID.class)
                    .single();
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        job.run(new ProcessEngineEvent(tenant, message));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        inboundOrder(contact, conversation, lead);
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        TenantScope.call(asOwner, () -> transactions.execute(status -> control.takeOver(conversation)));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    // As the inbound job's opt-out does: the contact first, then its actions.
                                    appJdbc.sql(
                                                    "select id from northstar.contacts where tenant_id = :t and id = :c for update")
                                            .param("t", tenant)
                                            .param("c", contact)
                                            .query(UUID.class)
                                            .single();
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isIn("moved", "automation_paused");
        }
    }

    /** Work's quote waits for review in approval mode (step 3.7a); a second message finds no exit there. */
    static final String REVIEW_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work", "steps": [{"type": "quote"}]},
               {"key": "needs_human"}
             ]}""";

    @Test
    void aDecisionTheEngineATakeOverAndAnOptOutOnOneLeadNeverDeadlock() throws Exception {
        // The setup runs the engine's job on this thread, as a worker would: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            data.approvalMode(tenant, true);
            UUID version = data.workflow(tenant, REVIEW_CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                               stage_entry_id)
                            values (:t, :c, :v, :version, 'new', 'direct', gen_random_uuid()) returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .query(UUID.class)
                    .single();
            job.run(new ProcessEngineEvent(tenant, message(tenant, lead, "2 seconds")));
            UUID quote = admin.sql("select id from northstar.actions where lead_id = :lead and status = 'needs_review'")
                    .param("lead", lead)
                    .query(UUID.class)
                    .single();
            UUID reminder = admin.sql("select id from northstar.timers where action_id = :quote and attempt = 1")
                    .param("quote", quote)
                    .query(UUID.class)
                    .single();
            UUID message = message(tenant, lead, "1 second");
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);
            boolean reject = round % 2 == 1;

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        try {
                            // The lead, then the action, then (rejecting) its closing: section 9's order.
                            TenantScope.call(
                                    asOwner,
                                    () -> reject
                                            ? approvals.reject(quote, MoveReason.OTHER)
                                            : approvals.approve(quote));
                        } catch (ApiException refused) {
                            // The opt-out cancelled it first: already_decided, which is no deadlock.
                            assertThat(refused.code()).isEqualTo("already_decided");
                        }
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        // The reminder alone, then the action read without a lock (step 3.7d).
                        fireJob.run(new FireTimer(tenant, reminder));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        job.run(new ProcessEngineEvent(tenant, message));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        TenantScope.call(asOwner, () -> transactions.execute(status -> control.takeOver(conversation)));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    appJdbc.sql(
                                                    "select id from northstar.contacts where tenant_id = :t and id = :c for update")
                                            .param("t", tenant)
                                            .param("c", contact)
                                            .query(UUID.class)
                                            .single();
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            assertThat(admin.sql("select status from northstar.actions where id = :id")
                            .param("id", quote)
                            .query(String.class)
                            .single())
                    .as("round %d: decided or cancelled, never left waiting", round)
                    .isIn("pending", "cancelled");
            assertThat(admin.sql("select status from northstar.timers where id = :id")
                            .param("id", reminder)
                            .query(String.class)
                            .single())
                    .as("round %d: the reminder reminded before the decision, or ended with its action", round)
                    .isIn("done", "cancelled");
        }
    }

    @Test
    void anEditTheEngineATakeOverAndAnOptOutOnOneLeadNeverDeadlock() throws Exception {
        // The setup queues the draft as the engine does, on this thread: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, SEND_CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID entry = UUID.randomUUID();
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                               stage_entry_id)
                            values (:t, :c, :v, :version, 'new', 'direct', :entry) returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .param("entry", entry)
                    .query(UUID.class)
                    .single();
            // A step's text send that staff approve, queued through the engine's own port.
            UUID draft = SystemScope.call(
                    tenant,
                    () -> transactions.execute(status -> ((ClientMessages.Queued) clients.queue(
                                    new ClientMessages.Send(
                                            lead,
                                            conversation,
                                            entry,
                                            new NewAction.Step(0, "send_thank_you"),
                                            "step:" + entry + ":0:send_thank_you",
                                            ActionMode.APPROVAL,
                                            ActionApproval.STAFF),
                                    new ClientMessages.Message("Test text", null),
                                    ClientMessages.Choice.BY_WINDOW))
                            .action()
                            .id()));
            UUID message = message(tenant, lead, "1 second");
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        try {
                            // The send's contact (shared) and conversation, the lead, the action: section 6's order.
                            TenantScope.call(
                                    asOwner,
                                    () -> approvals.edit(draft, new ClientMessages.Edit.Text("Test edited text")));
                        } catch (ApiException refused) {
                            // Another path got there first (cancelled it, or moved and closed the lead): no deadlock.
                            assertThat(refused.code()).isIn("already_decided", "lead_closed", "action_stale");
                        }
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        job.run(new ProcessEngineEvent(tenant, message));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        TenantScope.call(asOwner, () -> transactions.execute(status -> control.takeOver(conversation)));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    appJdbc.sql(
                                                    "select id from northstar.contacts where tenant_id = :t and id = :c for update")
                                            .param("t", tenant)
                                            .param("c", contact)
                                            .query(UUID.class)
                                            .single();
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            assertThat(admin.sql("select status from northstar.actions where id = :id")
                            .param("id", draft)
                            .query(String.class)
                            .single())
                    .as("round %d: edited or cancelled, never left waiting", round)
                    .isEqualTo("cancelled");
        }
    }

    @Test
    void aRetryTheEngineATakeOverAndAnOptOutOnOneLeadNeverDeadlock() throws Exception {
        // The setup queues the send as the engine does, on this thread: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            Stopped stopped = stoppedClose(ActionMode.AUTOMATIC, ActionApproval.NONE);
            // Meta refused it for good, and the step stopped on it (as AttentionRetryTests drives it end to end).
            admin.sql("""
                            update northstar.actions
                            set status = 'failed', next_attempt_at = null, last_error_class = 'permanent',
                                last_error_code = 'invalid_parameter'
                            where id = :id""").param("id", stopped.action()).update();
            UUID run = stoppedRun(stopped, StepRunner.ACTION_FAILED);
            UUID message = message(stopped.tenant(), stopped.lead(), "1 second");
            TenantContext asOwner = stopped.asOwner();

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = racing(start, stopped, message, () -> {
                try {
                    // The send's contact (shared) and conversation, the lead, the run, the actions: section 6's order.
                    TenantScope.call(
                            asOwner,
                            () -> attention.retry(Attention.Kind.FAILED_ACTION, stopped.action(), UUID.randomUUID()));
                } catch (ApiException refused) {
                    // Another path got there first (paused, moved or closed the lead): no deadlock.
                    assertThat(refused.code())
                            .isIn(
                                    "automation_paused",
                                    "lead_closed",
                                    "lead_changed",
                                    "step_stale",
                                    "already_handled",
                                    "acknowledge_only");
                }
            });
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            List<String> retried = admin.sql("select status from northstar.actions where replaces_action_id = :id")
                    .param("id", stopped.action())
                    .query(String.class)
                    .list();
            assertThat(retried).as("round %d: at most one retry", round).hasSizeLessThanOrEqualTo(1);
            assertThat(admin.sql("select status from northstar.step_runs where id = :id")
                            .param("id", run)
                            .query(String.class)
                            .single())
                    .as("round %d: started again with its retry, or left stopped without one", round)
                    .isIn(retried.isEmpty() ? List.of("stopped") : List.of("started", "finished", "stopped"));
        }
    }

    @Test
    void aSkipTheEngineATakeOverAndAnOptOutOnOneLeadNeverDeadlock() throws Exception {
        // The setup queues the draft as the engine does, on this thread: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            Stopped stopped = stoppedClose(ActionMode.APPROVAL, ActionApproval.STAFF);
            // Listed as a stopped step: an earlier action of the step was cancelled, and its draft still waits.
            UUID run = stoppedRun(stopped, StepRunner.ACTION_CANCELLED);
            UUID message = message(stopped.tenant(), stopped.lead(), "1 second");
            TenantContext asOwner = stopped.asOwner();

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = racing(start, stopped, message, () -> {
                try {
                    // The lead's conversation, the lead, the run, the step's open actions: section 6's order.
                    TenantScope.call(
                            asOwner,
                            () -> attention.skip(
                                    Attention.Kind.STOPPED_STEP, run, MoveReason.OTHER, UUID.randomUUID()));
                } catch (ApiException refused) {
                    // The engine moved and closed the lead first: no deadlock.
                    assertThat(refused.code()).isIn("lead_closed", "lead_changed", "step_stale", "already_handled");
                }
            });
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            String runStatus = admin.sql("select status from northstar.step_runs where id = :id")
                    .param("id", run)
                    .query(String.class)
                    .single();
            String draft = admin.sql("select status from northstar.actions where id = :id")
                    .param("id", stopped.action())
                    .query(String.class)
                    .single();
            assertThat(runStatus + "|" + draft)
                    .as("round %d: skipped with its draft, or the opt-out cancelled the draft", round)
                    .isIn("skipped|skipped", "skipped|cancelled", "stopped|cancelled");
        }
    }

    @Test
    void aResumeTheEngineATakeOverAnOptOutAndAClaimOnOneBusinessNeverDeadlock() throws Exception {
        // The setup queues and claims the send as the engine and the worker do, on this thread: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            Stopped stopped = stoppedClose(ActionMode.AUTOMATIC, ActionApproval.NONE);
            TenantContext asOwner = stopped.asOwner();
            TenantScope.call(asOwner, () -> transactions.execute(status -> automation.pause()));
            executeAction.run(new ExecuteAction(stopped.tenant(), stopped.action()));
            assertThat(admin.sql("select last_error_code from northstar.actions where id = :id")
                            .param("id", stopped.action())
                            .query(String.class)
                            .single())
                    .as("round %d: held at its claim", round)
                    .isEqualTo(HeldAutomation.AUTOMATION_HELD);
            UUID message = message(stopped.tenant(), stopped.lead(), "1 second");

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = new java.util.ArrayList<>(racing(
                    start,
                    stopped,
                    message,
                    () ->
                            // The business's row, then its held actions in ID order, skipping a locked one (section 6).
                            TenantScope.call(
                                    asOwner,
                                    () -> transactions.execute(status -> {
                                        automation.resume();
                                        return held.release();
                                    }))));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                // The contact (shared), then the action: a claim, which the WhatsApp handler pauses here (not
                // connected) once released.
                executeAction.run(new ExecuteAction(stopped.tenant(), stopped.action()));
                return null;
            }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            assertThat(admin.sql("select automation_paused_at is null from northstar.tenants where id = :t")
                            .param("t", stopped.tenant())
                            .query(Boolean.class)
                            .single())
                    .as("round %d: resumed", round)
                    .isTrue();
            assertThat(admin.sql("""
                                    select status || '|' || coalesce(last_error_code, cancel_reason, '')
                                    from northstar.actions where id = :id""")
                            .param("id", stopped.action())
                            .query(String.class)
                            .single())
                    .as(
                            "round %d: released, cancelled, paused by its own attempt, or held by a claim that read the"
                                    + " switch first (which the action sweep releases): never left processing",
                            round)
                    .matches("pending\\|.*|cancelled\\|.*|paused\\|(integration_not_connected|automation_held)");
        }
    }

    @Test
    void aReassignmentTheEngineATakeOverAndAnOptOutOnOneLeadNeverDeadlock() throws Exception {
        // The setup queues the draft as the engine does, on this thread: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            Stopped stopped = stoppedClose(ActionMode.APPROVAL, ActionApproval.STAFF);
            UUID staff = data.membership(stopped.tenant(), data.user(), "staff", "active");
            UUID message = message(stopped.tenant(), stopped.lead(), "1 second");
            TenantContext asOwner = stopped.asOwner();

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = racing(start, stopped, message, () -> {
                try {
                    // The membership (shared), the contact (shared), the conversation, the lead: section 6's order.
                    TenantScope.call(
                            asOwner,
                            () -> transactions.execute(status ->
                                    leads.reassign(stopped.lead(), staff, ReassignReason.WORKLOAD, UUID.randomUUID())));
                } catch (ApiException refused) {
                    // The engine moved the lead on to Completed first: no deadlock.
                    assertThat(refused.code()).isEqualTo("lead_closed");
                }
            });
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            String lead = admin.sql("""
                            select coalesce(l.assigned_membership_id::text, '') || '|'
                                   || coalesce(c.assigned_membership_id::text, '') || '|' || (l.closed_at is null)
                            from northstar.leads l join northstar.conversations c on c.id = l.conversation_id
                            where l.id = :id""")
                    .param("id", stopped.lead())
                    .query(String.class)
                    .single();
            assertThat(lead)
                    .as("round %d: the lead and its conversation reassigned together, or closed first", round)
                    .isIn(staff + "|" + staff + "|true", staff + "|" + staff + "|false", "||false");
        }
    }

    @Test
    void W36_aMigrationTheEngineATakeOverAndAnOptOutOnOneLeadNeverDeadlock() throws Exception {
        // The setup queues the draft as the engine does, on this thread: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            Stopped stopped = stoppedClose(ActionMode.APPROVAL, ActionApproval.STAFF);
            UUID workflow = admin.sql("select workflow_id from northstar.workflow_versions where tenant_id = :t")
                    .param("t", stopped.tenant())
                    .query(UUID.class)
                    .single();
            UUID target = data.publish(stopped.tenant(), workflow, 2, STEP_CONFIG);
            UUID message = message(stopped.tenant(), stopped.lead(), "1 second");
            TenantContext asOwner = stopped.asOwner();
            List<String> outcome = new java.util.concurrent.CopyOnWriteArrayList<>();

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = racing(
                    start,
                    stopped,
                    message,
                    () -> outcome.add(TenantScope.call(
                                    asOwner,
                                    () -> migrations.migrate(
                                            workflow,
                                            2,
                                            List.of(stopped.lead()),
                                            null,
                                            UUID.randomUUID().toString()))
                            .value()
                            .leads()
                            .getFirst()
                            .outcome()));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            // Migrated first, or the engine closed it first; never failed on a lock.
            assertThat(outcome).as("round %d", round).singleElement().isIn("migrated", "lead_closed");
            UUID version = admin.sql("select workflow_version_id from northstar.leads where id = :id")
                    .param("id", stopped.lead())
                    .query(UUID.class)
                    .single();
            assertThat(version.equals(target))
                    .as("round %d: on the target exactly when migrated", round)
                    .isEqualTo(outcome.getFirst().equals("migrated"));
        }
    }

    @Test
    void aDeletionTheEngineATakeOverAnOptOutAndADecisionOnOneLeadNeverDeadlock() throws Exception {
        // The setup queues the draft as the engine does, on this thread: with no web request.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            Stopped stopped = stoppedClose(ActionMode.APPROVAL, ActionApproval.STAFF);
            UUID message = message(stopped.tenant(), stopped.lead(), "1 second");
            TenantContext asOwner = stopped.asOwner();

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = new java.util.ArrayList<>(racing(
                    start,
                    stopped,
                    message,
                    () ->
                            // The contact (shared), the conversation, the lead, its timers, its actions: section 6.
                            TenantScope.call(
                                    asOwner,
                                    () -> transactions.execute(status -> {
                                        leads.delete(stopped.lead(), DeleteReason.TEST_OR_SPAM);
                                        return null;
                                    }))));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                try {
                    // The lead, then the action: section 9's order.
                    TenantScope.call(asOwner, () -> approvals.approve(stopped.action()));
                } catch (ApiException refused) {
                    // The deletion or the opt-out got there first: no deadlock.
                    assertThat(refused.code()).isIn("already_decided", "not_found");
                }
                return null;
            }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            assertThat(admin.sql("select deleted_at is not null from northstar.leads where id = :id")
                            .param("id", stopped.lead())
                            .query(Boolean.class)
                            .single())
                    .as("round %d: deleted", round)
                    .isTrue();
            assertThat(admin.sql("select status from northstar.actions where id = :id")
                            .param("id", stopped.action())
                            .query(String.class)
                            .single())
                    .as("round %d: the draft, approved or not, never left to message the client", round)
                    .isEqualTo("cancelled");
        }
    }

    @Test
    void aTaskChangeAReassignmentADeletionTheEngineATakeOverAndAnOptOutOnOneLeadNeverDeadlock() throws Exception {
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, TASK_CONFIG).versionId();
            UUID assignee = data.membership(tenant, data.user(), "staff", "active");
            UUID next = data.membership(tenant, data.user(), "staff", "active");
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, assignee);
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                               stage_entry_id, assigned_membership_id)
                            values (:t, :c, :v, :version, 'work', 'direct', gen_random_uuid(), :a) returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .param("a", assignee)
                    .query(UUID.class)
                    .single();
            Stopped stopped = new Stopped(tenant, owner.userId(), contact, conversation, lead, null, null);
            TenantContext asOwner = stopped.asOwner();
            UUID owners = TenantScope.call(
                    asOwner,
                    () -> transactions.execute(status -> tasks.open(lead, "Approve", null, null, UUID.randomUUID())
                            .id()));
            TenantScope.call(
                    asOwner,
                    () -> transactions.execute(status -> tasks.open(lead, "Call", null, assignee, UUID.randomUUID())));
            UUID message = message(tenant, lead, "1 second");

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = new java.util.ArrayList<>(racing(start, stopped, message, () -> {
                try {
                    // The lead, then the task: section 6's order.
                    TenantScope.call(asOwner, () -> transactions.execute(status -> tasks.complete(owners)));
                } catch (ApiException refused) {
                    // The deletion or the move to Lost cancelled it first: no deadlock.
                    assertThat(refused.code()).isIn("not_found", "task_closed");
                }
            }));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                try {
                    // The lead, then the owner's membership (shared), then the new task.
                    TenantScope.call(
                            asOwner,
                            () -> transactions.execute(
                                    status -> tasks.open(lead, "Visit", null, assignee, UUID.randomUUID())));
                } catch (ApiException refused) {
                    assertThat(refused.code()).isIn("not_found", "lead_closed", "owner_cannot_see_lead");
                }
                return null;
            }));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                try {
                    // The membership (shared), the contact (shared), the conversation, the lead, its open tasks.
                    TenantScope.call(
                            asOwner,
                            () -> transactions.execute(
                                    status -> leads.reassign(lead, next, ReassignReason.WORKLOAD, UUID.randomUUID())));
                } catch (ApiException refused) {
                    assertThat(refused.code()).isIn("not_found", "lead_closed");
                }
                return null;
            }));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                // The contact (shared), the conversation, the lead, its open tasks, then its timers and actions.
                TenantScope.call(
                        asOwner,
                        () -> transactions.execute(status -> {
                            leads.delete(lead, DeleteReason.TEST_OR_SPAM);
                            return null;
                        }));
                return null;
            }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            assertThat(admin.sql("""
                                    select status || '|' || coalesce(cancel_reason, '') from northstar.tasks
                                    where lead_id = :lead and status <> 'done'""").param("lead", lead).query(String.class).list())
                    .as("round %d: no task left open on a deleted lead", round)
                    .allMatch(task -> task.equals("cancelled|lead_deleted") || task.equals("cancelled|lead_closed"));
        }
    }

    @Test
    void aJobStepsTasksAnOverdueTimerATaskChangeAReassignmentADeletionTheEngineATakeOverAndAnOptOutNeverDeadlock()
            throws Exception {
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, JOB_CONFIG).versionId();
            // Quiet hours far from now, so the overdue timer fires when its job runs.
            java.time.LocalTime now = java.time.LocalTime.now(java.time.ZoneOffset.UTC);
            admin.sql(
                            "update northstar.tenants set timezone = 'UTC', quiet_hours = cast(:quiet as jsonb) where id = :t")
                    .param(
                            "quiet",
                            "{\"start\": \"%s\", \"end\": \"%s\"}"
                                    .formatted(
                                            now.plusHours(12).withSecond(0).withNano(0),
                                            now.plusHours(13).withSecond(0).withNano(0)))
                    .param("t", tenant)
                    .update();
            UUID assignee = data.membership(tenant, data.user(), "staff", "active");
            UUID next = data.membership(tenant, data.user(), "staff", "active");
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, assignee);
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                               stage_entry_id, assigned_membership_id)
                            values (:t, :c, :v, :version, 'new', 'direct', gen_random_uuid(), :a) returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .param("a", assignee)
                    .query(UUID.class)
                    .single();
            Stopped stopped = new Stopped(tenant, owner.userId(), contact, conversation, lead, null, null);
            TenantContext asOwner = stopped.asOwner();
            // A task already past its due time, with its overdue timer.
            UUID late = TenantScope.call(
                    asOwner,
                    () -> transactions.execute(status -> tasks.open(
                                    lead, "Approve", Instant.now().minus(Duration.ofHours(5)), null, UUID.randomUUID())
                            .id()));
            UUID overdue = admin.sql("select id from northstar.timers where task_id = :task")
                    .param("task", late)
                    .query(UUID.class)
                    .single();
            // The engine's move into Work, whose job step opens a task for the assignee, with its overdue timer.
            UUID message = message(tenant, lead, "1 second");

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = new java.util.ArrayList<>(racing(start, stopped, message, () -> {
                try {
                    // The lead, then the task, then its overdue timer: section 6's order.
                    TenantScope.call(asOwner, () -> transactions.execute(status -> tasks.complete(late)));
                } catch (ApiException refused) {
                    assertThat(refused.code()).isIn("not_found", "task_closed");
                }
            }));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                // The overdue timer alone, reading the task.
                fireJob.run(new FireTimer(tenant, overdue));
                return null;
            }));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                try {
                    TenantScope.call(
                            asOwner,
                            () -> transactions.execute(
                                    status -> leads.reassign(lead, next, ReassignReason.WORKLOAD, UUID.randomUUID())));
                } catch (ApiException refused) {
                    assertThat(refused.code()).isIn("not_found", "lead_closed");
                }
                return null;
            }));
            racing.add(threads.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                TenantScope.call(
                        asOwner,
                        () -> transactions.execute(status -> {
                            leads.delete(lead, DeleteReason.TEST_OR_SPAM);
                            return null;
                        }));
                return null;
            }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isNotNull();
            String timer = admin.sql(
                            "select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                    .param("id", overdue)
                    .query(String.class)
                    .single();
            long overdueRows =
                    admin.sql("""
                            select count(*) from northstar.timeline_events
                            where ref_id = :task and type = 'task' and summary = 'overdue'""").param("task", late).query(Long.class).single();
            assertThat(timer)
                    .as("round %d: the overdue timer escalated the task, or ended with it", round)
                    .isIn("done|", "cancelled|task_closed", "cancelled|lead_deleted");
            assertThat(overdueRows)
                    .as("round %d: escalated at most once, and only by a timer that is done", round)
                    .isEqualTo(timer.equals("done|") ? 1L : 0L);
            assertThat(admin.sql("""
                                    select count(*) from northstar.tasks t
                                    join northstar.timers o on o.task_id = t.id
                                    where t.lead_id = :lead and t.status <> 'open' and o.status = 'scheduled'""").param("lead", lead).query(Long.class).single())
                    .as("round %d: no closed task keeps an overdue timer to fire", round)
                    .isZero();
        }
    }

    /** A lead in Work, whose close step's send was queued in this mode: the business, its lead, the send. */
    private record Stopped(
            UUID tenant, UUID ownerUser, UUID contact, UUID conversation, UUID lead, UUID entry, UUID action) {

        TenantContext asOwner() {
            return new TenantContext(tenant, ownerUser, Role.ADMIN);
        }
    }

    private Stopped stoppedClose(ActionMode mode, ActionApproval approval) {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        data.approvalMode(tenant, mode == ActionMode.APPROVAL);
        UUID version = data.workflow(tenant, STEP_CONFIG).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        UUID entry = UUID.randomUUID();
        UUID lead = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :c, :v, :version, 'work', 'direct', :entry) returning id""")
                .param("t", tenant)
                .param("c", contact)
                .param("v", conversation)
                .param("version", version)
                .param("entry", entry)
                .query(UUID.class)
                .single();
        UUID action = SystemScope.call(
                tenant,
                () -> transactions.execute(status -> ((ClientMessages.Queued) clients.queue(
                                new ClientMessages.Send(
                                        lead,
                                        conversation,
                                        entry,
                                        new NewAction.Step(0, "send_thank_you"),
                                        "step:" + entry + ":0:send_thank_you",
                                        mode,
                                        approval),
                                new ClientMessages.Message("Test text", null),
                                ClientMessages.Choice.BY_WINDOW))
                        .action()
                        .id()));
        return new Stopped(tenant, owner.userId(), contact, conversation, lead, entry, action);
    }

    /** The close step's run, stopped for this reason. */
    private UUID stoppedRun(Stopped stopped, String reason) {
        return admin.sql("""
                        insert into northstar.step_runs
                          (tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status, reason)
                        values (:t, :lead, :entry, 'work', 0, 'close', 'stopped', :reason) returning id""")
                .param("t", stopped.tenant())
                .param("reason", reason)
                .param("lead", stopped.lead())
                .param("entry", stopped.entry())
                .query(UUID.class)
                .single();
    }

    /** The member's path, against the engine's event, a take over and an opt-out's cancellation, all held at start. */
    private List<Future<?>> racing(CountDownLatch start, Stopped stopped, UUID message, Runnable member) {
        return List.of(
                threads.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    member.run();
                    return null;
                }),
                threads.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    job.run(new ProcessEngineEvent(stopped.tenant(), message));
                    return null;
                }),
                threads.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    TenantScope.call(
                            stopped.asOwner(),
                            () -> transactions.execute(status -> control.takeOver(stopped.conversation())));
                    return null;
                }),
                threads.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    SystemScope.call(
                            stopped.tenant(),
                            () -> transactions.execute(status -> {
                                appJdbc.sql(
                                                "select id from northstar.contacts where tenant_id = :t and id = :c for update")
                                        .param("t", stopped.tenant())
                                        .param("c", stopped.contact())
                                        .query(UUID.class)
                                        .single();
                                return cancellation.cancelForOptedOutContact(stopped.contact());
                            }));
                    return null;
                }));
    }

    /** Work's close step sends its text, then a message moves the lead on to Completed. */
    static final String STEP_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New"},
               {"key": "work", "name": "Work", "exits": [{"to": "completed", "on": "message.received"}],
                "steps": [{"type": "close", "params": {"message": {"text": "Test text"}}}]},
               {"key": "completed"},
               {"key": "needs_human"}
             ]}""";

    /** A message moves the lead from Work to Lost, which cancels its open tasks (step 3.9b). */
    static final String TASK_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New"},
               {"key": "work", "name": "Work", "exits": [{"to": "lost", "on": "message.received"}]},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    /** A message moves the lead from New to Work, whose job step opens a task already due (step 3.9c). */
    static final String JOB_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work",
                "steps": [{"type": "job", "params": {"tasks": [{"title": "Prepare", "due_after_hours": 0}]}}]},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    /** Completed's close step sends its text: inside the window, as the conversations here have one. */
    static final String SEND_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "completed", "on": "message.received"}]},
               {"key": "completed", "steps": [{"type": "close", "params": {"message": {"text": "Test text"}}}]},
               {"key": "needs_human"}
             ]}""";

    @Test
    void aStepsSendTheInboundOrderATakeOverAnOptOutAndAStatusOnOneContactNeverDeadlock() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, SEND_CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                               stage_entry_id)
                            values (:t, :c, :v, :version, 'new', 'direct', gen_random_uuid()) returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .query(UUID.class)
                    .single();
            UUID earlier = admin.sql("""
                            insert into northstar.messages
                              (tenant_id, conversation_id, lead_id, direction, sender_type, provider_message_id, type,
                               body, status)
                            values (:t, :c, :lead, 'out', 'system', :wamid, 'text', 'Test text', 'sent')
                            returning id""")
                    .param("t", tenant)
                    .param("c", conversation)
                    .param("lead", lead)
                    .param("wamid", "wamid.TEST" + UUID.randomUUID())
                    .query(UUID.class)
                    .single();
            UUID message = admin.sql("""
                            insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                            values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')
                            returning id""")
                    .param("t", tenant)
                    .param("lead", lead)
                    .param("key", "message.received:" + UUID.randomUUID())
                    .query(UUID.class)
                    .single();
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        job.run(new ProcessEngineEvent(tenant, message));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        inboundOrder(contact, conversation, lead);
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        TenantScope.call(asOwner, () -> transactions.execute(status -> control.takeOver(conversation)));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    appJdbc.sql(
                                                    "select id from northstar.contacts where tenant_id = :t and id = :c for update")
                                            .param("t", tenant)
                                            .param("c", contact)
                                            .query(UUID.class)
                                            .single();
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        statusOrder(tenant, earlier, lead);
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);

            assertThat(admin.sql("select outcome from northstar.events where id = :id")
                            .param("id", message)
                            .query(String.class)
                            .single())
                    .as("round %d: processed once", round)
                    .isIn("moved", "automation_paused");
            assertThat(admin.sql("""
                                    select count(*) from northstar.actions
                                    where lead_id = :lead and type = 'whatsapp.send'""").param("lead", lead).query(Integer.class).single())
                    .as("round %d: at most one send", round)
                    .isLessThanOrEqualTo(1);
        }
    }

    /**
     * Step 3.6a: a timer's job locks only its timer, and the engine takes the lead's timers after the lead. A lead in
     * Qualifying with its follow-up scheduled: the timer firing, the engine processing the client's next message (which
     * cancels it and starts another), a take over and an opt-out, on one contact.
     */
    @Test
    void aTimerFiringTheEngineATakeOverAndAnOptOutOnOneContactNeverDeadlock() throws Exception {
        // Jobs run on worker threads with no web request; Spring's test support binds one to the test thread.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, TimersTests.CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin,
                               stage_entry_id)
                            values (:t, :c, :v, :version, 'new', 'direct', gen_random_uuid()) returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .query(UUID.class)
                    .single();
            job.run(new ProcessEngineEvent(tenant, message(tenant, lead, "1 hour")));
            UUID timer = admin.sql("select id from northstar.timers where lead_id = :lead and status = 'scheduled'")
                    .param("lead", lead)
                    .query(UUID.class)
                    .single();
            UUID message = message(tenant, lead, "1 second");
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        fireJob.run(new FireTimer(tenant, timer));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        job.run(new ProcessEngineEvent(tenant, message));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        TenantScope.call(asOwner, () -> transactions.execute(status -> control.takeOver(conversation)));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    appJdbc.sql(
                                                    "select id from northstar.contacts where tenant_id = :t and id = :c for update")
                                            .param("t", tenant)
                                            .param("c", contact)
                                            .query(UUID.class)
                                            .single();
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);
            // Whatever the race left: the lead's remaining events, the timer's among them.
            job.run(new ProcessEngineEvent(tenant, message));

            assertThat(admin.sql("select count(*) from northstar.events where lead_id = :lead and processed_at is null")
                            .param("lead", lead)
                            .query(Integer.class)
                            .single())
                    .as("round %d: every event processed", round)
                    .isZero();
            assertThat(admin.sql("select status from northstar.timers where id = :id")
                            .param("id", timer)
                            .query(String.class)
                            .single())
                    .as("round %d: the timer fired and was acted on, or was cancelled", round)
                    .isIn("done", "cancelled");
        }
    }

    /** Qualifying's own qualify step starts the AI's turn for each client text (step 4.4c). */
    static final String QUALIFY_CONFIG = """
            {"schema_version": 1, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying", "step": "qualify",
                "params": {"required_fields": ["service", "budget"]},
                "exits": [{"to": "scored", "on": "ai.fields_extracted", "if": {"all_required_fields": true}}]},
               {"key": "scored", "name": "Scored"},
               {"key": "needs_human"}
             ]}""";

    @Test
    void anAiTurnApplyingItsAnswerTheEngineATakeOverAnOptOutAndAMemberMoveOnOneLeadNeverDeadlock() throws Exception {
        // Jobs run on worker threads with no web request; Spring's test support binds one to the test thread.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, QUALIFY_CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID lead = data.lead(tenant, version, contact, conversation, null);
            admin.sql("update northstar.leads set stage_entry_id = gen_random_uuid() where id = :id")
                    .param("id", lead)
                    .update();
            // The client's first text moves the lead into Qualifying, whose step starts the AI's turn for it.
            UUID hi = clientText(tenant, lead, contact, conversation);
            UUID turn = admin.sql("select id from northstar.actions where lead_id = :lead and type = 'ai.turn'")
                    .param("lead", lead)
                    .query(UUID.class)
                    .single();
            String key = admin.sql("select idempotency_key from northstar.actions where id = :id")
                    .param("id", turn)
                    .query(String.class)
                    .single();
            // The answer saves a field (the lead's row), queues a reply (a message and its send) and records its event.
            Gate gate = new Gate();
            ai.provider().script(key, new FakeCall.Gated(gate, new FakeCall.Succeed(null)));
            ai.script(
                    lead,
                    new AiService.Turn(
                            "Test question",
                            List.of(new AiService.ExtractedField(
                                    "service",
                                    JsonNodeFactory.instance.stringNode("Product shoot"),
                                    new BigDecimal("0.95"),
                                    hi)),
                            List.of(),
                            null));
            admin.sql("update northstar.actions set next_attempt_at = now() where id = :id")
                    .param("id", turn)
                    .update();
            // The turn's first transaction commits and its model call waits: the race is its second, the answer's.
            Future<?> answering = threads.submit(() -> executeAction.run(new ExecuteAction(tenant, turn)));
            assertThat(gate.awaitArrival(Duration.ofSeconds(30)))
                    .as("round %d: in the model call", round)
                    .isTrue();
            UUID message = message(tenant, lead, "1 second");
            int leadVersion = admin.sql("select version from northstar.leads where id = :id")
                    .param("id", lead)
                    .query(Integer.class)
                    .single();
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);
            List<String> moved = new CopyOnWriteArrayList<>();
            int first = round;

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    answering,
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 0);
                        // The answer comes back: the contact shared, the conversation, the lead, its reply and event.
                        gate.release();
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 1);
                        job.run(new ProcessEngineEvent(tenant, message));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 2);
                        // As the inbox's take over does (its audit entry aside): the contact shared, the conversation,
                        // its queued automated sends, then the lead's event.
                        TenantScope.call(
                                asOwner,
                                () -> transactions.execute(status -> {
                                    ConversationControl.TakeOver taken = control.takeOver(conversation);
                                    int cancelled = whatsApp.cancelQueuedSends(
                                            taken.queuedAutomatedMessages(),
                                            EngineEvents.StaffActionKind.TAKE_OVER.reason());
                                    return events.recordStaffAction(new EngineEvents.StaffAction(
                                            EngineEvents.StaffActionKind.TAKE_OVER,
                                            conversation,
                                            taken.contactId(),
                                            taken.takenOverByMembershipId(),
                                            cancelled,
                                            taken.takenOverAt(),
                                            taken.takenOverAt()));
                                }));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 3);
                        // As the inbound job's opt-out does: the contact's consent (locked), then its actions.
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    consent.recordOptOut(contact, Instant.now());
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 4);
                        try {
                            // An admin's forced move: the lead, checked against the version read (P7).
                            TenantScope.call(
                                    asOwner,
                                    () -> transactions.execute(status ->
                                            moves.move(lead, "scored", leadVersion, MoveReason.CLIENT_REQUEST, true)));
                            moved.add("moved");
                        } catch (ApiException refused) {
                            // The answer or the engine's move to Needs Human changed the lead first: no deadlock.
                            moved.add(refused.code());
                        }
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);
            // Whatever the race left: the lead's remaining events (the take over's, the move's, the AI's).
            job.run(new ProcessEngineEvent(tenant, message));

            assertThat(admin.sql("select count(*) from northstar.events where lead_id = :lead and processed_at is null")
                            .param("lead", lead)
                            .query(Integer.class)
                            .single())
                    .as("round %d: every event processed", round)
                    .isZero();
            assertThat(moved).as("round %d", round).singleElement().isIn("moved", "stale_lead");
            String turnState =
                    admin.sql("""
                            select status || '|' || coalesce(result ->> 'outcome', '')
                            from northstar.actions where id = :id""").param("id", turn).query(String.class).single();
            assertThat(turnState)
                    .as(
                            "round %d: the turn finished once: its answer used, or dropped as the take over, the"
                                    + " opt-out or the move came first",
                            round)
                    .isIn(
                            "succeeded|answered",
                            "succeeded|automation_paused",
                            "succeeded|contact_opted_out",
                            "succeeded|stale_entry");
            boolean answered = turnState.equals("succeeded|answered");
            assertThat(admin.sql("""
                            select (select count(*) from northstar.lead_fields where action_id = :turn) || '|'
                                   || (l.service is not null) || '|'
                                   || (select count(*) from northstar.events
                                       where lead_id = :lead and type = 'ai.fields_extracted') || '|'
                                   || (select count(*) from northstar.messages
                                       where lead_id = :lead and sender_type = 'ai')
                            from northstar.leads l where l.id = :lead""")
                            .param("turn", turn)
                            .param("lead", lead)
                            .query(String.class)
                            .single())
                    .as("round %d: the answer's field, event and reply all written, or none of them", round)
                    .isEqualTo(answered ? "1|true|1|1" : "0|false|0|0");
            assertThat(admin.sql("""
                            select count(*) from northstar.actions
                            where lead_id = :lead and type <> 'ai.turn'
                              and status in ('pending', 'needs_review', 'processing')""").param("lead", lead).query(Integer.class).single())
                    .as("round %d: nothing left to message the client after the take over and the opt-out", round)
                    .isZero();
            assertThat(admin.sql("""
                            select l.stage || '|' || coalesce(l.previous_stage, '') || '|' || c.needs_human || '|'
                                   || c.automation_paused || '|' || ct.consent_state
                            from northstar.leads l
                            join northstar.conversations c on c.id = l.conversation_id
                            join northstar.contacts ct on ct.id = l.contact_id
                            where l.id = :lead""").param("lead", lead).query(String.class).single())
                    .as(
                            "round %d: taken over into Needs Human from where it was (flagged), or moved out of it by the"
                                    + " member afterwards; paused and opted out either way",
                            round)
                    .isIn(
                            "needs_human|qualifying|true|true|opted_out",
                            "needs_human|scored|true|true|opted_out",
                            "scored||false|true|opted_out");
        }
    }

    /**
     * Step 4.7: the engine handling the AI's hand-over (the contact shared, the conversation, the lead, then the holding
     * message and its send, then the conversation's pause), a member's reply to the client (the contact shared, the
     * conversation, the reply and its send, then the contact's holding messages and their messages), a take over, an
     * opt-out and an admin's forced move.
     */
    @Test
    void anAiHandOverItsHoldingMessageAMembersReplyATakeOverAnOptOutAndAMemberMoveOnOneLeadNeverDeadlock()
            throws Exception {
        // Jobs run on worker threads with no web request; Spring's test support binds one to the test thread.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, QUALIFY_CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            admin.sql("""
                            update northstar.conversations
                            set last_inbound_at = now() - interval '1 hour',
                                last_contact_message_at = now() - interval '1 hour'
                            where id = :id""").param("id", conversation).update();
            UUID lead = data.lead(tenant, version, contact, conversation, null);
            UUID entry = UUID.randomUUID();
            admin.sql("update northstar.leads set stage = 'qualifying', stage_entry_id = :entry where id = :id")
                    .param("entry", entry)
                    .param("id", lead)
                    .update();
            // A turn has handed the lead over: its event waits for the engine.
            UUID turn = UUID.randomUUID();
            SystemScope.call(
                    tenant,
                    () -> transactions.execute(status ->
                            events.recordEscalation(new EngineEvents.Escalation(lead, entry, turn, "complaint"))));
            UUID escalation = admin.sql("select id from northstar.events where payload ->> 'action_id' = :turn")
                    .param("turn", turn.toString())
                    .query(UUID.class)
                    .single();
            int leadVersion = admin.sql("select version from northstar.leads where id = :id")
                    .param("id", lead)
                    .query(Integer.class)
                    .single();
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);
            List<String> moved = new CopyOnWriteArrayList<>();
            List<String> replied = new CopyOnWriteArrayList<>();
            int first = round;

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 0);
                        // The engine: the move to Needs Human, the holding message, then the conversation's pause.
                        job.run(new ProcessEngineEvent(tenant, escalation));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 1);
                        try {
                            // A member's reply, which withdraws the contact's holding messages not yet sent.
                            TenantScope.call(
                                    asOwner,
                                    () -> whatsApp.queueStaffReply(
                                            conversation, new OutboundContent.Text("Test reply"), "test-reply-key"));
                            replied.add("queued");
                        } catch (ApiException refused) {
                            // The opt-out came first: no deadlock.
                            replied.add(refused.code());
                        }
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 2);
                        // As the inbox's take over does (its audit entry aside).
                        TenantScope.call(
                                asOwner,
                                () -> transactions.execute(status -> {
                                    ConversationControl.TakeOver taken = control.takeOver(conversation);
                                    int cancelled = whatsApp.cancelQueuedSends(
                                            taken.queuedAutomatedMessages(),
                                            EngineEvents.StaffActionKind.TAKE_OVER.reason());
                                    return events.recordStaffAction(new EngineEvents.StaffAction(
                                            EngineEvents.StaffActionKind.TAKE_OVER,
                                            conversation,
                                            taken.contactId(),
                                            taken.takenOverByMembershipId(),
                                            cancelled,
                                            taken.takenOverAt(),
                                            taken.takenOverAt()));
                                }));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 3);
                        // As the inbound job's opt-out does: the contact's consent (locked), then its actions.
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    consent.recordOptOut(contact, Instant.now());
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 4);
                        try {
                            // An admin's forced move: the lead, checked against the version read (P7).
                            TenantScope.call(
                                    asOwner,
                                    () -> transactions.execute(status ->
                                            moves.move(lead, "scored", leadVersion, MoveReason.CLIENT_REQUEST, true)));
                            moved.add("moved");
                        } catch (ApiException refused) {
                            // The engine's move to Needs Human changed the lead first: no deadlock.
                            moved.add(refused.code());
                        }
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);
            // Whatever the race left: the lead's remaining events (the take over's, the move's).
            job.run(new ProcessEngineEvent(tenant, escalation));

            assertThat(admin.sql("select count(*) from northstar.events where lead_id = :lead and processed_at is null")
                            .param("lead", lead)
                            .query(Integer.class)
                            .single())
                    .as("round %d: every event processed", round)
                    .isZero();
            assertThat(moved).as("round %d", round).singleElement().isIn("moved", "stale_lead");
            assertThat(replied).as("round %d", round).singleElement().isIn("queued", "contact_opted_out");
            assertThat(admin.sql("""
                            select count(*) from northstar.actions
                            where lead_id = :lead and idempotency_key like 'holding:%'""").param("lead", lead).query(Integer.class).single())
                    .as("round %d: at most one holding message for the hand-over", round)
                    .isLessThanOrEqualTo(1);
            assertThat(admin.sql("""
                            select count(*) from northstar.messages
                            where lead_id = :lead and sender_type = 'system' and status <> 'failed'""").param("lead", lead).query(Integer.class).single())
                    .as("round %d: a holding message is withdrawn or cancelled, never left to go out", round)
                    .isZero();
            assertThat(admin.sql("""
                            select count(*) from northstar.actions
                            where recipient_contact_id = :contact
                              and status in ('pending', 'needs_review', 'processing', 'paused')""")
                            .param("contact", contact)
                            .query(Integer.class)
                            .single())
                    .as("round %d: nothing left to message the client after the take over and the opt-out", round)
                    .isZero();
            assertThat(admin.sql("""
                            select c.automation_paused || '|' || ct.consent_state
                            from northstar.conversations c join northstar.contacts ct on ct.id = c.contact_id
                            where c.id = :id""")
                            .param("id", conversation)
                            .query(String.class)
                            .single())
                    .as("round %d: taken over and opted out", round)
                    .isEqualTo("true|opted_out");
        }
    }

    /** Scored's score step starts the AI's score for the lead (step 4.6b); Qualifying is where a member moves it. */
    static final String SCORE_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "scored", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying", "exits": [{"to": "scored", "on": "ai.fields_extracted"}]},
               {"key": "scored", "name": "Scored", "steps": [{"type": "score"}]},
               {"key": "junk", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "needs_human"}
             ],
             "filter_rules": []}""";

    @Test
    void anAiScoreApplyingItsAnswerTheEngineATakeOverAnOptOutAndAMemberMoveOnOneLeadNeverDeadlock() throws Exception {
        // Jobs run on worker threads with no web request; Spring's test support binds one to the test thread.
        RequestContextHolder.resetRequestAttributes();
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, SCORE_CONFIG).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID lead = data.lead(tenant, version, contact, conversation, null);
            admin.sql("update northstar.leads set stage = 'new', stage_entry_id = gen_random_uuid() where id = :id")
                    .param("id", lead)
                    .update();
            steps.plan(lead, "score", new FakeStepExecutors.Real());
            // The client's first text moves the lead into Scored, whose step starts the AI's score.
            clientText(tenant, lead, contact, conversation);
            UUID score = admin.sql("select id from northstar.actions where lead_id = :lead and type = 'ai.score'")
                    .param("lead", lead)
                    .query(UUID.class)
                    .single();
            String key = admin.sql("select idempotency_key from northstar.actions where id = :id")
                    .param("id", score)
                    .query(String.class)
                    .single();
            // The answer writes the lead's score (its row) and one history row.
            Gate gate = new Gate();
            ai.provider().script(key, new FakeCall.Gated(gate, new FakeCall.Succeed(null)));
            ai.scriptScore(lead, new AiService.Score(80, List.of(LeadScores.Reason.CLEAR_NEEDS)));
            admin.sql("update northstar.actions set next_attempt_at = now() where id = :id")
                    .param("id", score)
                    .update();
            // The score's first transaction commits and its model call waits: the race is its second, the answer's.
            Future<?> answering = threads.submit(() -> executeAction.run(new ExecuteAction(tenant, score)));
            assertThat(gate.awaitArrival(Duration.ofSeconds(30)))
                    .as("round %d: in the model call", round)
                    .isTrue();
            UUID message = message(tenant, lead, "1 second");
            int leadVersion = admin.sql("select version from northstar.leads where id = :id")
                    .param("id", lead)
                    .query(Integer.class)
                    .single();
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);
            List<String> moved = new CopyOnWriteArrayList<>();
            int first = round;

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    answering,
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 0);
                        // The answer comes back: the contact shared, the conversation, the lead, its history row.
                        gate.release();
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 1);
                        job.run(new ProcessEngineEvent(tenant, message));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 2);
                        // As the inbox's take over does (its audit entry aside).
                        TenantScope.call(
                                asOwner,
                                () -> transactions.execute(status -> {
                                    ConversationControl.TakeOver taken = control.takeOver(conversation);
                                    int cancelled = whatsApp.cancelQueuedSends(
                                            taken.queuedAutomatedMessages(),
                                            EngineEvents.StaffActionKind.TAKE_OVER.reason());
                                    return events.recordStaffAction(new EngineEvents.StaffAction(
                                            EngineEvents.StaffActionKind.TAKE_OVER,
                                            conversation,
                                            taken.contactId(),
                                            taken.takenOverByMembershipId(),
                                            cancelled,
                                            taken.takenOverAt(),
                                            taken.takenOverAt()));
                                }));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 3);
                        // As the inbound job's opt-out does: the contact's consent (locked), then its actions.
                        SystemScope.call(
                                tenant,
                                () -> transactions.execute(status -> {
                                    consent.recordOptOut(contact, Instant.now());
                                    return cancellation.cancelForOptedOutContact(contact);
                                }));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        stagger(first, 4);
                        try {
                            // An admin's forced move out of the score's stage entry, checked against the version read.
                            TenantScope.call(
                                    asOwner,
                                    () -> transactions.execute(status -> moves.move(
                                            lead, "qualifying", leadVersion, MoveReason.CLIENT_REQUEST, true)));
                            moved.add("moved");
                        } catch (ApiException refused) {
                            // The score or the engine's move to Needs Human changed the lead first: no deadlock.
                            moved.add(refused.code());
                        }
                        return null;
                    }));
            start.countDown();
            for (Future<?> path : racing) path.get(60, TimeUnit.SECONDS);
            // Whatever the race left: the lead's remaining events (the take over's, the move's, the score's).
            job.run(new ProcessEngineEvent(tenant, message));

            assertThat(admin.sql("select count(*) from northstar.events where lead_id = :lead and processed_at is null")
                            .param("lead", lead)
                            .query(Integer.class)
                            .single())
                    .as("round %d: every event processed", round)
                    .isZero();
            assertThat(moved).as("round %d", round).singleElement().isIn("moved", "stale_lead");
            String scoreState =
                    admin.sql("""
                            select status || '|' || coalesce(result ->> 'outcome', '')
                            from northstar.actions where id = :id""").param("id", score).query(String.class).single();
            assertThat(scoreState)
                    .as(
                            "round %d: the score finished once: used (a take over, an opt-out and Needs Human do not"
                                    + " stop it), or dropped as the member's move left its entry first",
                            round)
                    .isEqualTo(moved.getFirst().equals("moved") ? "succeeded|stale_entry" : "succeeded|scored");
            boolean scored = scoreState.equals("succeeded|scored");
            assertThat(admin.sql("""
                            select (select count(*) from northstar.lead_score_history where action_id = :score) || '|'
                                   || coalesce(l.score::text, '') || '|' || coalesce(l.band, '')
                            from northstar.leads l where l.id = :lead""")
                            .param("score", score)
                            .param("lead", lead)
                            .query(String.class)
                            .single())
                    .as("round %d: the score and its history row both written, or neither", round)
                    .isEqualTo(scored ? "1|80|hot" : "0||");
            assertThat(admin.sql("""
                            select l.stage || '|' || coalesce(l.previous_stage, '') || '|' || c.automation_paused || '|'
                                   || ct.consent_state
                            from northstar.leads l
                            join northstar.conversations c on c.id = l.conversation_id
                            join northstar.contacts ct on ct.id = l.contact_id
                            where l.id = :lead""").param("lead", lead).query(String.class).single())
                    .as("round %d: taken over into Needs Human from where it was; paused and opted out", round)
                    .isIn(
                            "needs_human|scored|true|opted_out",
                            "needs_human|qualifying|true|opted_out",
                            "qualifying||true|opted_out");
        }
    }

    /**
     * Holds the racing paths back so each round leads with a different one: the answer (path 0) in round 0, the engine
     * in round 1, the take over in round 2, the opt-out in round 3 and the move in round 4. The leader starts at once,
     * the answer 10 ms later and the others 20 ms later, so the answer races each in turn; every order must finish.
     */
    private static void stagger(int round, int path) throws InterruptedException {
        if (path == round % ROUNDS) return;
        Thread.sleep(path == 0 ? 10 : 20);
    }

    /** The client's text, stored and recorded as the inbound job does, then processed by the engine: returns it. */
    private UUID clientText(UUID tenant, UUID lead, UUID contact, UUID conversation) {
        UUID message = admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, direction, sender_type, provider_message_id, type, body, sent_at,
                           created_at)
                        values (:t, :c, 'in', 'contact', :wamid, 'text', 'Hi', now(), clock_timestamp())
                        returning id""")
                .param("t", tenant)
                .param("c", conversation)
                .param("wamid", "wamid.TEST" + UUID.randomUUID())
                .query(UUID.class)
                .single();
        SystemScope.call(tenant, () -> {
            transactions.executeWithoutResult(status -> events.recordMessageReceived(new EngineEvents.MessageReceived(
                    "wamid.EVENT" + UUID.randomUUID(),
                    lead,
                    EngineEvents.LeadOutcome.JOINED,
                    UUID.randomUUID(),
                    contact,
                    conversation,
                    message,
                    "text",
                    Instant.now())));
            return null;
        });
        UUID event = admin.sql("select id from northstar.events where lead_id = :lead and processed_at is null")
                .param("lead", lead)
                .query(UUID.class)
                .single();
        job.run(new ProcessEngineEvent(tenant, event));
        return message;
    }

    private UUID message(UUID tenant, UUID lead, String ago) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', now() - cast(:ago as interval))
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
                .param("ago", ago)
                .query(UUID.class)
                .single();
    }

    /**
     * As a delivery status locks (step 2.7, on the lead since step 3.5b): the message it names, held a moment, then the
     * lead's key share for its event's foreign key.
     */
    private void statusOrder(UUID tenant, UUID message, UUID lead) throws Exception {
        try (Connection connection = postgres.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            run(connection, "select 1 from northstar.messages where id = ? for update", message);
            try (var sleep = connection.createStatement()) {
                sleep.execute("select pg_sleep(0.02)");
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload)
                    values (?, ?, 'message.status', ?, '{}')""")) {
                insert.setObject(1, tenant);
                insert.setObject(2, lead);
                insert.setString(3, "message.status:" + UUID.randomUUID() + ":delivered");
                insert.execute();
            }
            connection.commit();
        }
    }

    /** As the inbound job locks: the contact, then the conversation, then the lead, holding each a moment. */
    private void inboundOrder(UUID contact, UUID conversation, UUID lead) throws Exception {
        try (Connection connection = postgres.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            run(connection, "select 1 from northstar.contacts where id = ? for no key update", contact);
            run(connection, "update northstar.conversations set last_message_at = now() where id = ?", conversation);
            try (var sleep = connection.createStatement()) {
                sleep.execute("select pg_sleep(0.02)");
            }
            run(connection, "update northstar.leads set updated_at = now() where id = ?", lead);
            connection.commit();
        }
    }

    private static void run(Connection connection, String sql, UUID id) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, id);
            statement.execute();
        }
    }
}
