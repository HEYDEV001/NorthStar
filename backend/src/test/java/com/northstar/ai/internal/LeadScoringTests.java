package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.ai.AiService;
import com.northstar.fakes.FakeAiService;
import com.northstar.fakes.FakeCall;
import com.northstar.fakes.Gate;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRecipient;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.LeadScores;
import com.northstar.workflow.LeadScores.Band;
import com.northstar.workflow.LeadScores.Reason;
import com.northstar.workflow.LeadScores.Thresholds;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The AI's score (step 4.6b, workflow-spec.md section 11, How step 4.6b scores a lead), against the real database with
 * RLS on, through the engine's own jobs and the action executor, with the fake {@code AiService}: the {@code score}
 * step's {@code score_lead} action calls the model with the reviewed {@code scoring/1} prompt and the lead's data, and
 * uses the answer on the lead (score, band, reasons, a version raised once, P7) with one history row (P1); bands at the
 * thresholds' edges and from the version's own; unusable answers and failures stop the step with the lead in Scored; a
 * lead that left its entry drops the score, one in Needs Human from it keeps it; a take over, an opt-out and a pause
 * neither hold nor drop it; another business never sees it (P9, P10); and logs hold no reason or client text.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class LeadScoringTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Scored's only step is score, with these params; no filter rule. */
    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "scored", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying", "exits": [{"to": "scored", "on": "message.received"}]},
               {"key": "scored", "name": "Scored", "steps": [{"type": "score", "params": %s}]},
               {"key": "junk", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "needs_human"}
             ],
             "filter_rules": []}""";

    private final FakeAiService ai;
    private final ProcessEngineEventHandler engineJob;
    private final ExecuteActionHandler actionJob;
    private final AiScoreRunner runner;
    private final LeadScores scores;
    private final PromptFiles prompts;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    LeadScoringTests(
            @Autowired FakeAiService ai,
            @Autowired ProcessEngineEventHandler engineJob,
            @Autowired ExecuteActionHandler actionJob,
            @Autowired AiScoreRunner runner,
            @Autowired LeadScores scores,
            @Autowired PromptFiles prompts,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.ai = ai;
        this.engineJob = engineJob;
        this.actionJob = actionJob;
        this.runner = runner;
        this.scores = scores;
        this.prompts = prompts;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    // Fixtures

    private record Shop(UUID tenant, UUID version, TestData.Member owner) {}

    private record Lead(UUID id, UUID contact, UUID conversation) {}

    private Shop shop(String params) {
        TestData.Member owner = data.member("admin");
        return new Shop(
                owner.tenantId(),
                data.workflow(owner.tenantId(), CONFIG.formatted(params)).versionId(),
                owner);
    }

    private Shop shop() {
        return shop("{}");
    }

    /**
     * A lead in New with a service, a budget and a client's message in its conversation; the engine then moves it to
     * Scored, whose step creates the score.
     */
    private Lead scoredLead(Shop shop, String clientText) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, null);
        UUID id = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           budget_paise, service, created_at)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid(), 5000000,
                                'Product shoot', now() - interval '1 minute')
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", shop.version())
                .query(UUID.class)
                .single();
        admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, direction, sender_type, provider_message_id, type,
                           body, sent_at, created_at)
                        values (:t, :c, 'in', 'contact', :wamid, 'text', :body, now(), clock_timestamp())""")
                .param("t", shop.tenant())
                .param("c", conversation)
                .param("wamid", "wamid.TEST" + UUID.randomUUID())
                .param("body", clientText)
                .update();
        admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')""")
                .param("t", shop.tenant())
                .param("lead", id)
                .param("key", "message.received:" + UUID.randomUUID())
                .update();
        Lead lead = new Lead(id, contact, conversation);
        settle(shop, lead);
        assertThat(stage(lead)).isEqualTo("scored");
        return lead;
    }

    private Lead scoredLead(Shop shop) {
        return scoredLead(shop, "Test client message");
    }

    /** Processes the lead's events in order, as the engine's jobs would. */
    private void settle(Shop shop, Lead lead) {
        for (int round = 0; round < 20; round++) {
            List<UUID> waiting =
                    admin.sql("""
                            select id from northstar.events
                            where lead_id = :lead and processed_at is null order by received_at, id""").param("lead", lead.id()).query(UUID.class).list();
            if (waiting.isEmpty()) return;
            waiting.forEach(event -> engineJob.run(new ProcessEngineEvent(shop.tenant(), event)));
        }
    }

    /** The lead's one score action. */
    private UUID scoreAction(Lead lead) {
        return admin.sql("select id from northstar.actions where lead_id = :lead and type = 'ai.score'")
                .param("lead", lead.id())
                .query(UUID.class)
                .single();
    }

    /** Runs the score now, as its job would once it is due, then the engine on what it recorded. */
    private void run(Shop shop, Lead lead, UUID action) {
        admin.sql("update northstar.actions set next_attempt_at = now() where id = :id and status = 'pending'")
                .param("id", action)
                .update();
        actionJob.run(new ExecuteAction(shop.tenant(), action));
        settle(shop, lead);
    }

    /** status|attempts|last error code|the result's outcome. */
    private String state(UUID action) {
        return admin.sql("""
                        select status || '|' || attempts || '|' || coalesce(last_error_code, '') || '|'
                               || coalesce(result ->> 'outcome', '')
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    private JsonNode result(UUID action) {
        return JSON.readTree(admin.sql("select result::text from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single());
    }

    private String stage(Lead lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead.id())
                .query(String.class)
                .single();
    }

    /** score|band|reasons, each empty when null. */
    private String scoreOf(Lead lead) {
        return admin.sql("""
                        select coalesce(score::text, '') || '|' || coalesce(band, '') || '|'
                               || coalesce(score_reasons::text, '')
                        from northstar.leads where id = :id""").param("id", lead.id()).query(String.class).single();
    }

    private int version(Lead lead) {
        return admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead.id())
                .query(Integer.class)
                .single();
    }

    /** The lead's history rows, oldest first: score|band|reasons|model|prompt version|stage entry|action. */
    private List<String> history(Lead lead) {
        return admin.sql("""
                        select score || '|' || band || '|' || reasons::text || '|' || model || '|' || prompt_version
                               || '|' || stage_entry_id || '|' || action_id
                        from northstar.lead_score_history where lead_id = :id order by created_at, id""").param("id", lead.id()).query(String.class).list();
    }

    /** The lead's step runs: type|status|reason. */
    private List<String> runs(Lead lead) {
        return admin.sql("""
                        select step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where lead_id = :id order by created_at, id""").param("id", lead.id()).query(String.class).list();
    }

    private UUID entry(Lead lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead.id())
                .query(UUID.class)
                .single();
    }

    private String key(UUID action) {
        return admin.sql("select idempotency_key from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    /** The wait before the next attempt, in whole seconds from the attempt's start. */
    private long wait(UUID action) {
        return admin.sql("""
                        select floor(extract(epoch from next_attempt_at - last_attempt_at))::bigint
                        from northstar.actions where id = :id""").param("id", action).query(Long.class).single();
    }

    private ActionRequest request(UUID action, int attempt) {
        return admin.sql("select tenant_id, idempotency_key, payload::text from northstar.actions where id = :id")
                .param("id", action)
                .query((rs, n) -> new ActionRequest(
                        rs.getObject(1, UUID.class),
                        action,
                        AiScoreHandler.TYPE,
                        rs.getString(2),
                        rs.getString(3),
                        attempt))
                .single();
    }

    private static AiService.Score score(int score, Reason... reasons) {
        return new AiService.Score(score, List.of(reasons));
    }

    /** Runs the score with its model call held open, does the work while it is, then lets the answer come back. */
    private void duringTheCall(Shop shop, Lead lead, UUID action, Runnable work) throws Exception {
        Gate gate = new Gate();
        ai.provider().script(key(action), new FakeCall.Gated(gate, new FakeCall.Succeed(null)));
        CompletableFuture<Void> running = CompletableFuture.runAsync(() -> run(shop, lead, action));
        assertThat(gate.awaitArrival(LIMIT)).isTrue();
        work.run();
        gate.release();
        running.get(LIMIT.toSeconds(), TimeUnit.SECONDS);
    }

    // The score used

    @Test
    void aScoreIsUsedOnTheLeadWithItsBandOneHistoryRowAndAVersionRaisedOnceAndTheStepFinishes() {
        Shop shop = shop();
        Lead lead = scoredLead(shop, "Test client words");
        UUID action = scoreAction(lead);
        UUID entry = entry(lead);
        assertThat(runs(lead)).as("the step waits for its score").containsExactly("score|started|");
        ai.scriptScore(lead.id(), score(82, Reason.CLEAR_NEEDS, Reason.READY_TO_BOOK));
        int before = version(lead);

        run(shop, lead, action);

        assertThat(state(action)).isEqualTo("succeeded|1||scored");
        assertThat(scoreOf(lead)).isEqualTo("82|hot|[\"clear_needs\", \"ready_to_book\"]");
        assertThat(version(lead)).as("P7: one update, one version").isEqualTo(before + 1);
        assertThat(history(lead))
                .containsExactly("82|hot|[\"clear_needs\", \"ready_to_book\"]|" + FakeAiService.MODEL + "|scoring/1|"
                        + entry + "|" + action);
        assertThat(runs(lead)).containsExactly("score|finished|");
        assertThat(stage(lead)).isEqualTo("scored");

        JsonNode result = result(action);
        assertThat(result.get("band").stringValue()).isEqualTo("hot");
        assertThat(result.get("model").stringValue()).isEqualTo(FakeAiService.MODEL);
        assertThat(result.get("prompt_version").stringValue()).isEqualTo("scoring/1");
        assertThat(result.get("input_tokens").longValue()).isEqualTo(100);
        assertThat(result.get("output_tokens").longValue()).isEqualTo(20);
        assertThat(result.toString()).as("never the reasons").doesNotContain("clear_needs", "82");
    }

    @Test
    void theModelIsSentTheReviewedPromptAndOnlyTheLeadsFieldsTheBusinessesNameTodayAndTheConversation() {
        Shop shop = shop();
        Lead lead = scoredLead(shop, "Test client words");
        admin.sql("update northstar.leads set score = 12, band = 'cold', score_reasons = '[\"disengaged\"]'"
                        + " where id = :id")
                .param("id", lead.id())
                .update();

        run(shop, lead, scoreAction(lead));

        AiService.ScoreRequest request = ai.scoreCallsFor(lead.id()).getFirst().request();
        assertThat(request.promptVersion()).isEqualTo("scoring/1");
        assertThat(request.instructions()).isEqualTo(prompts.scoring().text());
        assertThat(request.data().leadFields()).containsOnlyKeys("service", "budget");
        assertThat(request.data().messages()).singleElement().satisfies(message -> {
            assertThat(message.text()).isEqualTo("Test client words");
            assertThat(message.author()).isEqualTo(AiService.Author.CLIENT);
        });
        String document = ScoreDocument.write(request.data());
        assertThat(JSON.readTree(document).propertyNames())
                .containsExactly("today", "business", "known_fields", "conversation");
        assertThat(document)
                .as("never an earlier score, band or reason, the source, or the contact")
                .doesNotContain(
                        "disengaged", "cold", "direct", "\"12\"", lead.contact().toString());
        assertThat(ai.scoreCallsFor(lead.id()).getFirst().source())
                .as("unscripted: the neutral score")
                .isEqualTo(FakeAiService.Source.UNSCRIPTED);
        assertThat(scoreOf(lead)).isEqualTo("60|warm|[\"engaged\"]");
    }

    // Bands

    @Test
    void bandsAreHotAtOrAboveHotWarmAtOrAboveWarmElseColdWith75And50ByDefault() {
        assertThat(List.of(100, 75, 74, 50, 49, 0).stream()
                        .map(Thresholds.DEFAULT::band)
                        .toList())
                .containsExactly(Band.HOT, Band.HOT, Band.WARM, Band.WARM, Band.COLD, Band.COLD);
        Thresholds own = new Thresholds(90, 40);
        assertThat(List.of(90, 89, 40, 39).stream().map(own::band).toList())
                .containsExactly(Band.HOT, Band.WARM, Band.WARM, Band.COLD);
        assertThatThrownBy(() -> new Thresholds(50, 50)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Thresholds.DEFAULT.band(101)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theBandComesFromTheStepsOwnThresholdsInTheLeadsVersion() {
        Shop own = shop("{\"band_thresholds\": {\"hot\": 90, \"warm\": 40}}");
        Lead warm = scoredLead(own);
        ai.scriptScore(warm.id(), score(89, Reason.ENGAGED));
        run(own, warm, scoreAction(warm));
        assertThat(scoreOf(warm)).isEqualTo("89|warm|[\"engaged\"]");

        Shop byDefault = shop();
        Lead hot = scoredLead(byDefault);
        ai.scriptScore(hot.id(), score(75, Reason.READY_TO_BOOK));
        run(byDefault, hot, scoreAction(hot));
        assertThat(scoreOf(hot)).as("at the default hot 75").isEqualTo("75|hot|[\"ready_to_book\"]");

        Lead cold = scoredLead(own);
        ai.scriptScore(cold.id(), score(39, Reason.JUST_BROWSING, Reason.VAGUE_NEEDS));
        run(own, cold, scoreAction(cold));
        assertThat(scoreOf(cold)).isEqualTo("39|cold|[\"just_browsing\", \"vague_needs\"]");
    }

    // Unusable answers and failures

    @Test
    void anUnusableAnswerIsTriedOnceMoreThenTheStepStopsAndTheLeadStaysInScored() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        ai.scriptScoreUnusable(lead.id(), "score_invalid");
        ai.scriptScoreUnusable(lead.id(), "reason_unknown");

        run(shop, lead, action);
        assertThat(state(action)).isEqualTo("pending|1|score_invalid|");
        run(shop, lead, action);

        assertThat(state(action)).isEqualTo("failed|2|reason_unknown|");
        assertThat(runs(lead)).containsExactly("score|stopped|action_failed");
        assertThat(stage(lead))
                .as("no hand-over: the needs-attention list offers Retry and Skip")
                .isEqualTo("scored");
        assertThat(scoreOf(lead)).isEqualTo("||");
        assertThat(history(lead)).isEmpty();
    }

    @Test
    void aProviderFailureIsTriedThreeTimesWaitingTenThenSixtySecondsThenTheStepStops() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        ActionOutcome.Failed unavailable = (ActionOutcome.Failed) ActionOutcome.retryable("http_503");
        ai.provider()
                .script(
                        key(action),
                        new FakeCall.Fail(unavailable),
                        new FakeCall.Fail((ActionOutcome.Failed) ActionOutcome.retryable("timeout")),
                        new FakeCall.Fail(unavailable));

        run(shop, lead, action);
        assertThat(wait(action)).isEqualTo(10);
        run(shop, lead, action);
        assertThat(wait(action)).isEqualTo(60);
        run(shop, lead, action);

        assertThat(state(action)).isEqualTo("failed|3|http_503|");
        assertThat(runs(lead)).containsExactly("score|stopped|action_failed");
        assertThat(stage(lead)).isEqualTo("scored");
    }

    @Test
    void a429IsTriedAgainAfterItsRetryAfter() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        ai.provider().script(key(action), new FakeCall.Fail((ActionOutcome.Failed)
                ActionOutcome.retryableAfter("rate_limited", Duration.ofSeconds(30))));
        ai.scriptScore(lead.id(), score(55, Reason.ENGAGED));

        run(shop, lead, action);
        assertThat(wait(action)).isEqualTo(30);
        run(shop, lead, action);

        assertThat(state(action)).isEqualTo("succeeded|2||scored");
        assertThat(scoreOf(lead)).isEqualTo("55|warm|[\"engaged\"]");
    }

    @Test
    void noProviderStopsTheStepAtOnceAsAiNotConfiguredAndHandsNothingOver() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        // The none adapter's answer (step 4.4b), as the app gives it with no provider configured.
        AiService.ScoreResult none = new NoAiService().score(null);
        ai.provider().script(key(action), new FakeCall.Fail(((AiService.Failed) none).failure()));

        run(shop, lead, action);

        assertThat(state(action)).isEqualTo("failed|1|" + NoAiService.NOT_CONFIGURED + "|");
        assertThat(runs(lead)).containsExactly("score|stopped|action_failed");
        assertThat(stage(lead)).isEqualTo("scored");
        assertThat(admin.sql("""
                        select count(*) from northstar.events where lead_id = :id and type = 'ai.escalation'""").param("id", lead.id()).query(Long.class).single())
                .isZero();
    }

    // The lead during the call

    @Test
    void aLeadThatLeftItsStageEntryDuringTheCallDropsTheScore() throws Exception {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        ai.scriptScore(lead.id(), score(90, Reason.CLEAR_NEEDS));

        duringTheCall(
                shop, lead, action, () -> admin.sql("""
                        update northstar.leads set stage = 'qualifying', stage_entry_id = gen_random_uuid(),
                          version = version + 1 where id = :id""").param("id", lead.id()).update());

        assertThat(state(action)).isEqualTo("succeeded|1||" + LeadScores.STALE_ENTRY);
        assertThat(result(action).get("model").stringValue())
                .as("the call is still recorded")
                .isNotBlank();
        assertThat(scoreOf(lead)).isEqualTo("||");
        assertThat(history(lead)).isEmpty();
    }

    @Test
    void aLeadThatWentToNeedsHumanFromItsStageEntryDuringTheCallIsStillScored() throws Exception {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        UUID entry = entry(lead);
        ai.scriptScore(lead.id(), score(64, Reason.COMPARING_PROVIDERS));

        duringTheCall(
                shop, lead, action, () -> admin.sql("""
                        update northstar.leads
                        set stage = 'needs_human', previous_stage = 'scored', previous_stage_entry_id = stage_entry_id,
                            stage_entry_id = gen_random_uuid(), version = version + 1
                        where id = :id""").param("id", lead.id()).update());

        assertThat(state(action)).isEqualTo("succeeded|1||scored");
        assertThat(scoreOf(lead)).isEqualTo("64|warm|[\"comparing_providers\"]");
        assertThat(history(lead)).singleElement().asString().contains("|" + entry + "|");
        assertThat(stage(lead)).isEqualTo("needs_human");
    }

    @Test
    void P7_aMembersChangeDuringTheCallIsKeptAndTheScoreRaisesTheVersionOnceMore() throws Exception {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        int before = version(lead);
        ai.scriptScore(lead.id(), score(80, Reason.CLEAR_NEEDS));

        duringTheCall(
                shop,
                lead,
                action,
                () -> admin.sql("update northstar.leads set location = 'Test studio', version = version + 1"
                                + " where id = :id")
                        .param("id", lead.id())
                        .update());

        assertThat(scoreOf(lead)).isEqualTo("80|hot|[\"clear_needs\"]");
        assertThat(version(lead)).isEqualTo(before + 2);
        assertThat(admin.sql("select location from northstar.leads where id = :id")
                        .param("id", lead.id())
                        .query(String.class)
                        .single())
                .isEqualTo("Test studio");
    }

    @Test
    void aTakeOverAnOptOutAndABusinessPauseNeitherHoldNorDropTheScore() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        admin.sql("""
                        update northstar.conversations
                        set automation_paused = true, taken_over_by_membership_id = :m, taken_over_at = now()
                        where id = :id""")
                .param("m", shop.owner().membershipId())
                .param("id", lead.conversation())
                .update();
        admin.sql("""
                        update northstar.contacts set consent_state = 'opted_out', opt_out_at = now(),
                          last_opt_out_at = now() where id = :id""").param("id", lead.contact()).update();
        admin.sql("""
                        update northstar.tenants
                        set automation_paused_at = now(), automation_paused_by_membership_id = :m where id = :t""")
                .param("m", shop.owner().membershipId())
                .param("t", shop.tenant())
                .update();
        ai.scriptScore(lead.id(), score(70, Reason.ENGAGED));

        run(shop, lead, action);

        assertThat(state(action)).as("it reaches no client").isEqualTo("succeeded|1||scored");
        assertThat(scoreOf(lead)).isEqualTo("70|warm|[\"engaged\"]");
    }

    // P1

    @Test
    void P1_aScoreRunAgainAfterItWasUsedCallsAndWritesNothingMore() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        ai.scriptScore(lead.id(), score(81, Reason.CLEAR_NEEDS), score(20, Reason.DISENGAGED));

        // A crash after the last transaction committed, before the executor recorded the success.
        ActionOutcome first = SystemScope.call(
                shop.tenant(),
                () -> runner.execute(
                        request(action, 1),
                        LeadScores.Order.parse(request(action, 1).payloadJson())));
        assertThat(first).isInstanceOf(ActionOutcome.Succeeded.class);
        int after = version(lead);
        run(shop, lead, action);

        assertThat(state(action)).isEqualTo("succeeded|1||" + LeadScores.ALREADY_SCORED);
        assertThat(ai.scoreCallsFor(lead.id())).as("no second model call").hasSize(1);
        assertThat(scoreOf(lead)).isEqualTo("81|hot|[\"clear_needs\"]");
        assertThat(version(lead)).isEqualTo(after);
        assertThat(history(lead)).hasSize(1);
    }

    @Test
    void P1_aScoreLostAfterTheModelCallIsAskedForAgainAndUsedOnce() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        ai.provider().script(key(action), new FakeCall.PerformedButLost());
        ai.scriptScore(lead.id(), score(10, Reason.NOT_A_REAL_ENQUIRY), score(77, Reason.READY_TO_BOOK));

        run(shop, lead, action);
        assertThat(state(action)).startsWith("pending|1|");
        run(shop, lead, action);

        assertThat(state(action)).isEqualTo("succeeded|2||scored");
        assertThat(scoreOf(lead)).isEqualTo("77|hot|[\"ready_to_book\"]");
        assertThat(history(lead)).hasSize(1);
    }

    // Isolation

    @Test
    void P9_anotherBusinessNeverReadsNorScoresALead() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        UUID entry = entry(lead);
        Shop other = shop();
        LeadScores.Order order = new LeadScores.Order(lead.id(), entry, Thresholds.DEFAULT);

        LeadScores.Outcome outcome = SystemScope.call(
                other.tenant(),
                () -> transactions.execute(status -> scores.save(new LeadScores.Score(
                        order, action, 99, List.of(Reason.CLEAR_NEEDS), "fake-model", "scoring/1"))));
        assertThat(outcome).isEqualTo(new LeadScores.Skipped(LeadScores.NOT_FOUND));
        Optional<String> checked = SystemScope.call(
                other.tenant(), () -> transactions.execute(status -> scores.check(lead.id(), entry, action)));
        assertThat(checked).contains(LeadScores.NOT_FOUND);
        assertThat(scoreOf(lead)).isEqualTo("||");
        assertThat(history(lead)).isEmpty();
    }

    @Test
    void P10_withNoTenantContextOrAsAMemberNothingIsScored() {
        Shop shop = shop();
        Lead lead = scoredLead(shop);
        UUID action = scoreAction(lead);
        UUID entry = entry(lead);

        assertThatThrownBy(() -> transactions.execute(status -> scores.check(lead.id(), entry, action)))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> TenantScope.call(
                        new TenantContext(shop.tenant(), shop.owner().userId(), Role.ADMIN),
                        () -> transactions.execute(status -> scores.check(lead.id(), entry, action))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(scoreOf(lead)).isEqualTo("||");
    }

    // Logs and the handler

    @Test
    void logsHoldNoReasonNorClientText(CapturedOutput output) {
        Shop shop = shop();
        Lead lead = scoredLead(shop, "Test secret client words");
        ai.scriptScore(lead.id(), score(83, Reason.SUSPICIOUS_CONTENT, Reason.COMPARING_PROVIDERS));

        run(shop, lead, scoreAction(lead));

        assertThat(output.getOut())
                .contains("ai.score_applied", "band=hot")
                .doesNotContain("Test secret", "suspicious_content", "comparing_providers");
    }

    @Test
    void theHandlerMessagesNobodyIsNotHeldByAPauseAndRetriesAsATurn() {
        AiScoreHandler handler = new AiScoreHandler(null);
        assertThat(handler.type()).isEqualTo("ai.score");
        assertThat(handler.recipient()).isEqualTo(ActionRecipient.NONE);
        assertThat(handler.automated("{}")).isFalse();
        assertThat(handler.retryPolicy()).isEqualTo(AiTurnHandler.RETRY_POLICY);
        assertThat(handler.retryPolicy().maxAttempts()).isEqualTo(3);
        assertThat(handler.timeout()).isLessThan(Duration.ofMinutes(5));
    }
}
