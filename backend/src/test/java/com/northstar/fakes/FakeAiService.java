package com.northstar.fakes;

import com.northstar.ai.AiService;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.LeadScores;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A deterministic fake of the LLM behind {@link AiService} (step 4.1a, integration-specs.md section 6). Tests script
 * each lead's answers in order: turns, or an output that fails the schema. Failures are scripted per idempotency key
 * through {@link #provider()} with the fake-provider kit (5xx, 429 with Retry-After, a client timeout, a hang, a delay,
 * a lost response, {@link #keyRejected()}). LLM APIs honour no idempotency key, so every performed call is a new effect,
 * and a lost response still uses up the answer it was given.
 *
 * <p>Since step 4.6b a lead's scores are scripted the same way, apart from its turns; an unscripted score is
 * {@link #NEUTRAL_SCORE}.
 *
 * <p>A call nobody scripted gets {@link AiService.Turn#NEUTRAL} and is recorded as {@link Source#UNSCRIPTED}, so a test
 * can assert whether, and how, the AI was called. Like the real adapter, it runs only in a tenant scope, as the system
 * actor (the worker): anything else throws.
 */
public final class FakeAiService implements AiService {

    /** The model name every answer reports. */
    public static final String MODEL = "fake-model";

    /** The tokens every answer reports. */
    public static final Usage USAGE = new Usage(100, 20);

    /** Where a call's result came from. */
    public enum Source {
        /** A scripted turn or unusable output. */
        SCRIPTED,
        /** Nothing was scripted: the neutral turn. */
        UNSCRIPTED,
        /** The provider's script failed the call; no answer came back. */
        FAILED
    }

    /** One call as the fake saw it: the request, the tenant it ran in, where its result came from, and the result. */
    public record Call(TurnRequest request, UUID tenantId, Source source, Result result) {}

    private sealed interface Answer {}

    private record Answers(Turn turn) implements Answer {}

    private record FailsSchema(String code) implements Answer {}

    private record Unscripted() implements Answer {}

    /** An unscripted score (step 4.6b): 60, Warm by the template's thresholds, for the reason {@code engaged}. */
    public static final Score NEUTRAL_SCORE = new Score(60, List.of(LeadScores.Reason.ENGAGED));

    /** One score's call as the fake saw it (step 4.6b), as {@link Call} is a turn's. */
    public record ScoreCall(ScoreRequest request, UUID tenantId, Source source, ScoreResult result) {}

    private sealed interface ScoreAnswer {}

    private record Scores(Score score) implements ScoreAnswer {}

    private record ScoreFailsSchema(String code) implements ScoreAnswer {}

    private record ScoreUnscripted() implements ScoreAnswer {}

    private final FakeProvider provider;
    private final Map<UUID, Deque<Answer>> scripts = new ConcurrentHashMap<>();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<UUID, Deque<ScoreAnswer>> scoreScripts = new ConcurrentHashMap<>();
    private final List<ScoreCall> scoreCalls = new CopyOnWriteArrayList<>();

    public FakeAiService(FakeClock clock) {
        this.provider = new FakeProvider(clock, false);
    }

    /** Scripts failures per idempotency key (the action's), and counts calls and effects. */
    public FakeProvider provider() {
        return provider;
    }

    /** The provider refuses Northstar's platform key: permanent, as integration-specs.md section 1 says. */
    public static FakeCall keyRejected() {
        return FakeCall.rejected("provider_key_rejected");
    }

    /** The lead's next calls answer these turns, in order, after any already scripted. */
    public void script(UUID leadId, Turn... turns) {
        for (Turn turn : turns) queue(leadId).add(new Answers(Objects.requireNonNull(turn, "turn")));
    }

    /** The lead's next call answers output that fails the schema, with this code. */
    public void scriptUnusable(UUID leadId, String code) {
        queue(leadId).add(new FailsSchema(code));
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    /** The lead's next scores answer these, in order, after any already scripted (step 4.6b). */
    public void scriptScore(UUID leadId, Score... scores) {
        for (Score score : scores) scoreQueue(leadId).add(new Scores(Objects.requireNonNull(score, "score")));
    }

    /** The lead's next score answers output that fails the schema, with this code. */
    public void scriptScoreUnusable(UUID leadId, String code) {
        scoreQueue(leadId).add(new ScoreFailsSchema(code));
    }

    public List<ScoreCall> scoreCalls() {
        return List.copyOf(scoreCalls);
    }

    public List<ScoreCall> scoreCallsFor(UUID leadId) {
        return scoreCalls.stream()
                .filter(call -> call.request().leadId().equals(leadId))
                .toList();
    }

    /** How many scripted scores the lead has left. */
    public int remainingScores(UUID leadId) {
        Deque<ScoreAnswer> answers = scoreScripts.get(leadId);
        return answers == null ? 0 : answers.size();
    }

    @Override
    public ScoreResult score(ScoreRequest request) {
        Objects.requireNonNull(request, "request");
        TenantContext context = TenantScope.current()
                .orElseThrow(() -> new MissingTenantContextException("An AI score runs in the lead's tenant scope"));
        if (!context.isSystem()) throw new IllegalStateException("An AI score runs as the system actor, in the worker");

        AtomicReference<ScoreAnswer> given = new AtomicReference<>();
        ActionOutcome outcome = provider.call(request.idempotencyKey(), () -> {
            Deque<ScoreAnswer> answers = scoreScripts.get(request.leadId());
            ScoreAnswer next = answers == null ? null : answers.poll();
            given.set(next != null ? next : new ScoreUnscripted());
        });

        Source source;
        ScoreResult result;
        if (outcome instanceof ActionOutcome.Failed failure) {
            source = Source.FAILED;
            result = new Failed(failure);
        } else {
            ScoreAnswer answer = Objects.requireNonNull(given.get(), "a successful call performs its effect");
            source = answer instanceof ScoreUnscripted ? Source.UNSCRIPTED : Source.SCRIPTED;
            result = switch (answer) {
                case Scores(Score score) -> new Scored(score, MODEL, USAGE);
                case ScoreFailsSchema(String code) -> new Unusable(code, MODEL, USAGE);
                case ScoreUnscripted() -> new Scored(NEUTRAL_SCORE, MODEL, USAGE);
            };
        }
        scoreCalls.add(new ScoreCall(request, context.tenantId(), source, result));
        return result;
    }

    private Deque<ScoreAnswer> scoreQueue(UUID leadId) {
        return scoreScripts.computeIfAbsent(
                Objects.requireNonNull(leadId, "leadId"), id -> new ConcurrentLinkedDeque<>());
    }

    public List<Call> callsFor(UUID leadId) {
        return calls.stream()
                .filter(call -> call.request().leadId().equals(leadId))
                .toList();
    }

    /** The calls nobody scripted, answered with the neutral turn. */
    public List<Call> unscriptedCalls() {
        return calls.stream().filter(call -> call.source() == Source.UNSCRIPTED).toList();
    }

    /** How many scripted answers the lead has left. */
    public int remaining(UUID leadId) {
        Deque<Answer> answers = scripts.get(leadId);
        return answers == null ? 0 : answers.size();
    }

    @Override
    public Result turn(TurnRequest request) {
        Objects.requireNonNull(request, "request");
        TenantContext context = TenantScope.current()
                .orElseThrow(() -> new MissingTenantContextException("An AI turn runs in the lead's tenant scope"));
        if (!context.isSystem()) throw new IllegalStateException("An AI turn runs as the system actor, in the worker");

        AtomicReference<Answer> given = new AtomicReference<>();
        ActionOutcome outcome = provider.call(request.idempotencyKey(), () -> {
            Deque<Answer> answers = scripts.get(request.leadId());
            Answer next = answers == null ? null : answers.poll();
            given.set(next != null ? next : new Unscripted());
        });

        Source source;
        Result result;
        if (outcome instanceof ActionOutcome.Failed failure) {
            source = Source.FAILED;
            result = new Failed(failure);
        } else {
            Answer answer = Objects.requireNonNull(given.get(), "a successful call performs its effect");
            source = answer instanceof Unscripted ? Source.UNSCRIPTED : Source.SCRIPTED;
            result = switch (answer) {
                case Answers(Turn turn) -> new Answered(turn, MODEL, USAGE);
                case FailsSchema(String code) -> new Unusable(code, MODEL, USAGE);
                case Unscripted() -> new Answered(Turn.NEUTRAL, MODEL, USAGE);
            };
        }
        calls.add(new Call(request, context.tenantId(), source, result));
        return result;
    }

    private Deque<Answer> queue(UUID leadId) {
        return scripts.computeIfAbsent(Objects.requireNonNull(leadId, "leadId"), id -> new ConcurrentLinkedDeque<>());
    }
}
