package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.ApiException;
import com.northstar.contacts.ConversationControl;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.OutboundCancellation;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.UUID;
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
 * action), against the decision, which cancels its reminders after the action. Each path takes its locks in the same
 * order, so none deadlocks: every one finishes, and the engine's event gets exactly one outcome.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
class EngineLockOrderTests {

    private static final int ROUNDS = 5;

    private final ProcessEngineEventHandler job;
    private final FireTimerHandler fireJob;
    private final Approvals approvals;
    private final ClientMessages clients;
    private final ConversationControl control;
    private final OutboundCancellation cancellation;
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
            @Autowired ClientMessages clients,
            @Autowired ConversationControl control,
            @Autowired OutboundCancellation cancellation,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired JdbcClient appJdbc,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.fireJob = fireJob;
        this.approvals = approvals;
        this.clients = clients;
        this.control = control;
        this.cancellation = cancellation;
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
