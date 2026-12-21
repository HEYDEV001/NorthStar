package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.RecurringPlatformJob;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The Google connect attempts' sweep (step 6.2a; integration-specs.md section 4, data-model.md section 14) against
 * Postgres with RLS on: every minute, a state past its 10 minutes expires, a code the worker never took within its 10
 * minutes fails (audited, an ERROR line), an exchange still running after 15 minutes fails as interrupted (audited, an
 * ERROR line), and finished attempts go after 30 days; open and fresh attempts stay, another tenant's are never touched
 * (P9), and a second run changes nothing (P1).
 *
 * <p>Attempts are made and aged as postgres, with the table's triggers off for the ageing statement only, since the
 * database alone sets both lifetimes. The worker is off here; another cached context may run one, whose sweep does the
 * same, so checks are by row, never a count across tenants.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class GoogleConnectSweepTests {

    private final GoogleConnectSweeper platformSweeper;
    private final TenantGoogleConnectSweeper tenantSweeper;
    private final List<RecurringPlatformJob> recurringJobs;
    private final TestData data;
    private final JdbcClient admin;

    GoogleConnectSweepTests(
            @Autowired GoogleConnectSweeper platformSweeper,
            @Autowired TenantGoogleConnectSweeper tenantSweeper,
            @Autowired List<RecurringPlatformJob> recurringJobs,
            @Autowired PostgresAdmin postgres) {
        this.platformSweeper = platformSweeper;
        this.tenantSweeper = tenantSweeper;
        this.recurringJobs = recurringJobs;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void theSweepRunsEveryMinuteOnTheWorker() {
        assertThat(recurringJobs)
                .filteredOn(job -> job.id().equals("sweep-google-connect-attempts"))
                .singleElement()
                .satisfies(job -> {
                    assertThat(job.interval()).isEqualTo(Duration.ofMinutes(1));
                    assertThat(job.request()).isInstanceOf(SweepGoogleConnectAttempts.class);
                });
    }

    @Test
    void thePlatformSweepQueuesOneSweepPerTenantWithAttemptsToTidy() {
        UUID tenant = data.tenant();
        UUID attempt = attempt(tenant, "started");
        age(attempt, "state_expires_at", "11 minutes");
        UUID quiet = data.tenant();
        attempt(quiet, "started");

        long before = interval();
        GoogleConnectDriver.outsideRequest(() -> platformSweeper.run(new SweepGoogleConnectAttempts()));
        long after = interval();

        assertThat(jobExists(GoogleConnectSweeper.sweepJobIdFor(tenant, before))
                        || jobExists(GoogleConnectSweeper.sweepJobIdFor(tenant, after)))
                .as("one sweep queued for the tenant")
                .isTrue();
        assertThat(jobExists(GoogleConnectSweeper.sweepJobIdFor(quiet, before))
                        || jobExists(GoogleConnectSweeper.sweepJobIdFor(quiet, after)))
                .as("nothing to tidy there yet")
                .isFalse();
    }

    @Test
    void anExpiredStateExpiresAndALiveOneStays() {
        UUID tenant = data.tenant();
        UUID expired = attempt(tenant, "started");
        age(expired, "state_expires_at", "10 minutes 1 second");
        UUID live = attempt(tenant, "started");

        sweep(tenant);

        assertThat(row(expired)).containsEntry("status", "expired").containsEntry("code_verifier", null);
        assertThat(row(live)).containsEntry("status", "started");
        assertThat(row(live).get("code_verifier")).isNotNull();
    }

    @Test
    void aCodeTheWorkerNeverTookFailsAuditedAndLoud(CapturedOutput output) {
        UUID tenant = data.tenant();
        UUID expired = attempt(tenant, "code_received");
        age(expired, "code_expires_at", "10 minutes 1 second");
        UUID live = attempt(tenant, "code_received");

        sweep(tenant);

        assertThat(row(expired))
                .containsEntry("status", "failed")
                .containsEntry("result_code", "authorization_code_expired")
                .containsEntry("authorization_code", null)
                .containsEntry("code_verifier", null);
        assertThat(row(live)).containsEntry("status", "code_received");
        assertThat(failures(tenant))
                .containsExactly(
                        Map.of(
                                "target_id",
                                expired,
                                "metadata",
                                "{\"to\": \"failed\", \"from\": \"code_received\", \"reason\": \"authorization_code_expired\"}"));
        assertThat(output.getAll())
                .contains(
                        "google_connect.failed attempt_id=" + expired + " code=authorization_code_expired final=true");
    }

    @Test
    void anExchangeStillRunningAfterFifteenMinutesFailsAsInterrupted(CapturedOutput output) {
        UUID tenant = data.tenant();
        UUID stuck = attempt(tenant, "exchanging");
        age(stuck, "updated_at", "15 minutes 1 second");
        UUID running = attempt(tenant, "exchanging");
        age(running, "updated_at", "5 minutes");

        sweep(tenant);

        assertThat(row(stuck)).containsEntry("status", "failed").containsEntry("result_code", "exchange_interrupted");
        assertThat(row(running)).containsEntry("status", "exchanging");
        assertThat(failures(tenant)).extracting(f -> f.get("target_id")).containsExactly(stuck);
        assertThat(output.getAll())
                .contains("google_connect.failed attempt_id=" + stuck + " code=exchange_interrupted final=true");
    }

    @Test
    void finishedAttemptsGoAfterThirtyDays() {
        UUID tenant = data.tenant();
        UUID oldFailed = attempt(tenant, "failed");
        UUID oldReplaced = attempt(tenant, "replaced");
        UUID oldExpired = attempt(tenant, "expired");
        for (UUID old : List.of(oldFailed, oldReplaced, oldExpired)) age(old, "created_at", "30 days 1 minute");
        UUID recent = attempt(tenant, "failed");
        age(recent, "created_at", "29 days");

        sweep(tenant);

        for (UUID old : List.of(oldFailed, oldReplaced, oldExpired))
            assertThat(exists(old)).isFalse();
        assertThat(exists(recent)).isTrue();
    }

    @Test
    void P1_aSecondSweepChangesNothing() {
        UUID tenant = data.tenant();
        UUID code = attempt(tenant, "code_received");
        age(code, "code_expires_at", "11 minutes");
        UUID stuck = attempt(tenant, "exchanging");
        age(stuck, "updated_at", "16 minutes");

        sweep(tenant);
        Map<String, Object> codeAfterFirst = row(code);
        sweep(tenant);

        assertThat(row(code)).isEqualTo(codeAfterFirst);
        assertThat(failures(tenant)).hasSize(2);
    }

    @Test
    void P9_aTenantsSweepTouchesOnlyItsOwnAttempts() {
        UUID ours = data.tenant();
        UUID theirs = data.tenant();
        UUID theirState = attempt(theirs, "started");
        age(theirState, "state_expires_at", "11 minutes");
        UUID theirCode = attempt(theirs, "code_received");
        age(theirCode, "code_expires_at", "11 minutes");
        UUID theirOld = attempt(theirs, "failed");
        age(theirOld, "created_at", "31 days");

        sweep(ours);

        assertThat(row(theirState)).containsEntry("status", "started");
        assertThat(row(theirCode)).containsEntry("status", "code_received");
        assertThat(exists(theirOld)).isTrue();
        assertThat(failures(theirs)).isEmpty();
    }

    private void sweep(UUID tenant) {
        GoogleConnectDriver.outsideRequest(() -> tenantSweeper.run(new SweepTenantGoogleConnectAttempts(tenant)));
    }

    /** An attempt of a new member's own calendar, moved to the status given as the flow would have. */
    private UUID attempt(UUID tenant, String status) {
        UUID membership = data.membership(tenant, data.user(), "staff", "active");
        UUID id = admin.sql("""
                        insert into northstar.google_connect_attempts
                          (tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status)
                        values (:t, :m, :m, :hash, :verifier, 'started') returning id""")
                .param("t", tenant)
                .param("m", membership)
                .param("hash", OAuthValues.sha256Hex(OAuthValues.randomToken()))
                .param("verifier", OAuthValues.randomToken())
                .query(UUID.class)
                .single();
        switch (status) {
            case "started" -> {}
            case "replaced", "expired" -> update(id, "status = '" + status + "', code_verifier = null");
            case "code_received", "exchanging", "failed" -> {
                update(id, "status = 'code_received', authorization_code = '4/0A-sweep-test-code'");
                if (status.equals("exchanging")) {
                    update(id, "status = 'exchanging', authorization_code = null, code_verifier = null");
                } else if (status.equals("failed")) {
                    update(
                            id,
                            "status = 'failed', result_code = 'scopes_missing', authorization_code = null,"
                                    + " code_verifier = null");
                }
            }
            default -> throw new IllegalArgumentException(status);
        }
        return id;
    }

    private void update(UUID id, String set) {
        admin.sql("update northstar.google_connect_attempts set " + set + " where id = :id")
                .param("id", id)
                .update();
    }

    /** As if that much time had passed for this column, with the table's triggers off for this statement only. */
    private void age(UUID id, String column, String interval) {
        admin.sql("do $$ begin set local session_replication_role = replica; update northstar.google_connect_attempts"
                        + " set " + column + " = " + column + " - interval '" + interval + "' where id = '" + id
                        + "'; end $$")
                .update();
    }

    private Map<String, Object> row(UUID id) {
        return admin.sql("""
                        select status, result_code, code_verifier, authorization_code, code_expires_at, updated_at
                        from northstar.google_connect_attempts where id = :id""").param("id", id).query().singleRow();
    }

    private boolean exists(UUID id) {
        return admin.sql("select count(*) from northstar.google_connect_attempts where id = :id")
                        .param("id", id)
                        .query(Long.class)
                        .single()
                > 0;
    }

    private List<Map<String, Object>> failures(UUID tenant) {
        return admin.sql("""
                        select target_id, metadata::text as metadata from northstar.audit_log
                        where tenant_id = :t and action = 'calendar.connect_failed' and target_table = 'google_connect_attempts'
                        order by created_at""").param("t", tenant).query().listOfRows();
    }

    private static long interval() {
        return Instant.now().getEpochSecond() / GoogleConnectSweeper.INTERVAL.toSeconds();
    }

    private boolean jobExists(UUID jobId) {
        return admin.sql("select count(*) from jobrunr.jobrunr_jobs where id = :id")
                        .param("id", jobId.toString())
                        .query(Long.class)
                        .single()
                > 0;
    }
}
