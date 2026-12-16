package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.FakeClock;
import com.northstar.fakes.FakeProvider;
import com.northstar.fakes.Gate;
import com.northstar.jobs.JobTenantException;
import com.northstar.jobs.Jobs;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Actions;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.NewAction;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The action core (step 1.10, workflow-spec.md sections 9 and 10) against real Postgres with RLS, driven through the
 * fake-adapter kit (step 1.11). Attempts run through {@link ExecuteActionHandler}, exactly as the worker runs them,
 * without waiting for JobRunr to poll.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class ActionsTests {

    /** The standard backoff's waits, in seconds: 30 s, 1 m, 5 m, 15 m, 1 h. */
    private static final long[] WAITS = {30, 60, 300, 900, 3600};

    private final Actions actions;
    private final Approvals approvals;
    private final ExecuteActionHandler executeAction;
    private final TenantActionSweeper tenantSweeper;
    private final FakeProvider provider;
    private final FakeClock clock;
    private final RecordingActionAlerts alerts;
    private final Jobs jobs;
    private final TestData data;
    private final JdbcClient admin;

    ActionsTests(
            @Autowired Actions actions,
            @Autowired Approvals approvals,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired TenantActionSweeper tenantSweeper,
            @Autowired FakeProvider provider,
            @Autowired FakeClock clock,
            @Autowired RecordingActionAlerts alerts,
            @Autowired Jobs jobs,
            @Autowired PostgresAdmin postgres) {
        this.actions = actions;
        this.approvals = approvals;
        this.executeAction = executeAction;
        this.tenantSweeper = tenantSweeper;
        this.provider = provider;
        this.clock = clock;
        this.alerts = alerts;
        this.jobs = jobs;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /**
     * Spring's test framework binds a mock web request to the test thread, and TenantScope refuses the system context
     * on any thread serving a request. Jobs run on worker threads with no request, so these tests drop it first.
     */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void anActionRunsInItsTenantScopeAndSucceeds() {
        TestData.Member member = data.member("admin");
        String key = key();
        ActionView created = create(member, key, false);
        assertThat(created.status()).isEqualTo("pending");
        assertThat(jobsFor(created.id())).isEqualTo(1);

        run(member.tenantId(), created.id());

        assertThat(state(created.id())).isEqualTo("succeeded|1|||");
        assertThat(provider.calls(key)).isOne();
        assertThat(provider.callsFor(key))
                .extracting(FakeProvider.Call::tenantId)
                .containsExactly(member.tenantId());
        assertThat(provider.effects(key)).isOne();
        assertThat(admin.sql("select result->>'providerId' from northstar.actions where id = :id")
                        .param("id", created.id())
                        .query(String.class)
                        .single())
                .isEqualTo("fake-1");
    }

    @Test
    void sameActionCreatedTwiceIsOneRowAndOneJob() {
        TestData.Member member = data.member("admin");
        String key = key();
        Actions.Created first = as(member, () -> actions.create(newAction(key, false)));
        Actions.Created second = as(member, () -> actions.create(newAction(key, false)));

        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.action().id()).isEqualTo(first.action().id());
        assertThat(jobsFor(first.action().id())).isEqualTo(1);
    }

    @Test
    void sameActionExecutedTwiceDoesTheSideEffectOnce() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();

        run(member.tenantId(), id);
        run(member.tenantId(), id); // the job delivered again: the action already succeeded

        assertThat(provider.calls(key)).isOne();
        assertThat(provider.effects(key)).isOne();
        assertThat(state(id)).isEqualTo("succeeded|1|||");
    }

    @Test
    void concurrentDeliveriesOfTheSameJobDoTheSideEffectOnce() throws Exception {
        for (int round = 0; round < 3; round++) {
            TestData.Member member = data.member("admin");
            String key = key();
            UUID id = create(member, key, false).id();
            Gate gate = new Gate();
            provider.script(key, FakeCall.gated(gate));

            try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
                Future<?> first = worker.submit(() -> run(member.tenantId(), id));
                assertThat(gate.awaitArrival(Duration.ofSeconds(5)))
                        .as("attempt 1 is in flight")
                        .isTrue();
                run(member.tenantId(), id); // the same job again, while attempt 1 holds the lease
                assertThat(provider.calls(key)).as("round " + round).isOne();
                gate.release();
                first.get(10, TimeUnit.SECONDS);
            }

            assertThat(provider.calls(key)).as("round " + round).isOne();
            assertThat(provider.effects(key)).isOne();
            assertThat(state(id)).isEqualTo("succeeded|1|||");
        }
    }

    @Test
    void aDelayedCallKeepsTheActionProcessingUntilTheFakeClockMoves() throws Exception {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.script(key, FakeCall.delayed(Duration.ofMinutes(2), FakeCall.succeed()));

        try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
            Future<?> attempt = worker.submit(() -> run(member.tenantId(), id));
            assertThat(clock.awaitWaiting(1, Duration.ofSeconds(5))).isTrue();
            assertThat(state(id)).isEqualTo("processing|1|||");
            assertThat(provider.effects(key)).isZero();

            clock.advance(Duration.ofMinutes(2));
            attempt.get(10, TimeUnit.SECONDS);
        }

        assertThat(state(id)).isEqualTo("succeeded|1|||");
        assertThat(provider.effects(key)).isOne();
    }

    /**
     * A warning, not a feature: when a provider performs the side effect but the response is lost, and the provider
     * does not honour idempotency keys (Meta's Conversions API does not), the retry performs it again. Such a type needs
     * its own dedupe before sending.
     */
    @Test
    void lostResponseWithoutProviderIdempotencyDuplicatesTheEffect() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.script(key, FakeCall.performedButLost());

        run(member.tenantId(), id);
        assertThat(state(id)).isEqualTo("pending|1|retryable|timeout|");
        makeDue(id);
        run(member.tenantId(), id);

        assertThat(state(id)).isEqualTo("succeeded|2|||");
        assertThat(provider.effects(key)).as("sent twice").isEqualTo(2);
    }

    @Test
    void lostResponseWithProviderIdempotencyStaysOneEffect() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.honourIdempotencyKeyFor(key);
        provider.script(key, FakeCall.performedButLost());

        run(member.tenantId(), id);
        makeDue(id);
        run(member.tenantId(), id);

        assertThat(state(id)).isEqualTo("succeeded|2|||");
        assertThat(provider.calls(key)).isEqualTo(2);
        assertThat(provider.effects(key))
                .as("the provider deduplicated the retry")
                .isOne();
    }

    @Test
    void anAttemptLostToACrashIsTakenOverAfterItsLease() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        // A worker claimed attempt 1 and died before recording it.
        admin.sql("""
                        update northstar.actions set status = 'processing', attempts = 1, next_attempt_at = null,
                               lease_expires_at = now() + interval '5 minutes' where id = :id""").param("id", id).update();
        run(member.tenantId(), id);
        assertThat(provider.calls(key)).as("lease still live").isZero();

        admin.sql("update northstar.actions set lease_expires_at = now() - interval '1 second' where id = :id")
                .param("id", id)
                .update();
        run(member.tenantId(), id);

        assertThat(provider.calls(key)).isOne();
        assertThat(state(id)).as("the lost attempt still counts").isEqualTo("succeeded|2|||");
    }

    @Test
    void retryableFailuresFollowTheBackoffTableThenFailWithAnAlert() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.script(
                key,
                FakeCall.serverError(503),
                FakeCall.serverError(503),
                FakeCall.clientTimeout(),
                FakeCall.serverError(503),
                FakeCall.serverError(503),
                FakeCall.serverError(502));

        for (int attempt = 1; attempt <= 5; attempt++) {
            run(member.tenantId(), id);
            assertThat(state(id)).startsWith("pending|" + attempt + "|retryable|");
            assertThat(secondsUntilNextAttempt(id))
                    .as("wait after attempt " + attempt)
                    .isCloseTo(WAITS[attempt - 1], within(5.0));
            run(member.tenantId(), id); // early: not due yet, nothing happens
            assertThat(provider.calls(key)).isEqualTo(attempt);
            makeDue(id);
        }
        run(member.tenantId(), id);

        assertThat(provider.calls(key)).as("a first try plus 5 retries").isEqualTo(6);
        assertThat(state(id)).isEqualTo("failed|6|retryable|http_502|");
        assertThat(alerts.of(id))
                .containsExactly(
                        "failed_repeatedly|" + id + "|3|retryable|timeout", "failed|" + id + "|6|retryable|http_502");
        assertThat(as(member, actions::failed)).extracting(ActionView::id).contains(id);

        run(member.tenantId(), id); // a failed action never runs again, and never alerts twice
        assertThat(provider.calls(key)).isEqualTo(6);
        assertThat(alerts.of(id)).hasSize(2);
        assertThat(provider.effects(key)).isZero();
    }

    @Test
    void aThirdAttemptThatIsAlsoTheLastSendsOnlyTheFinalAlert() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.script(
                key, FakeCall.serverError(503), FakeCall.serverError(503), FakeCall.rejected("invalid_recipient"));

        run(member.tenantId(), id);
        makeDue(id);
        run(member.tenantId(), id);
        makeDue(id);
        run(member.tenantId(), id);

        assertThat(state(id)).isEqualTo("failed|3|permanent|invalid_recipient|");
        assertThat(alerts.of(id)).containsExactly("failed|" + id + "|3|permanent|invalid_recipient");
    }

    @Test
    void aLongerRetryAfterDelaysTheNextAttemptButNeverPastTheWindow() {
        TestData.Member member = data.member("admin");
        String later = key();
        UUID delayed = create(member, later, false).id();
        provider.script(later, FakeCall.rateLimited(Duration.ofMinutes(10)));
        run(member.tenantId(), delayed);
        assertThat(secondsUntilNextAttempt(delayed)).isCloseTo(600, within(5.0));

        String shorter = key();
        UUID scheduled = create(member, shorter, false).id();
        provider.script(shorter, FakeCall.rateLimited(Duration.ofSeconds(5)));
        run(member.tenantId(), scheduled);
        assertThat(secondsUntilNextAttempt(scheduled))
                .as("never earlier than the schedule")
                .isCloseTo(30, within(5.0));

        String tooLong = key();
        UUID capped = create(member, tooLong, false).id();
        provider.script(tooLong, FakeCall.rateLimited(Duration.ofHours(5)));
        run(member.tenantId(), capped);
        assertThat(admin.sql("""
                        select extract(epoch from next_attempt_at - created_at)::float8
                        from northstar.actions where id = :id""").param("id", capped).query(Double.class).single())
                .as("capped at the 81.5-minute window")
                .isCloseTo(4890, within(5.0));
    }

    @Test
    void aPermanentFailureFailsAtOnceWithOneAlert() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.script(key, FakeCall.rejected("invalid_recipient"));

        run(member.tenantId(), id);
        run(member.tenantId(), id);

        assertThat(provider.calls(key)).isOne();
        assertThat(state(id)).isEqualTo("failed|1|permanent|invalid_recipient|");
        assertThat(alerts.of(id)).containsExactly("failed|" + id + "|1|permanent|invalid_recipient");
        assertThat(provider.effects(key)).isZero();
    }

    @Test
    void anAdapterThatThrowsIsRecordedAsRetryable() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.script(key, FakeCall.throwing());

        run(member.tenantId(), id);

        assertThat(state(id)).isEqualTo("pending|1|retryable|unexpected_error|");
        assertThat(provider.effects(key)).isZero();
    }

    @Test
    void anAuthFailurePausesWithoutUsingAnAttemptAndResumes() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();
        provider.script(key, FakeCall.authExpired(), FakeCall.authExpired());

        run(member.tenantId(), id);
        assertThat(state(id)).isEqualTo("paused|0|auth|token_expired|");
        assertThat(alerts.of(id)).containsExactly("auth_failed|" + id + "|token_expired");
        run(member.tenantId(), id);
        assertThat(provider.calls(key)).as("paused actions don't run").isOne();

        assertThat(as(member, () -> actions.resumePaused(FakeActionHandlers.TYPE)))
                .isPositive();
        run(member.tenantId(), id);
        assertThat(state(id)).isEqualTo("paused|0|auth|token_expired|");
        as(member, () -> actions.resumePaused(FakeActionHandlers.TYPE));
        run(member.tenantId(), id);

        assertThat(provider.calls(key)).isEqualTo(3);
        assertThat(state(id)).as("only the successful attempt counts").isEqualTo("succeeded|1|||");
        assertThat(provider.effects(key)).isOne();
    }

    @Test
    void aHandlerPastItsTimeoutIsRecordedAsRetryableAndInterrupted() throws Exception {
        TestData.Member member = data.member("admin");
        String key = key();
        provider.script(key, FakeCall.hang());
        UUID id = as(
                        member,
                        () -> actions.create(new NewAction(
                                FakeActionHandlers.QUICK_TYPE,
                                key,
                                ActionMode.AUTOMATIC,
                                ActionApproval.NONE,
                                null,
                                null,
                                null,
                                null)))
                .action()
                .id();

        long started = System.nanoTime();
        run(member.tenantId(), id);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        assertThat(state(id)).isEqualTo("pending|1|retryable|timeout|");
        assertThat(admin.sql("select lease_expires_at is null from northstar.actions where id = :id")
                        .param("id", id)
                        .query(Boolean.class)
                        .single())
                .as("recorded, not left processing for a takeover")
                .isTrue();
        assertThat(provider.awaitInterrupted(key, Duration.ofSeconds(5))).isTrue();
        assertThat(provider.effects(key)).isZero();
    }

    @Test
    void handlerTimeoutsMustBeShorterThanTheLease() {
        FakeActionHandler quick = new FakeActionHandler("test.limit", Duration.ofMillis(300), provider);
        assertThatThrownBy(() -> new ActionHandlers(List.of(quick), Duration.ofMillis(300), null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shorter than the lease");
        assertThatThrownBy(() -> new ActionHandlers(List.of(quick, quick), Duration.ofMinutes(5), null, null))
                .hasMessageContaining("Two action handlers");
    }

    @Test
    void needsReviewDoesNotRunUntilApproved() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, true).id();
        assertThat(state(id)).isEqualTo("needs_review|0|||");
        assertThat(jobsFor(id)).isZero();

        run(member.tenantId(), id);
        tenantSweeperRun(member.tenantId());
        assertThat(provider.calls(key)).isZero();

        // Decided through Approvals since step 3.7b: an admin approves a lead-less action.
        ActionView approved = as(member, () -> approvals.approve(id)).action();
        assertThat(approved.status()).isEqualTo("pending");
        assertThat(approved.approverMembershipId()).isEqualTo(member.membershipId());
        assertThat(approved.approvedAt()).isNotNull();
        assertThat(approved.reviewDecision()).isEqualTo("approved");
        assertThat(audit(member.tenantId(), id))
                .containsExactly(
                        "action.approved|" + member.userId() + "|{\"to\": \"pending\", \"from\": \"needs_review\"}");

        run(member.tenantId(), id);
        assertThat(provider.calls(key)).isOne();
        assertThat(state(id)).isEqualTo("succeeded|1|||");
    }

    @Test
    void theSweeperQueuesDueActionsWhoseJobWasLost() {
        TestData.Member member = data.member("admin");
        UUID id = create(member, key(), false).id();
        admin.sql("delete from jobrunr.jobrunr_jobs where jobasjson like :id")
                .param("id", "%" + id + "%")
                .update();
        assertThat(jobsFor(id)).isZero();

        tenantSweeperRun(member.tenantId());
        tenantSweeperRun(member.tenantId()); // the same due time gives the same job ID: still one job

        assertThat(jobsFor(id)).isOne();
    }

    // A later start (step 4.4b)

    @Test
    void P1_anActionCreatedToStartLaterRunsOnceAndNeverBeforeItsStart() {
        TestData.Member member = data.member("admin");
        String key = key();
        Instant start = Instant.now().plus(Duration.ofMinutes(30));

        Actions.Created first = as(member, () -> actions.create(startingAt(key, start)));
        Actions.Created again = as(member, () -> actions.create(startingAt(key, start.plus(Duration.ofMinutes(5)))));

        UUID id = first.action().id();
        assertThat(first.action().status()).isEqualTo("pending");
        assertThat(first.action().nextAttemptAt()).isEqualTo(start.truncatedTo(ChronoUnit.MICROS));
        assertThat(again.created()).isFalse();
        assertThat(again.action().nextAttemptAt())
                .as("the same key again moves nothing")
                .isEqualTo(first.action().nextAttemptAt());
        assertThat(startAt(id)).isEqualTo(first.action().nextAttemptAt());
        assertThat(jobStates(id)).as("one job, for that time").containsExactly("SCHEDULED");

        run(member.tenantId(), id); // early
        tenantSweeperRun(member.tenantId());
        assertThat(provider.calls(key)).isZero();
        assertThat(state(id)).isEqualTo("pending|0|||");
        assertThat(jobsFor(id)).as("the sweep leaves it alone until it is due").isOne();

        makeDue(id);
        run(member.tenantId(), id);
        run(member.tenantId(), id);
        assertThat(provider.effects(key)).isOne();
        assertThat(state(id)).isEqualTo("succeeded|1|||");
    }

    @Test
    void aDelayedActionWhoseJobWasLostIsSweptOnceItIsDue() {
        TestData.Member member = data.member("admin");
        UUID id = as(
                        member,
                        () -> actions.create(startingAt(key(), Instant.now().plus(Duration.ofMinutes(30)))))
                .action()
                .id();
        admin.sql("delete from jobrunr.jobrunr_jobs where jobasjson like :id")
                .param("id", "%" + id + "%")
                .update();

        tenantSweeperRun(member.tenantId());
        assertThat(jobsFor(id)).as("not due").isZero();

        makeDue(id);
        tenantSweeperRun(member.tenantId());
        assertThat(jobsFor(id)).isOne();
    }

    @Test
    void aStartThatIsNotAheadIsNoStart() {
        TestData.Member member = data.member("admin");
        String key = key();
        ActionView created = as(
                        member,
                        () -> actions.create(startingAt(key, Instant.now().minusSeconds(60))))
                .action();

        assertThat(startAt(created.id())).isNull();
        assertThat(created.nextAttemptAt()).isCloseTo(created.createdAt(), within(5, ChronoUnit.SECONDS));
        run(member.tenantId(), created.id());
        assertThat(provider.calls(key)).isOne();
    }

    @Test
    void aDelayedActionsRetryWindowCountsFromItsStart() {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = as(member, () -> actions.create(startingAt(key, Instant.now().plus(Duration.ofHours(3)))))
                .action()
                .id();
        // Its start is now: it was created three hours ago, longer than the whole 81.5-minute window.
        admin.sql("""
                        update northstar.actions
                        set created_at = now() - interval '3 hours', start_at = now(), next_attempt_at = now()
                        where id = :id""").param("id", id).update();
        provider.script(key, FakeCall.rateLimited(Duration.ofMinutes(10)));

        run(member.tenantId(), id);

        assertThat(secondsUntilNextAttempt(id))
                .as("the provider's Retry-After still fits")
                .isCloseTo(600, within(5.0));
    }

    @Test
    void anActionThatWaitsForReviewTakesNoStart() {
        assertThatThrownBy(() -> new NewAction(
                        FakeActionHandlers.TYPE,
                        key(),
                        ActionMode.APPROVAL,
                        ActionApproval.ADMIN,
                        "{}",
                        null,
                        null,
                        null,
                        null,
                        null,
                        Instant.now().plusSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
        TestData.Member member = data.member("admin");
        UUID waiting = create(member, key(), true).id();
        assertThatThrownBy(() -> admin.sql("update northstar.actions set start_at = now() where id = :id")
                        .param("id", waiting)
                        .update())
                .as("the database's own rule")
                .rootCause()
                .hasMessageContaining("actions_start_without_review");
    }

    @Test
    void P10_jobWithoutATenantFailsLoudlyAndRunsNothing(CapturedOutput output) {
        TestData.Member member = data.member("admin");
        String key = key();
        UUID id = create(member, key, false).id();

        assertThatThrownBy(() -> executeAction.run(new ExecuteAction(null, id))).isInstanceOf(JobTenantException.class);
        assertThatThrownBy(() -> executeAction.run(new ExecuteAction(UUID.randomUUID(), id)))
                .isInstanceOf(JobTenantException.class);

        assertThat(output.getAll())
                .contains("ERROR")
                .contains("job.tenant_missing")
                .contains("job.tenant_unknown");
        assertThat(provider.calls(key)).isZero();
        assertThat(state(id)).isEqualTo("pending|0|||");
    }

    @Test
    void P10_jobCannotSeeAnotherTenantsActions(CapturedOutput output) {
        TestData.Member mine = data.member("admin");
        TestData.Member theirs = data.member("admin");
        String key = key();
        UUID theirAction = create(theirs, key, false).id();

        run(mine.tenantId(), theirAction); // a job for my tenant naming their action

        assertThat(provider.calls(key)).isZero();
        assertThat(state(theirAction)).isEqualTo("pending|0|||");
        assertThat(output.getAll()).contains("Not found: action " + theirAction);
        assertThat(as(mine, () -> actions.find(theirAction))).isEmpty();
        assertThat(as(mine, actions::failed)).extracting(ActionView::id).doesNotContain(theirAction);
    }

    @Test
    void P10_aTenantCanOnlyQueueJobsForItself() {
        TestData.Member mine = data.member("admin");
        UUID other = data.tenant();
        assertThatThrownBy(() -> as(mine, () -> {
                    jobs.enqueue(UUID.randomUUID(), new ExecuteAction(other, UUID.randomUUID()));
                    return null;
                }))
                .isInstanceOf(JobTenantException.class);
        assertThatThrownBy(() -> jobs.enqueue(UUID.randomUUID(), new ExecuteAction(null, UUID.randomUUID())))
                .isInstanceOf(JobTenantException.class);
    }

    // Helpers.

    private ActionView create(TestData.Member member, String key, boolean needsReview) {
        return as(member, () -> actions.create(newAction(key, needsReview))).action();
    }

    private static NewAction newAction(String key, boolean needsReview) {
        return new NewAction(
                FakeActionHandlers.TYPE,
                key,
                needsReview ? ActionMode.APPROVAL : ActionMode.AUTOMATIC,
                needsReview ? ActionApproval.ADMIN : ActionApproval.NONE,
                "{\"draft\": \"quote-v1\"}",
                null,
                null,
                null);
    }

    private static NewAction startingAt(String key, Instant start) {
        return new NewAction(
                FakeActionHandlers.TYPE,
                key,
                ActionMode.AUTOMATIC,
                ActionApproval.NONE,
                "{}",
                null,
                null,
                null,
                null,
                null,
                start);
    }

    private Instant startAt(UUID id) {
        return admin.sql("select start_at from northstar.actions where id = :id")
                .param("id", id)
                .query((row, n) -> row.getTimestamp("start_at") == null
                        ? null
                        : row.getTimestamp("start_at").toInstant())
                .optional()
                .orElse(null);
    }

    private List<String> jobStates(UUID actionId) {
        return admin.sql("select state from jobrunr.jobrunr_jobs where jobasjson like :id")
                .param("id", "%" + actionId + "%")
                .query(String.class)
                .list();
    }

    private static <T> T as(TestData.Member member, Supplier<T> work) {
        return TenantScope.call(new TenantContext(member.tenantId(), member.userId(), Role.ADMIN), work);
    }

    private void run(UUID tenantId, UUID actionId) {
        executeAction.run(new ExecuteAction(tenantId, actionId));
    }

    private void tenantSweeperRun(UUID tenantId) {
        tenantSweeper.run(new SweepTenantActions(tenantId));
    }

    private static String key() {
        return "test:" + UUID.randomUUID();
    }

    /** status|attempts|last_error_class|last_error_code| */
    private String state(UUID id) {
        Map<String, Object> row = admin.sql("""
                        select status, attempts, coalesce(last_error_class, '') as error_class,
                               coalesce(last_error_code, '') as error_code
                        from northstar.actions where id = :id""").param("id", id).query().singleRow();
        return row.get("status") + "|" + row.get("attempts") + "|" + row.get("error_class") + "|"
                + row.get("error_code") + "|";
    }

    private double secondsUntilNextAttempt(UUID id) {
        return admin.sql(
                        "select extract(epoch from next_attempt_at - now())::float8 from northstar.actions where id = :id")
                .param("id", id)
                .query(Double.class)
                .single();
    }

    private void makeDue(UUID id) {
        admin.sql("update northstar.actions set next_attempt_at = now() - interval '1 second' where id = :id")
                .param("id", id)
                .update();
    }

    private int jobsFor(UUID actionId) {
        return admin.sql("select count(*) from jobrunr.jobrunr_jobs where jobasjson like :id")
                .param("id", "%" + actionId + "%")
                .query(Integer.class)
                .single();
    }

    private List<String> audit(UUID tenant, UUID target) {
        return admin.sql("""
                        select action || '|' || coalesce(actor_user_id::text, '') || '|' || coalesce(metadata::text, '')
                        from northstar.audit_log where tenant_id = :t and target_id = :id order by created_at""")
                .param("t", tenant)
                .param("id", target)
                .query(String.class)
                .list();
    }
}
