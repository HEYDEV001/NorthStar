package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.ApiException;
import com.northstar.contacts.ConversationControl;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.MoveReason;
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

/**
 * The engine's processing racing everything else that touches one lead (step 3.4a): two jobs for its events, a member's
 * move, and a take over of its conversation, all at once, five rounds. The processor takes the lead's advisory lock
 * before any row lock, then the contact (shared) and the conversation before the lead (step 3.5a), so nothing
 * deadlocks (EngineLockOrderTests races it against the inbound job's order and an opt-out too); every event
 * ends with exactly one outcome and no failed attempt, and the lead's changes stay in version order (P7).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EngineEventConcurrencyTests {

    private static final int ROUNDS = 5;

    private final ProcessEngineEventHandler job;
    private final LeadMoves moves;
    private final ConversationControl control;
    private final EngineEvents events;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    EngineEventConcurrencyTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired LeadMoves moves,
            @Autowired ConversationControl control,
            @Autowired EngineEvents events,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.moves = moves;
        this.control = control;
        this.events = events;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void theProcessorAMembersMoveAndATakeOverOnOneLeadNeverDeadlockAndEachEventGetsOneOutcome() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            TestData.Member owner = data.member("admin");
            UUID tenant = owner.tenantId();
            UUID version = data.workflow(tenant, StageMoveConfigs.revision1()).versionId();
            UUID contact = data.contact(tenant);
            UUID conversation = data.conversation(tenant, contact, null);
            UUID lead = admin.sql("""
                            insert into northstar.leads
                              (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin)
                            values (:t, :c, :v, :version, 'new', 'direct') returning id""")
                    .param("t", tenant)
                    .param("c", contact)
                    .param("v", conversation)
                    .param("version", version)
                    .query(UUID.class)
                    .single();
            UUID first = event(tenant, lead, "2 seconds");
            UUID second = event(tenant, lead, "1 second");
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> racing = List.of(
                    threads.submit(() -> {
                        start.await();
                        job.run(new ProcessEngineEvent(tenant, first));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await();
                        job.run(new ProcessEngineEvent(tenant, second));
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await();
                        try {
                            TenantScope.call(
                                    asOwner,
                                    () -> transactions.execute(
                                            status -> moves.move(lead, "lost", 0, MoveReason.CLIENT_DECLINED, false)));
                        } catch (ApiException refused) {
                            // stale_lead: the engine moved it first, which P7 refuses; not a deadlock.
                        }
                        return null;
                    }),
                    threads.submit(() -> {
                        start.await();
                        TenantScope.call(
                                asOwner,
                                () -> transactions.execute(status -> {
                                    ConversationControl.TakeOver takeOver = control.takeOver(conversation);
                                    return events.recordStaffAction(new EngineEvents.StaffAction(
                                            EngineEvents.StaffActionKind.TAKE_OVER,
                                            conversation,
                                            contact,
                                            owner.membershipId(),
                                            0,
                                            takeOver.takenOverAt(),
                                            takeOver.takenOverAt()));
                                }));
                        return null;
                    }));
            start.countDown();
            for (Future<?> future : racing) future.get(30, TimeUnit.SECONDS);

            // Whatever the race left unprocessed (the move's and the take over's events) is processed now, on a worker
            // thread as the racing jobs were: the test thread may carry a web request bound by an earlier test.
            for (UUID left : unprocessed(lead)) {
                threads.submit(() -> job.run(new ProcessEngineEvent(tenant, left)))
                        .get(30, TimeUnit.SECONDS);
            }

            assertThat(admin.sql("""
                            select count(*) from northstar.events
                            where lead_id = :lead and (processed_at is null or outcome is null or attempts > 0)""").param("lead", lead).query(Long.class).single())
                    .as("round %d: every event processed once, with no failed attempt (no deadlock)", round)
                    .isZero();
            List<Integer> versions =
                    admin.sql("""
                            select (data->>'lead_version')::int from northstar.timeline_events
                            where lead_id = :lead and type = 'stage_changed' order by occurred_at, id""").param("lead", lead).query(Integer.class).list();
            assertThat(versions)
                    .as("round %d: each change on the lead's next version (step rows, step 3.5a, carry none)", round)
                    .isSorted()
                    .doesNotHaveDuplicates();
            assertThat(admin.sql("select version from northstar.leads where id = :id")
                            .param("id", lead)
                            .query(Integer.class)
                            .single())
                    .isEqualTo(versions.getLast());
        }
    }

    private UUID event(UUID tenant, UUID lead, String age) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, received_at)
                        values (:t, :lead, 'message.received', :key, now() - cast(:age as interval)) returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
                .param("age", age)
                .query(UUID.class)
                .single();
    }

    private List<UUID> unprocessed(UUID lead) {
        return admin.sql("""
                        select id from northstar.events where lead_id = :lead and processed_at is null
                        order by received_at, id""").param("lead", lead).query(UUID.class).list();
    }
}
