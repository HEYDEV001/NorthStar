package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.JobTenantException;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.QuietHours;
import com.northstar.tenancy.TenantDirectory;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Timers (step 3.6a, workflow-spec.md sections 6 and 8) from the engine's event to the job that fires them and back,
 * against Postgres with RLS on: a follow-up scheduled on entering its stage and moved past quiet hours in the business's
 * own timezone and window (P22), each attempt in turn and none after the last, a job that runs late in quiet hours, P1,
 * each cancellation rule (a client's message, which starts it again; a stage change; an opt-out; a take over, after
 * which a hand back schedules nothing), a stale timer and one fired while paused, W36, the sweep, P9 and P10.
 *
 * <p>Event times are fixed in 2099, so a timer's own time is always ahead and the fire job reads it rather than the
 * clock; the late-job test sets quiet hours around the real now.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class TimersTests {

    /**
     * Qualifying follows up 4 h and 24 h after its start and moves to Scored on a tap; Scored follows up once, 48 h
     * after. The config's own quiet hours are ignored.
     */
    static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "quiet_hours": {"start": "10:00", "end": "12:00"},
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying",
                "timers": [{"type": "follow_up", "after_hours": [4, 24], "max_attempts": 2}],
                "exits": [{"to": "scored", "on": "button.clicked"}]},
               {"key": "scored", "name": "Scored",
                "timers": [{"type": "follow_up", "after_hours": [48, 96], "max_attempts": 1}]},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    /** 18:30 in New York (UTC-5 in January), 05:00 the next day in Kolkata. */
    private static final Instant T0 = Instant.parse("2099-01-15T23:30:00Z");

    private final ProcessEngineEventHandler engine;
    private final FireTimerHandler fireJob;
    private final TimerSweeper platformSweeper;
    private final TenantTimerSweeper tenantSweeper;
    private final TenantDirectory tenants;
    private final TimerRows timerRows;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    TimersTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FireTimerHandler fireJob,
            @Autowired TimerSweeper platformSweeper,
            @Autowired TenantTimerSweeper tenantSweeper,
            @Autowired TenantDirectory tenants,
            @Autowired TimerRows timerRows,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.fireJob = fireJob;
        this.platformSweeper = platformSweeper;
        this.tenantSweeper = tenantSweeper;
        this.tenants = tenants;
        this.timerRows = timerRows;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void theConfigIsOneFormatV2Accepts() {
        assertThat(ConfigValidator.validate(ConfigJson.stored(CONFIG), "shoot_production"))
                .isEmpty();
    }

    // Quiet hours, P22

    @Test
    void P22_aFollowUpDueInQuietHoursFiresAtTheirEndInTheBusinessesTimezoneThenEachAttemptInTurn() {
        Shop shop = shop("America/New_York", null);
        UUID lead = lead(shop);

        process(shop, event(shop, lead, "message.received", "{}", T0));

        assertThat(stage(lead)).isEqualTo("qualifying");
        UUID first = openTimer(lead);
        assertThat(timer(first))
                .as("due 22:30 in New York, quiet until 09:00")
                .isEqualTo("follow_up|1|scheduled||2099-01-16T03:30:00Z|2099-01-16T14:00:00Z");
        assertThat(jobScheduled(first)).isTrue();

        fire(shop, first);

        assertThat(status(first)).isEqualTo("fired|");
        UUID fired = eventByKey("timer.fired:" + first);
        assertThat(admin.sql(
                                "select payload->>'timer' || '|' || (payload->>'attempt') from northstar.events where id = :id")
                        .param("id", fired)
                        .query(String.class)
                        .single())
                .isEqualTo("follow_up|1");

        process(shop, fired);

        assertThat(outcome(fired)).as("no exit waits for it").isEqualTo("no_exit");
        assertThat(status(first))
                .as("format v1 and v2 timers have no message yet")
                .isEqualTo("done|message_missing");
        assertThat(timerRows(lead))
                .containsExactly(
                        "follow_up|1|done|message_missing|2099-01-16T03:30:00Z|2099-01-16T14:00:00Z",
                        "follow_up|2|scheduled||2099-01-16T23:30:00Z|2099-01-16T23:30:00Z");
        assertThat(timelineRows(lead)).containsExactly("fired|follow_up|1|qualifying|message_missing|" + fired);

        UUID second = openTimer(lead);
        fire(shop, second);
        process(shop, eventByKey("timer.fired:" + second));

        assertThat(status(second)).isEqualTo("done|message_missing");
        assertThat(timerRows(lead)).as("two attempts, none after the last").hasSize(2);

        Shop kolkata = shop("Asia/Kolkata", null);
        UUID there = lead(kolkata);
        process(kolkata, event(kolkata, there, "message.received", "{}", T0));
        assertThat(timer(openTimer(there)))
                .as("the same time is 09:00 in Kolkata, which is allowed")
                .isEqualTo("follow_up|1|scheduled||2099-01-16T03:30:00Z|2099-01-16T03:30:00Z");
    }

    @Test
    void P22_theBusinessesOwnQuietHoursAcrossMidnightApplyAndTheConfigsDoNot() {
        Shop shop = shop("Asia/Kolkata", "{\"start\": \"23:00\", \"end\": \"06:00\"}");
        UUID lead = lead(shop);

        process(shop, event(shop, lead, "message.received", "{}", Instant.parse("2099-01-16T15:00:00Z")));

        assertThat(timer(openTimer(lead)))
                .as("due 00:30 in Kolkata, quiet until 06:00")
                .isEqualTo("follow_up|1|scheduled||2099-01-16T19:00:00Z|2099-01-17T00:30:00Z");
    }

    @Test
    void P22_aFireJobThatRunsLateInQuietHoursWaitsUntilTheirEnd(CapturedOutput output) {
        Shop shop = shop("UTC", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", Instant.now().minus(10, ChronoUnit.HOURS)));
        UUID late = openTimer(lead);
        // Its job runs late: its time has passed.
        admin.sql("update northstar.timers set fire_at = now() - interval '5 minutes' where id = :id")
                .param("id", late)
                .update();
        LocalTime now = LocalTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES);
        QuietHours quiet = new QuietHours(now.minusHours(1), now.plusHours(2));
        admin.sql("update northstar.tenants set quiet_hours = cast(:q as jsonb) where id = :t")
                .param("q", "{\"start\": \"" + quiet.start() + "\", \"end\": \"" + quiet.end() + "\"}")
                .param("t", shop.tenant())
                .update();
        Instant expected = quiet.nextAllowed(Instant.now(), ZoneOffset.UTC);

        fire(shop, late);

        assertThat(admin.sql("select status || '|' || fire_at from northstar.timers where id = :id")
                        .param("id", late)
                        .query(String.class)
                        .single())
                .as("still scheduled, at the end of the quiet hours")
                .startsWith("scheduled|");
        assertThat(fireAt(late)).isEqualTo(expected);
        assertThat(jobScheduled(late)).isTrue();
        assertThat(count("select count(*) from northstar.events where dedupe_key = 'timer.fired:' || :id", late))
                .isZero();
        assertThat(output).contains("timer.quiet_hours timer_id=" + late);
    }

    // P1

    @Test
    void P1_aTimerFiredTwiceAndItsEventProcessedTwiceActOnce(CapturedOutput output) {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID first = openTimer(lead);

        fire(shop, first);
        fire(shop, first);
        UUID fired = eventByKey("timer.fired:" + first);
        process(shop, fired);
        process(shop, fired);

        assertThat(count("select count(*) from northstar.events where dedupe_key = 'timer.fired:' || :id", first))
                .isOne();
        assertThat(timerRows(lead)).hasSize(2);
        assertThat(timelineRows(lead)).hasSize(1);
        assertThat(output).contains("timer.fire_skipped timer_id=" + first + " status=fired");
    }

    // Cancellation

    @Test
    void aClientsMessageCancelsTheFollowUpAndStartsItAgainFromThatMessage() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID first = openTimer(lead);

        UUID reply = event(shop, lead, "message.received", "{}", T0.plus(1, ChronoUnit.HOURS));
        process(shop, reply);

        assertThat(status(first)).isEqualTo("cancelled|client_replied");
        UUID again = openTimer(lead);
        assertThat(timer(again))
                .as("counted from the reply")
                .isEqualTo("follow_up|1|scheduled||2099-01-16T04:30:00Z|2099-01-16T04:30:00Z");
        assertThat(key(again)).isEqualTo("follow_up:" + entry(lead) + ":" + reply + ":1");
    }

    @Test
    void aReplyProcessedBeforeTheTimersEventLeavesTheTimerCancelled() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID first = openTimer(lead);
        fire(shop, first);
        UUID fired = eventByKey("timer.fired:" + first);
        Instant firedAt = admin.sql("select received_at from northstar.events where id = :id")
                .param("id", fired)
                .query(java.time.OffsetDateTime.class)
                .single()
                .toInstant();

        process(shop, event(shop, lead, "message.received", "{}", firedAt.minusSeconds(60)));

        assertThat(outcome(fired)).isEqualTo("timer_cancelled");
        assertThat(status(first)).isEqualTo("cancelled|client_replied");
        assertThat(timelineRows(lead)).isEmpty();
    }

    @Test
    void aStageChangeCancelsTheEntrysTimersAndTheNewStageStartsItsOwn() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID first = openTimer(lead);

        process(shop, event(shop, lead, "button.clicked", "{}", T0.plus(1, ChronoUnit.HOURS)));

        assertThat(stage(lead)).isEqualTo("scored");
        assertThat(status(first)).isEqualTo("cancelled|stage_changed");
        assertThat(timer(openTimer(lead)))
                .as("Scored's own: one attempt, 48 h after the move")
                .isEqualTo("follow_up|1|scheduled||2099-01-18T00:30:00Z|2099-01-18T03:30:00Z");
    }

    @Test
    void anOptOutCancelsTheLeadsTimersToTheClientAndStartsNone() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID first = openTimer(lead);

        UUID optOut = event(shop, lead, "optout.received", "{}", T0.plus(1, ChronoUnit.HOURS));
        process(shop, optOut);

        assertThat(outcome(optOut)).isEqualTo("opted_out");
        assertThat(status(first)).isEqualTo("cancelled|contact_opted_out");
        assertThat(timerRows(lead)).hasSize(1);
    }

    @Test
    void aTakeOverCancelsTheLeadsTimersAndAHandBackSchedulesNothingAgain() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID first = openTimer(lead);
        UUID entry = entry(lead);

        paused(lead, true);
        process(shop, event(shop, lead, "staff.action", staffAction("take_over", shop), T0.plus(1, ChronoUnit.HOURS)));

        assertThat(stage(lead)).isEqualTo("needs_human");
        assertThat(status(first)).isEqualTo("cancelled|taken_over");

        paused(lead, false);
        process(shop, event(shop, lead, "staff.action", staffAction("hand_back", shop), T0.plus(2, ChronoUnit.HOURS)));

        assertThat(stage(lead)).isEqualTo("qualifying");
        assertThat(entry(lead)).as("the entry is restored").isEqualTo(entry);
        assertThat(timerRows(lead)).as("nothing is scheduled again").hasSize(1);
    }

    @Test
    void aStaleTimerAndOneFiredWhileAutomationIsPausedDoNothing() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID stale = admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at,
                           job_id)
                        values (:t, :lead, gen_random_uuid(), 'follow_up', :key, 1, :at, :at, :at,
                                gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("key", "test:" + UUID.randomUUID())
                // 10:30 in Kolkata: outside quiet hours.
                .param("at", java.time.OffsetDateTime.parse("2099-01-16T05:00:00Z"))
                .query(UUID.class)
                .single();

        fire(shop, stale);
        UUID staleEvent = eventByKey("timer.fired:" + stale);
        process(shop, staleEvent);

        assertThat(outcome(staleEvent)).isEqualTo("stale_entry");
        assertThat(status(stale)).isEqualTo("cancelled|stale_entry");

        UUID first = openTimer(lead);
        paused(lead, true);
        fire(shop, first);
        UUID pausedEvent = eventByKey("timer.fired:" + first);
        process(shop, pausedEvent);

        assertThat(outcome(pausedEvent)).isEqualTo("automation_paused");
        assertThat(status(first)).as("nothing is replayed").isEqualTo("cancelled|automation_paused");
        assertThat(count("select count(*) from northstar.timers where lead_id = :id and attempt = 2", lead))
                .isZero();
    }

    // Versions

    @Test
    void W36_aLeadFollowsUpAsItsOwnVersionSays() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID onV1 = lead(shop);
        UUID version2 = data.publish(
                shop.tenant(),
                shop.workflow(),
                2,
                CONFIG.replace(
                        "\"after_hours\": [4, 24], \"max_attempts\": 2", "\"after_hours\": [1], \"max_attempts\": 1"));
        UUID onV2 = lead(shop, version2);

        process(shop, event(shop, onV1, "message.received", "{}", T0));
        process(shop, event(shop, onV2, "message.received", "{}", T0));

        assertThat(timer(openTimer(onV1))).startsWith("follow_up|1|scheduled||2099-01-16T03:30:00Z");
        assertThat(timer(openTimer(onV2))).startsWith("follow_up|1|scheduled||2099-01-16T00:30:00Z");
    }

    // The sweep

    @Test
    void theSweepFiresATimerWhoseJobWasLost() {
        Shop shop = shop("Asia/Kolkata", null);
        UUID lead = lead(shop);
        process(shop, event(shop, lead, "message.received", "{}", T0));
        UUID ahead = openTimer(lead);
        UUID lost = admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at,
                           job_id)
                        values (:t, :lead, :entry, 'follow_up', :key, 1, now() - interval '1 hour',
                                now() - interval '10 minutes', now() - interval '5 minutes', gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("entry", entry(lead))
                .param("key", "test:" + UUID.randomUUID())
                .query(UUID.class)
                .single();

        assertThat(tenants.tenantsWithDueTimers(TimerSweeper.GRACE)).contains(shop.tenant());
        long before = sweeps(shop.tenant());
        platformSweeper.run(new SweepTimers());
        assertThat(sweeps(shop.tenant())).isGreaterThan(before);

        tenantSweeper.run(new SweepTenantTimers(shop.tenant()));

        assertThat(fireJobQueued(lost)).isTrue();
        assertThat(fireJobQueued(ahead))
                .as("a timer whose time has not come is left to its own job")
                .isFalse();
    }

    // P9, P10

    @Test
    void P9_aFireJobForAnotherBusinesssTimerFailsLoudlyAndChangesNothing() {
        Shop mine = shop("Asia/Kolkata", null);
        Shop theirs = shop("Asia/Kolkata", null);
        UUID lead = lead(mine);
        process(mine, event(mine, lead, "message.received", "{}", T0));
        UUID timer = openTimer(lead);

        assertThatThrownBy(() -> fire(theirs, timer)).isInstanceOf(IllegalStateException.class);
        assertThat(status(timer)).isEqualTo("scheduled|");
    }

    @Test
    void P10_timersNeedATenantContext() {
        assertThatThrownBy(() -> fireJob.run(new FireTimer(null, UUID.randomUUID())))
                .isInstanceOf(JobTenantException.class);
        assertThatThrownBy(() -> transactions.execute(status -> timerRows.find(UUID.randomUUID())))
                .isInstanceOf(MissingTenantContextException.class);
        java.util.Optional<TimerRows.Timer> none = SystemScope.call(
                data.tenant(), () -> transactions.execute(status -> timerRows.find(UUID.randomUUID())));
        assertThat(none).isEmpty();
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member owner, UUID workflow, UUID version) {}

    /** A business in this timezone, with these quiet hours (JSON; null: the default), on {@link #CONFIG}. */
    private Shop shop(String timezone, String quietHours) {
        TestData.Member owner = data.member("admin");
        admin.sql("update northstar.tenants set timezone = :zone, quiet_hours = cast(:quiet as jsonb) where id = :t")
                .param("zone", timezone)
                .param("quiet", quietHours)
                .param("t", owner.tenantId())
                .update();
        TestData.Published published = data.workflow(owner.tenantId(), CONFIG);
        return new Shop(owner.tenantId(), owner, published.workflowId(), published.versionId());
    }

    private UUID lead(Shop shop) {
        return lead(shop, shop.version());
    }

    /** A lead in New for a new contact with a conversation, with a stage entry of its own. */
    private UUID lead(Shop shop, UUID version) {
        UUID contact = data.contact(shop.tenant());
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", data.conversation(shop.tenant(), contact, null))
                .param("version", version)
                .query(UUID.class)
                .single();
    }

    private UUID event(Shop shop, UUID lead, String type, String payload, Instant receivedAt) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, cast(:payload as jsonb), :at)
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .param("payload", payload)
                .param("at", java.time.OffsetDateTime.ofInstant(receivedAt, ZoneOffset.UTC))
                .query(UUID.class)
                .single();
    }

    private static String staffAction(String action, Shop shop) {
        return "{\"action\": \"" + action + "\", \"membership_id\": \""
                + shop.owner().membershipId() + "\"}";
    }

    private void paused(UUID lead, boolean paused) {
        admin.sql("""
                        update northstar.conversations
                        set automation_paused = :paused
                        where id = (select conversation_id from northstar.leads where id = :lead)""").param("paused", paused).param("lead", lead).update();
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private void fire(Shop shop, UUID timer) {
        fireJob.run(new FireTimer(shop.tenant(), timer));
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

    /** The lead's one scheduled timer. */
    private UUID openTimer(UUID lead) {
        return admin.sql("select id from northstar.timers where lead_id = :lead and status = 'scheduled'")
                .param("lead", lead)
                .query(UUID.class)
                .single();
    }

    private static final String TIMER_ROW = """
            type || '|' || attempt || '|' || status || '|' || coalesce(reason, '') || '|'
            || to_char(due_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') || '|'
            || to_char(fire_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"')""";

    /** type|attempt|status|reason|due|fire. */
    private String timer(UUID timer) {
        return admin.sql("select " + TIMER_ROW + " from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    /** The lead's timers, as {@link #timer}, in the order they were scheduled. */
    private List<String> timerRows(UUID lead) {
        return admin.sql("select " + TIMER_ROW
                        + " from northstar.timers where lead_id = :lead order by created_at, attempt")
                .param("lead", lead)
                .query(String.class)
                .list();
    }

    /** status|reason. */
    private String status(UUID timer) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    private String key(UUID timer) {
        return admin.sql("select timer_key from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    private Instant fireAt(UUID timer) {
        return admin.sql("select fire_at from northstar.timers where id = :id")
                .param("id", timer)
                .query(java.time.OffsetDateTime.class)
                .single()
                .toInstant();
    }

    /** summary|timer|attempt|stage|reason|ref of the lead's timer rows. */
    private List<String> timelineRows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || (data->>'timer') || '|' || (data->>'attempt') || '|'
                               || (data->>'stage') || '|' || coalesce(data->>'reason', '') || '|' || ref_id
                        from northstar.timeline_events where lead_id = :lead and type = 'timer'
                        order by occurred_at, id""").param("lead", lead).query(String.class).list();
    }

    /** Whether the job recorded with the timer exists in JobRunr. */
    private boolean jobScheduled(UUID timer) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs j
                        join northstar.timers t on j.id = cast(t.job_id as text)
                        where t.id = :id""").param("id", timer).query(Long.class).single() > 0;
    }

    /** Whether the sweep queued a fire job for the timer. */
    private boolean fireJobQueued(UUID timer) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs
                        where jobsignature like '%FireTimer%' and jobasjson like '%' || :id || '%'
                          and state = 'ENQUEUED'""").param("id", timer.toString()).query(Long.class).single() > 0;
    }

    private long sweeps(UUID tenant) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs
                        where jobsignature like '%SweepTenantTimers%' and jobasjson like '%' || :t || '%'""").param("t", tenant.toString()).query(Long.class).single();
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
