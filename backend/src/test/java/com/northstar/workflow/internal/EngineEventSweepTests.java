package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.RecurringPlatformJob;
import com.northstar.tenancy.TenantDirectory;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The engine's event sweep (step 3.4a, workflow-spec.md section 6): only a lead's oldest unprocessed event can be due,
 * when it was never attempted and is past the grace period or its retry was due longer ago than that; the sweep queues
 * the processing job of each due one and nothing else, in its own tenant only (P9). A job it queues then processes the
 * lead's queue as any other.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EngineEventSweepTests {

    private final EventSweeper platformSweeper;
    private final TenantEventSweeper tenantSweeper;
    private final ProcessEngineEventHandler job;
    private final TenantDirectory directory;
    private final List<RecurringPlatformJob> recurringJobs;
    private final TestData data;
    private final JdbcClient admin;

    EngineEventSweepTests(
            @Autowired EventSweeper platformSweeper,
            @Autowired TenantEventSweeper tenantSweeper,
            @Autowired ProcessEngineEventHandler job,
            @Autowired TenantDirectory directory,
            @Autowired List<RecurringPlatformJob> recurringJobs,
            @Autowired PostgresAdmin postgres) {
        this.platformSweeper = platformSweeper;
        this.tenantSweeper = tenantSweeper;
        this.job = job;
        this.directory = directory;
        this.recurringJobs = recurringJobs;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void theSweepRunsEveryMinuteOnTheWorker() {
        assertThat(recurringJobs)
                .filteredOn(job -> job.id().equals("sweep-unprocessed-events"))
                .singleElement()
                .satisfies(job -> {
                    assertThat(job.interval()).isEqualTo(Duration.ofMinutes(1));
                    assertThat(job.request()).isInstanceOf(SweepEvents.class);
                });
    }

    @Test
    void theSweepQueuesOnlyEachLeadsOldestEventWhenItIsDue() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID version = data.workflow(tenant, StageMoveConfigs.revision1()).versionId();
        UUID stranded = data.leadInStage(tenant, version, null, "new", null);
        UUID fresh = data.leadInStage(tenant, version, null, "new", null);
        UUID waiting = data.leadInStage(tenant, version, null, "new", null);
        UUID retryLost = data.leadInStage(tenant, version, null, "new", null);

        UUID strandedHead = event(tenant, stranded, "5 minutes", 0, null);
        UUID strandedNext = event(tenant, stranded, "4 minutes", 0, null);
        UUID freshHead = event(tenant, fresh, "10 seconds", 0, null);
        UUID waitingHead = event(tenant, waiting, "1 hour", 1, "10 minutes"); // its retry is 10 minutes ahead
        UUID behindWaiting = event(tenant, waiting, "50 minutes", 0, null);
        UUID retryLostHead = event(tenant, retryLost, "1 hour", 2, "-5 minutes"); // its retry was due 5 minutes ago
        UUID leadless = event(tenant, null, "3 minutes", 0, null);

        assertThat(directory.tenantsWithUnprocessedEvents(EventSweeper.GRACE)).contains(tenant);
        asWorker(() -> tenantSweeper.run(new SweepTenantEvents(tenant)));

        assertThat(queued(strandedHead)).isTrue();
        assertThat(queued(retryLostHead)).isTrue();
        assertThat(queued(leadless)).isTrue();
        assertThat(queued(strandedNext))
                .as("a later event is processed with its lead's queue")
                .isFalse();
        assertThat(queued(freshHead))
                .as("inside the grace period, its own job has its turn")
                .isFalse();
        assertThat(queued(waitingHead)).as("its retry is not due").isFalse();
        assertThat(queued(behindWaiting))
                .as("it waits behind its lead's oldest")
                .isFalse();

        // The queued job processes the stranded lead's queue, oldest first.
        asWorker(() -> job.run(new ProcessEngineEvent(tenant, strandedHead)));
        assertThat(outcome(strandedHead)).isEqualTo("moved");
        assertThat(outcome(strandedNext)).isEqualTo("no_exit");
    }

    @Test
    void P9_eachTenantsSweepQueuesOnlyItsOwnEvents() {
        UUID tenant = data.tenant();
        UUID other = data.tenant();
        UUID mine = event(tenant, null, "5 minutes", 0, null);
        UUID theirs = event(other, null, "5 minutes", 0, null);
        UUID onlyFresh = data.tenant();
        event(onlyFresh, null, "10 seconds", 0, null);

        assertThat(directory.tenantsWithUnprocessedEvents(EventSweeper.GRACE))
                .contains(tenant, other)
                .doesNotContain(onlyFresh)
                .doesNotHaveDuplicates();
        asWorker(() -> tenantSweeper.run(new SweepTenantEvents(tenant)));

        assertThat(queued(mine)).isTrue();
        assertThat(queued(theirs)).isFalse();
    }

    @Test
    void thePlatformSweepQueuesOneSweepForEachTenantWithADueEvent() {
        UUID tenant = data.tenant();
        event(tenant, null, "5 minutes", 0, null);

        long before = sweeps(tenant);
        platformSweeper.run(new SweepEvents());

        assertThat(sweeps(tenant)).isGreaterThan(before);
    }

    // Helpers

    /**
     * An unprocessed event of the lead (null: none), received that long ago, with this many failed attempts and, when
     * one failed, its retry due that far ahead (a Postgres interval, negative for the past).
     */
    private UUID event(UUID tenant, UUID lead, String age, int attempts, String retryIn) {
        return admin.sql("""
                        insert into northstar.events
                          (tenant_id, lead_id, type, dedupe_key, received_at, attempts, error_code, next_attempt_at)
                        values (:t, :lead, 'message.received', :key, now() - cast(:age as interval), :attempts,
                                case when :attempts > 0 then 'processing_failed' end,
                                now() + cast(:retry as interval))
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
                .param("age", age)
                .param("attempts", attempts)
                .param("retry", retryIn)
                .query(UUID.class)
                .single();
    }

    /** Whether a processing job for this event was queued (the job's arguments name it). */
    private boolean queued(UUID event) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs
                        where jobsignature like '%ProcessEngineEvent%' and jobasjson like '%' || :id || '%'""").param("id", event.toString()).query(Long.class).single() > 0;
    }

    private long sweeps(UUID tenant) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs
                        where jobsignature like '%SweepTenantEvents%' and jobasjson like '%' || :t || '%'""").param("t", tenant.toString()).query(Long.class).single();
    }

    private String outcome(UUID event) {
        return admin.sql("select outcome from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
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
}
