package com.northstar.fakes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.ai.AiService.Answered;
import com.northstar.ai.AiService.Business;
import com.northstar.ai.AiService.EscalationReason;
import com.northstar.ai.AiService.Failed;
import com.northstar.ai.AiService.Result;
import com.northstar.ai.AiService.Score;
import com.northstar.ai.AiService.ScoreData;
import com.northstar.ai.AiService.ScoreRequest;
import com.northstar.ai.AiService.ScoreResult;
import com.northstar.ai.AiService.Scored;
import com.northstar.ai.AiService.Turn;
import com.northstar.ai.AiService.TurnData;
import com.northstar.ai.AiService.TurnRequest;
import com.northstar.ai.AiService.Unusable;
import com.northstar.fakes.FakeAiService.Source;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.LeadScores;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The fake LLM on its own (step 4.1a): deterministic answers, scripted failures, recorded calls. No Spring. */
class FakeAiServiceTests {

    private static final Instant START = Instant.parse("2026-12-15T09:00:00Z");

    private final FakeClock clock = new FakeClock(START);
    private final FakeAiService ai = new FakeAiService(clock);
    private final UUID tenant = UUID.randomUUID();

    @Test
    void scriptedTurnsAnswerInOrderPerLeadThenTheNeutralTurn() {
        UUID one = UUID.randomUUID();
        UUID two = UUID.randomUUID();
        Turn hello = reply("Hello");
        Turn escalate = new Turn(null, List.of(), List.of(), EscalationReason.ASKED_FOR_PERSON);
        ai.script(one, hello, escalate);
        ai.script(two, reply("Hi"));

        assertThat(turnOf(one, "a")).isEqualTo(answered(hello));
        assertThat(turnOf(two, "b")).isEqualTo(answered(reply("Hi")));
        assertThat(ai.remaining(one)).isOne();
        assertThat(turnOf(one, "c")).isEqualTo(answered(escalate));
        assertThat(turnOf(one, "d")).as("nothing left: neutral").isEqualTo(answered(Turn.NEUTRAL));

        assertThat(ai.callsFor(one))
                .extracting(FakeAiService.Call::source)
                .containsExactly(Source.SCRIPTED, Source.SCRIPTED, Source.UNSCRIPTED);
        assertThat(ai.calls()).extracting(FakeAiService.Call::tenantId).containsOnly(tenant);
        assertThat(ai.calls())
                .extracting(call -> call.request().idempotencyKey())
                .containsExactly("a", "b", "c", "d");
    }

    @Test
    void anUnscriptedCallIsNeutralAndRecordedAsUnscripted() {
        UUID lead = UUID.randomUUID();
        assertThat(ai.unscriptedCalls()).as("the AI was not called").isEmpty();

        Result result = turnOf(lead, "k");

        assertThat(result).isEqualTo(new Answered(Turn.NEUTRAL, FakeAiService.MODEL, FakeAiService.USAGE));
        assertThat(ai.unscriptedCalls()).singleElement().satisfies(call -> {
            assertThat(call.request().leadId()).isEqualTo(lead);
            assertThat(call.result()).isEqualTo(result);
        });
    }

    @Test
    void anOutputThatFailsTheSchemaIsUnusable() {
        UUID lead = UUID.randomUUID();
        ai.scriptUnusable(lead, "output_invalid");
        ai.script(lead, reply("Retried"));

        assertThat(turnOf(lead, "k"))
                .isEqualTo(new Unusable("output_invalid", FakeAiService.MODEL, FakeAiService.USAGE));
        assertThat(turnOf(lead, "k")).isEqualTo(answered(reply("Retried")));
        assertThat(ai.callsFor(lead)).extracting(FakeAiService.Call::source).containsOnly(Source.SCRIPTED);
    }

    @Test
    void theSameScriptGivesTheSameAnswers() {
        UUID lead = UUID.randomUUID();
        FakeAiService other = new FakeAiService(new FakeClock(START));
        for (FakeAiService fake : List.of(ai, other)) {
            fake.script(lead, reply("One"), reply("Two"));
            fake.scriptUnusable(lead, "output_invalid");
        }
        List<Result> first = List.of(turnOf(ai, lead, "1"), turnOf(ai, lead, "2"), turnOf(ai, lead, "3"));
        List<Result> second = List.of(turnOf(other, lead, "1"), turnOf(other, lead, "2"), turnOf(other, lead, "3"));
        assertThat(first).isEqualTo(second);
    }

    @Test
    void scriptedFailuresAreClassifiedAndLeaveTheAnswerForTheRetry() {
        UUID lead = UUID.randomUUID();
        ai.script(lead, reply("At last"));
        ai.provider()
                .script(
                        "k",
                        FakeCall.serverError(503),
                        FakeCall.rateLimited(Duration.ofSeconds(30)),
                        FakeCall.clientTimeout(),
                        FakeAiService.keyRejected());

        assertThat(turnOf(lead, "k")).isEqualTo(failed(ActionOutcome.retryable("http_503")));
        assertThat(turnOf(lead, "k"))
                .isEqualTo(failed(ActionOutcome.retryableAfter("http_429", Duration.ofSeconds(30))));
        assertThat(turnOf(lead, "k")).isEqualTo(failed(ActionOutcome.retryable("timeout")));
        assertThat(turnOf(lead, "k"))
                .as("Northstar's own key: permanent, never auth")
                .isEqualTo(failed(ActionOutcome.permanent("provider_key_rejected")));
        assertThat(ai.remaining(lead))
                .as("no answer came back, so none was used")
                .isOne();
        assertThat(turnOf(lead, "k")).isEqualTo(answered(reply("At last")));

        assertThat(ai.callsFor(lead))
                .extracting(FakeAiService.Call::source)
                .containsExactly(Source.FAILED, Source.FAILED, Source.FAILED, Source.FAILED, Source.SCRIPTED);
        assertThat(ai.provider().calls("k")).isEqualTo(5);
        assertThat(ai.provider().effects("k")).isOne();
    }

    @Test
    void anAuthFailureIsRefusedBecauseTheKeyIsNorthstars() {
        UUID lead = UUID.randomUUID();
        ai.provider().script("k", FakeCall.authExpired());
        assertThatThrownBy(() -> turnOf(lead, "k")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aLostResponseUsesUpItsAnswerAndEveryRepeatIsANewCall() {
        UUID lead = UUID.randomUUID();
        ai.script(lead, reply("Lost"), reply("Second"));
        ai.provider().script("k", FakeCall.performedButLost());

        assertThat(turnOf(lead, "k")).isEqualTo(failed(ActionOutcome.retryable("timeout")));
        assertThat(turnOf(lead, "k"))
                .as("the model ran, so the lost answer is gone")
                .isEqualTo(answered(reply("Second")));
        assertThat(ai.provider().effects("k"))
                .as("an LLM honours no idempotency key: the same key twice is two calls")
                .isEqualTo(2);
    }

    @Test
    void aDelayWaitsOnTheFakeClock() throws Exception {
        UUID lead = UUID.randomUUID();
        ai.script(lead, reply("Slow"));
        ai.provider().script("k", FakeCall.delayed(Duration.ofSeconds(90), FakeCall.succeed()));

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Result> result = pool.submit(() -> turnOf(lead, "k"));
            assertThat(clock.awaitWaiting(1, Duration.ofSeconds(5))).isTrue();
            assertThat(result.isDone()).isFalse();
            clock.advance(Duration.ofSeconds(90));
            assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(answered(reply("Slow")));
        }
    }

    @Test
    void aHangEndsOnlyWhenInterrupted() throws Exception {
        UUID lead = UUID.randomUUID();
        ai.provider().script("k", FakeCall.hang());

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Result> result = pool.submit(() -> turnOf(lead, "k"));
            assertThat(ai.provider().awaitInterrupted("k", Duration.ofMillis(200)))
                    .isFalse();
            result.cancel(true);
            assertThat(ai.provider().awaitInterrupted("k", Duration.ofSeconds(5)))
                    .isTrue();
        }
        assertThat(ai.provider().effects("k")).isZero();
    }

    @Test
    void aTurnRunsOnlyInATenantScopeAsTheSystem() {
        UUID lead = UUID.randomUUID();
        assertThatThrownBy(() -> ai.turn(request(lead, "k"))).isInstanceOf(MissingTenantContextException.class);
        TenantContext staff = new TenantContext(tenant, UUID.randomUUID(), Role.STAFF);
        assertThatThrownBy(() -> TenantScope.call(staff, () -> ai.turn(request(lead, "k"))))
                .isInstanceOf(IllegalStateException.class);

        assertThat(ai.calls()).isEmpty();
        assertThat(ai.provider().calls("k")).as("nothing reached the provider").isZero();
    }

    @Test
    void scriptedScoresAnswerInOrderPerLeadApartFromTurnsThenTheNeutralScore() {
        UUID lead = UUID.randomUUID();
        Score hot = new Score(90, List.of(LeadScores.Reason.READY_TO_BOOK));
        ai.scriptScore(lead, hot);
        ai.scriptScoreUnusable(lead, "score_invalid");
        ai.script(lead, reply("Test turn"));

        assertThat(scoreOf(lead, "s1")).isEqualTo(new Scored(hot, FakeAiService.MODEL, FakeAiService.USAGE));
        assertThat(scoreOf(lead, "s2"))
                .isEqualTo(new Unusable("score_invalid", FakeAiService.MODEL, FakeAiService.USAGE));
        assertThat(scoreOf(lead, "s3"))
                .isEqualTo(new Scored(FakeAiService.NEUTRAL_SCORE, FakeAiService.MODEL, FakeAiService.USAGE));
        assertThat(ai.scoreCallsFor(lead))
                .extracting(FakeAiService.ScoreCall::source)
                .containsExactly(Source.SCRIPTED, Source.SCRIPTED, Source.UNSCRIPTED);
        assertThat(ai.remaining(lead)).as("a score never takes a turn's answer").isOne();
        assertThat(ai.calls()).isEmpty();
        assertThat(FakeAiService.NEUTRAL_SCORE.score()).isEqualTo(60);

        ai.provider().script("s4", new FakeCall.Fail((ActionOutcome.Failed) ActionOutcome.retryable("http_503")));
        assertThat(scoreOf(lead, "s4")).isInstanceOf(Failed.class);
        assertThatThrownBy(() -> ai.score(scoreRequest(lead, "k"))).isInstanceOf(MissingTenantContextException.class);
        TenantContext staff = new TenantContext(tenant, UUID.randomUUID(), Role.STAFF);
        assertThatThrownBy(() -> TenantScope.call(staff, () -> ai.score(scoreRequest(lead, "k"))))
                .isInstanceOf(IllegalStateException.class);
    }

    private ScoreResult scoreOf(UUID lead, String key) {
        return SystemScope.call(tenant, () -> ai.score(scoreRequest(lead, key)));
    }

    private static ScoreRequest scoreRequest(UUID lead, String key) {
        return new ScoreRequest(
                key,
                lead,
                "scoring/1",
                "Score the enquiry.",
                new ScoreData(LocalDate.of(2027, 1, 10), "Fixture studio", Map.of(), List.of()));
    }

    private Result turnOf(UUID lead, String key) {
        return turnOf(ai, lead, key);
    }

    private Result turnOf(FakeAiService fake, UUID lead, String key) {
        return SystemScope.call(tenant, () -> fake.turn(request(lead, key)));
    }

    private static TurnRequest request(UUID lead, String key) {
        return new TurnRequest(
                key,
                lead,
                "qualifying",
                "v1",
                "Ask for the shoot date.",
                new TurnData(
                        LocalDate.of(2027, 1, 10),
                        new Business("Fixture studio", null, "English", false, List.of()),
                        List.of(),
                        Map.of(),
                        List.of(),
                        List.of(),
                        List.of()),
                List.of());
    }

    private static Turn reply(String text) {
        return new Turn(text, List.of(), List.of(), null);
    }

    private static Answered answered(Turn turn) {
        return new Answered(turn, FakeAiService.MODEL, FakeAiService.USAGE);
    }

    private static Failed failed(ActionOutcome outcome) {
        return new Failed((ActionOutcome.Failed) outcome);
    }
}
