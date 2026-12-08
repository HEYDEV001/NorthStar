package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PlatformSwitch;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.HeldAutomation;
import com.northstar.workflow.NewAction;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The business's paused automation and its timers (step 3.8c, workflow-spec.md sections 8 and 13), from the timer's job
 * through the engine, against Postgres with RLS on: a follow-up that falls due while paused is held (left scheduled,
 * with the time it was due) while an approval reminder still fires; the timer sweep leaves it alone until a resume
 * queues it; fired after the resume, it carries the time held forward to the next attempt and the final firing, adding
 * up across attempts; without a pause nothing is carried; a follow-up held by the platform's switch (step 3.8d) is
 * fired by the timer sweep once the platform resumes, as nothing queues it. Times are real, with the business's quiet hours set away
 * from now so they never move a firing here. Texts are neutral test values.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class HeldTimersTests {

    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    /** Qualifying follows up 4 h and 24 h after its start, then moves the lead to Lost 48 h after it. */
    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying",
                "timers": [{"type": "follow_up", "after_hours": [4, 24], "max_attempts": 2,
                            "message": {"text": "Test nudge"}, "after_last": "lost", "after_last_hours": 48}]},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    private final ProcessEngineEventHandler engine;
    private final FireTimerHandler fireJob;
    private final TenantTimerSweeper tenantSweeper;
    private final AutomationSwitch automation;
    private final HeldAutomation held;
    private final ClientMessages clients;
    private final TransactionTemplate transactions;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;

    HeldTimersTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FireTimerHandler fireJob,
            @Autowired TenantTimerSweeper tenantSweeper,
            @Autowired AutomationSwitch automation,
            @Autowired HeldAutomation held,
            @Autowired ClientMessages clients,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.fireJob = fireJob;
        this.tenantSweeper = tenantSweeper;
        this.automation = automation;
        this.held = held;
        this.clients = clients;
        this.transactions = new TransactionTemplate(transactionManager);
        this.postgres = postgres;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void platformRuns() {
        PlatformSwitch.reset(postgres);
    }

    @Test
    void aFollowUpFallingDueWhilePausedIsHeldWhileAnApprovalReminderStillFires() {
        Shop shop = shop();
        Lead lead = lead(shop);
        UUID first = startFollowUp(shop, lead);
        UUID reminder = waitingActionsFirstReminder(shop, lead);
        pause(shop);

        fire(shop, first);
        fire(shop, reminder);

        assertThat(timer(first))
                .as("left scheduled, with the time it was due to fire")
                .isEqualTo("scheduled|held");
        assertThat(firedEvents(lead))
                .as("no timer.fired for the held follow-up")
                .isZero();
        assertThat(status(reminder)).as("an approval reminder still reminds").isEqualTo("done|");

        Instant heldSince = heldSince(first);
        fire(shop, first);
        assertThat(heldSince(first)).as("held from the first time only").isEqualTo(heldSince);
    }

    @Test
    void theTimerSweepLeavesAPausedBusinesssHeldTimerAloneUntilAResumeQueuesIt() {
        Shop shop = shop();
        Lead lead = lead(shop);
        UUID first = startFollowUp(shop, lead);
        pause(shop);
        fire(shop, first);
        long before = fireJobs(first);

        tenantSweeper.run(new SweepTenantTimers(shop.tenant()));
        assertThat(fireJobs(first)).as("swept while paused: left alone").isEqualTo(before);

        HeldAutomation.Released released = resume(shop);

        assertThat(released.timers()).isEqualTo(1);
        assertThat(fireJobs(first)).as("queued by the resume").isEqualTo(before + 1);
        fireAndProcess(shop, first);
        assertThat(status(first)).isEqualTo("done|");
    }

    @Test
    void aFollowUpHeldByThePlatformIsFiredByTheTimerSweepOnceThePlatformResumes() {
        Shop shop = shop();
        Lead lead = lead(shop);
        UUID first = startFollowUp(shop, lead);
        PlatformSwitch.set(postgres, true);

        fire(shop, first);
        assertThat(timer(first))
                .as("held as the business's own switch holds it")
                .isEqualTo("scheduled|held");
        long before = fireJobs(first);
        tenantSweeper.run(new SweepTenantTimers(shop.tenant()));
        assertThat(fireJobs(first))
                .as("swept while the platform is paused: left alone")
                .isEqualTo(before);

        PlatformSwitch.set(postgres, false);
        tenantSweeper.run(new SweepTenantTimers(shop.tenant()));

        assertThat(fireJobs(first))
                .as("queued by the sweep, as nothing else queues it")
                .isEqualTo(before + 1);
        fireAndProcess(shop, first);
        assertThat(status(first)).isEqualTo("done|");
        UUID second = openTimer(lead);
        assertThat(dueAfterStart(second))
                .as("the time held carried forward, as for the business's own pause")
                .isGreaterThan(Duration.ofHours(24));
    }

    @Test
    void aFollowUpHeldAcrossAPauseCarriesTheTimeHeldForwardAddingItUpToTheFinalFiring() {
        Shop shop = shop();
        Lead lead = lead(shop);
        UUID first = startFollowUp(shop, lead);
        pause(shop);
        fire(shop, first);
        resume(shop);

        fireAndProcess(shop, first);

        // Attempt 1 was due an hour ago: it fired an hour late, which attempt 2 carries.
        UUID second = openTimer(lead);
        Duration lateFirst = Duration.between(heldSince(first), firedAt(first));
        assertThat(lateFirst).isBetween(Duration.ofMinutes(59), Duration.ofMinutes(62));
        assertThat(dueAfterStart(second)).isEqualTo(Duration.ofHours(24).plus(lateFirst));

        // Attempt 2 is held too, as if three hours ago: the final firing carries both.
        pause(shop);
        fire(shop, second);
        admin.sql("update northstar.timers set held_since = now() - interval '3 hours' where id = :id")
                .param("id", second)
                .update();
        resume(shop);
        fireAndProcess(shop, second);

        UUID last = openTimer(lead);
        Duration lateSecond = Duration.between(heldSince(second), firedAt(second));
        assertThat(lateSecond).isBetween(Duration.ofMinutes(179), Duration.ofMinutes(182));
        assertThat(dueAfterStart(last))
                .as("the final firing: 48 h after the start, plus what both held attempts carried")
                .isEqualTo(Duration.ofHours(48).plus(lateFirst).plus(lateSecond));
    }

    @Test
    void withoutAPauseNothingIsCarried() {
        Shop shop = shop();
        Lead lead = lead(shop);
        UUID first = startFollowUp(shop, lead);

        fireAndProcess(shop, first);

        assertThat(admin.sql("select held_since is null from northstar.timers where id = :id")
                        .param("id", first)
                        .query(Boolean.class)
                        .single())
                .as("never held")
                .isTrue();
        assertThat(dueAfterStart(openTimer(lead))).isEqualTo(Duration.ofHours(24));
    }

    // Helpers

    private record Shop(UUID tenant, UUID ownerUser, UUID version) {

        TenantContext asOwner() {
            return new TenantContext(tenant, ownerUser, Role.ADMIN);
        }
    }

    private record Lead(UUID id, UUID conversation) {}

    /**
     * A business in automatic mode whose quiet hours are two to three hours from now, Kolkata time: none of the times
     * here falls inside them.
     */
    private Shop shop() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), false);
        DateTimeFormatter hhmm = DateTimeFormatter.ofPattern("HH:mm");
        ZonedDateTime now = ZonedDateTime.now(KOLKATA);
        admin.sql("update northstar.tenants set quiet_hours = cast(:q as jsonb) where id = :t")
                .param(
                        "q",
                        "{\"start\": \"" + now.plusHours(2).format(hhmm) + "\", \"end\": \""
                                + now.plusHours(3).format(hhmm) + "\"}")
                .param("t", owner.tenantId())
                .update();
        UUID version = data.workflow(owner.tenantId(), CONFIG).versionId();
        return new Shop(owner.tenantId(), owner.userId(), version);
    }

    /** A lead in New, its client's window open. */
    private Lead lead(Shop shop) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, null);
        admin.sql("update northstar.conversations set last_inbound_at = now() - interval '1 hour' where id = :id")
                .param("id", conversation)
                .update();
        UUID lead = admin.sql("""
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
        return new Lead(lead, conversation);
    }

    /** The client wrote five hours ago: the lead is in Qualifying, its follow-up's first attempt due an hour ago. */
    private UUID startFollowUp(Shop shop, Lead lead) {
        UUID event = admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', :at)
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead.id())
                .param("key", "message.received:" + UUID.randomUUID())
                .param(
                        "at",
                        OffsetDateTime.ofInstant(
                                Instant.now().minus(5, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS),
                                ZoneOffset.UTC))
                .query(UUID.class)
                .single();
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
        return openTimer(lead);
    }

    /** A send of the lead's waiting for staff review, queued as the engine queues one; its first reminder. */
    private UUID waitingActionsFirstReminder(Shop shop, Lead lead) {
        UUID entry = admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead.id())
                .query(UUID.class)
                .single();
        UUID action = SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> ((ClientMessages.Queued) clients.queue(
                                new ClientMessages.Send(
                                        lead.id(),
                                        lead.conversation(),
                                        entry,
                                        new NewAction.Step(0, "send_thank_you"),
                                        "step:" + entry + ":0:send_thank_you",
                                        ActionMode.APPROVAL,
                                        ActionApproval.STAFF),
                                new ClientMessages.Message("Test text", null),
                                ClientMessages.Choice.BY_WINDOW))
                        .action()
                        .id()));
        UUID reminder = admin.sql("select id from northstar.timers where action_id = :a and attempt = 1")
                .param("a", action)
                .query(UUID.class)
                .single();
        // Due now rather than in 30 minutes, outside the quiet hours like every time here.
        admin.sql("""
                        update northstar.timers
                        set started_at = now() - interval '31 minutes', due_at = now() - interval '1 minute',
                            fire_at = now() - interval '1 minute'
                        where id = :id""").param("id", reminder).update();
        return reminder;
    }

    private void pause(Shop shop) {
        TenantScope.call(shop.asOwner(), () -> transactions.execute(status -> automation.pause()));
    }

    private HeldAutomation.Released resume(Shop shop) {
        return TenantScope.call(
                shop.asOwner(),
                () -> transactions.execute(status -> {
                    automation.resume();
                    return held.release();
                }));
    }

    private void fire(Shop shop, UUID timer) {
        fireJob.run(new FireTimer(shop.tenant(), timer));
    }

    private void fireAndProcess(Shop shop, UUID timer) {
        fire(shop, timer);
        UUID event = admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", "timer.fired:" + timer)
                .query(UUID.class)
                .single();
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private UUID openTimer(Lead lead) {
        return admin.sql("""
                        select id from northstar.timers
                        where lead_id = :lead and status = 'scheduled' and action_id is null""").param("lead", lead.id()).query(UUID.class).single();
    }

    /** status|held (held when it has the time it was held). */
    private String timer(UUID timer) {
        return admin.sql("""
                        select status || '|' || case when held_since = fire_at then 'held' else 'not held' end
                        from northstar.timers where id = :id""").param("id", timer).query(String.class).single();
    }

    /** status|reason. */
    private String status(UUID timer) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    private Instant heldSince(UUID timer) {
        return admin.sql("select held_since from northstar.timers where id = :id")
                .param("id", timer)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    private Instant firedAt(UUID timer) {
        return admin.sql("select fired_at from northstar.timers where id = :id")
                .param("id", timer)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    private Duration dueAfterStart(UUID timer) {
        return admin.sql("select started_at, due_at from northstar.timers where id = :id")
                .param("id", timer)
                .query((row, n) -> Duration.between(
                        row.getObject("started_at", OffsetDateTime.class).toInstant(),
                        row.getObject("due_at", OffsetDateTime.class).toInstant()))
                .single();
    }

    private long firedEvents(Lead lead) {
        return admin.sql("select count(*) from northstar.events where lead_id = :lead and type = 'timer.fired'")
                .param("lead", lead.id())
                .query(Long.class)
                .single();
    }

    private long fireJobs(UUID timer) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs
                        where jobsignature like '%FireTimer%' and jobasjson like '%' || :id || '%'""").param("id", timer.toString()).query(Long.class).single();
    }
}
