package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.MoveReason;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The {@code score} step's filter rules (step 4.6a, W9; workflow-spec.md sections 5 and 7) through the engine's event
 * processor, with the app's own executors, against Postgres with RLS on: the first true rule in list order sends the
 * lead to Junk with its rule (the system as actor, the step finished first, the band {@code junk}); a lead that passes
 * every rule, or whose field is missing, stays and its step finishes; an unknown rule makes the step wait; a step its
 * step conditions skip runs no rule; and once a member has moved a lead out of Junk no rule runs on it again, while the
 * engine's own move out of Junk does not count. Processing an event twice changes nothing (P1). Since step 4.6b a lead
 * that passes starts the step's score: one {@code score_lead} action ({@code ai.score}, no recipient, no review) with
 * the step's band thresholds, or hot 75 and warm 50, which the step waits for; a junked lead gets none.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ScoreStepTests {

    /** Two filter rules, in this order; Scored's only step is score. */
    private static final String RULES = """
            [{"id": "too_small", "if": {"lt": ["budget", 1500000]}, "then": "junk", "reason": "Test small budget"},
             {"id": "no_weddings", "if": {"eq": ["service", "wedding"]}, "then": "junk", "reason": "Test weddings"}]""";

    private final ProcessEngineEventHandler job;
    private final LeadMoves moves;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    ScoreStepTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired LeadMoves moves,
            @Autowired TransactionTemplate transactions,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.moves = moves;
        this.transactions = transactions;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void theConfigsPassTheirFormats() {
        for (String config : List.of(config(RULES, ""), config(UNKNOWN_FIRST, ""), config(RULES, SKIP_WITH_BUDGET))) {
            assertThat(ConfigValidator.validate(ConfigJson.stored(config), "shoot_production"))
                    .isEmpty();
        }
    }

    @Test
    void W9_theFirstTrueRuleInListOrderSendsTheLeadToJunkWithItsRuleAndTheBandJunk() {
        Shop shop = shop(config(RULES, ""));
        UUID lead = lead(shop, 500_000L, "Wedding");
        UUID message = event(shop, lead);

        process(shop, message);
        process(shop, message);

        assertThat(state(lead)).isEqualTo("junk|too_small|junk|closed");
        assertThat(stageChanges(lead))
                .as("the engine's move, as the system, after the step finished")
                .containsExactly("exit|contact|new>scored|", "filter_rule|system|scored>junk|too_small");
        assertThat(runs(lead)).containsExactly("score|finished|");
        assertThat(scoreActions(lead)).as("a junked lead is not scored").isEmpty();
        assertThat(admin.sql("""
                        select count(*) from northstar.timeline_events
                        where lead_id = :id and data::text like '%Test small budget%'""").param("id", lead).query(Long.class).single())
                .as("the reason is the business's text, kept only in the version")
                .isZero();
    }

    @Test
    void W9_aLaterRuleWinsWhenTheEarlierOnesAreFalse() {
        Shop shop = shop(config(RULES, ""));
        UUID lead = lead(shop, 5_000_000L, " WEDDING ");

        process(shop, event(shop, lead));

        assertThat(state(lead)).isEqualTo("junk|no_weddings|junk|closed");
    }

    @Test
    void W9_aLeadThatPassesEveryRuleOrMissesTheFieldStaysAndItsScoreStarts() {
        Shop shop = shop(config(RULES, ""));
        UUID passes = lead(shop, 5_000_000L, "Product shoot");
        UUID noBudget = lead(shop, null, "Product shoot");

        process(shop, event(shop, passes));
        process(shop, event(shop, noBudget));

        assertThat(state(passes)).isEqualTo("scored|||open");
        assertThat(state(noBudget)).as("a missing field is false, never junk").isEqualTo("scored|||open");
        assertThat(runs(passes)).as("waiting for its score").containsExactly("score|started|");
        assertThat(runs(noBudget)).containsExactly("score|started|");
        assertThat(scoreActions(passes)).containsExactly("ai.score|score_lead|none|pending|75|50");
        assertThat(scoreActions(noBudget)).containsExactly("ai.score|score_lead|none|pending|75|50");
    }

    @Test
    void theScoreCarriesTheStepsOwnBandThresholdsAndIsCreatedOnce() {
        Shop shop = shop(config("[]", "")
                .replace(
                        "{\"type\": \"score\"}",
                        "{\"type\": \"score\", \"params\": {\"band_thresholds\": {\"hot\": 90, \"warm\": 40}}}"));
        UUID lead = lead(shop, 100L, "Wedding");
        UUID message = event(shop, lead);

        process(shop, message);
        process(shop, message);

        assertThat(scoreActions(lead)).containsExactly("ai.score|score_lead|none|pending|90|40");
        assertThat(admin.sql("select payload::text from northstar.actions where lead_id = :id")
                        .param("id", lead)
                        .query(String.class)
                        .single())
                .as("IDs and the thresholds only")
                .doesNotContain("Wedding", "budget", "service");
    }

    @Test
    void W9_aVersionWithNoRulesStartsTheScore() {
        Shop shop = shop(config("[]", ""));
        UUID lead = lead(shop, 100L, "Wedding");

        process(shop, event(shop, lead));

        assertThat(state(lead)).isEqualTo("scored|||open");
        assertThat(runs(lead)).containsExactly("score|started|");
        assertThat(scoreActions(lead)).hasSize(1);
    }

    @Test
    void aRuleTheEngineCannotDecideMakesTheStepWaitAndALaterTrueRuleNeverWinsPastIt() {
        Shop shop = shop(config(UNKNOWN_FIRST, ""));
        UUID lead = lead(shop, 500_000L, "Wedding");

        process(shop, event(shop, lead));
        process(shop, event(shop, lead));

        assertThat(state(lead)).as("amount_due is unknown until Phase 5").isEqualTo("scored|||open");
        assertThat(runs(lead)).as("waiting: the step has not started").isEmpty();
    }

    @Test
    void aScoreStepItsStepConditionsSkipRunsNoFilterRule() {
        Shop shop = shop(config(RULES, SKIP_WITH_BUDGET));
        UUID lead = lead(shop, 500_000L, "Wedding");

        process(shop, event(shop, lead));

        assertThat(state(lead)).isEqualTo("scored|||open");
        assertThat(runs(lead)).containsExactly("score|skipped|condition_false");
    }

    @Test
    void W9_aLeadAMemberRestoredFromJunkIsNeverFilteredAgain() {
        Shop shop = shop(config(RULES, ""));
        UUID lead = lead(shop, 500_000L, "Wedding");
        process(shop, event(shop, lead));
        assertThat(state(lead)).isEqualTo("junk|too_small|junk|closed");

        int version = version(lead);
        TenantScope.call(
                new TenantContext(shop.tenant(), shop.owner().userId(), Role.ADMIN),
                () -> transactions.execute(
                        status -> moves.move(lead, "qualifying", version, MoveReason.RESTORED, false)));
        process(shop, latestEvent(lead));
        assertThat(state(lead)).as("leaving Junk clears the rule and the band").isEqualTo("qualifying|||open");

        process(shop, event(shop, lead));

        assertThat(state(lead)).isEqualTo("scored|||open");
        assertThat(stageChanges(lead))
                .containsExactly(
                        "exit|contact|new>scored|",
                        "filter_rule|system|scored>junk|too_small",
                        "restore|staff|junk>qualifying|",
                        "exit|contact|qualifying>scored|");
        assertThat(runs(lead))
                .as("scored once per entry into Scored")
                .containsExactly("score|finished|", "score|started|");
        assertThat(scoreActions(lead)).hasSize(1);
    }

    @Test
    void W9_anAdminsForcedMoveOutOfJunkCountsAsARestoreButTheEnginesOwnExitDoesNot() {
        Shop shop = shop(config(RULES, ""));
        UUID forced = lead(shop, 500_000L, "Wedding");
        process(shop, event(shop, forced));
        int version = version(forced);
        TenantScope.call(
                new TenantContext(shop.tenant(), shop.owner().userId(), Role.ADMIN),
                () -> transactions.execute(
                        status -> moves.move(forced, "scored", version, MoveReason.DATA_CORRECTION, true)));
        process(shop, latestEvent(forced));
        assertThat(state(forced))
                .as("forced into Scored: its score step runs no rule")
                .isEqualTo("scored|||open");

        // Junk's own exit (a client's message) moves the lead to Qualifying: the engine's move, not a member's.
        UUID again = lead(shop, 500_000L, "Wedding");
        process(shop, event(shop, again));
        process(shop, event(shop, again));
        assertThat(stageOf(again)).isEqualTo("qualifying");
        process(shop, event(shop, again));
        assertThat(state(again)).as("filtered again").isEqualTo("junk|too_small|junk|closed");
    }

    // The configs

    /** A format v2 rule on amount_due (unknown until Phase 5), then the too-small rule. */
    private static final String UNKNOWN_FIRST = """
            [{"id": "owes", "if": {"gt": ["amount_due", 0]}, "then": "junk", "reason": "Test owes"},
             {"id": "too_small", "if": {"lt": ["budget", 1500000]}, "then": "junk", "reason": "Test small budget"}]""";

    /** A step condition skipping score for a lead with a budget. */
    private static final String SKIP_WITH_BUDGET =
            ", \"step_conditions\": [{\"step\": \"score\", \"skip_if\": {\"exists\": [\"budget\"]}}]";

    private static String config(String rules, String more) {
        return """
                {"schema_version": 2, "template": "shoot_production",
                 "stages": [
                   {"key": "new", "name": "New", "exits": [{"to": "scored", "on": "message.received"}]},
                   {"key": "qualifying", "name": "Qualifying", "exits": [{"to": "scored", "on": "message.received"}]},
                   {"key": "scored", "name": "Scored", "steps": [{"type": "score"}]},
                   {"key": "junk", "exits": [{"to": "qualifying", "on": "message.received"}]},
                   {"key": "needs_human"}
                 ],
                 "filter_rules": %s%s}""".formatted(rules, more);
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member owner, UUID version) {}

    private Shop shop(String config) {
        TestData.Member owner = data.member("admin");
        return new Shop(
                owner.tenantId(), owner, data.workflow(owner.tenantId(), config).versionId());
    }

    /** A lead in New with a conversation, a budget (paise, or none) and a service, in a stage entry. */
    private UUID lead(Shop shop, Long budget, String service) {
        UUID contact = data.contact(shop.tenant());
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           budget_paise, service)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid(), :budget,
                                :service)
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", data.conversation(shop.tenant(), contact, null))
                .param("version", shop.version())
                .param("budget", budget)
                .param("service", service)
                .query(UUID.class)
                .single();
    }

    private UUID event(Shop shop, UUID lead) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private UUID latestEvent(UUID lead) {
        return admin.sql(
                        "select id from northstar.events where lead_id = :id order by received_at desc, id desc limit 1")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private void process(Shop shop, UUID event) {
        job.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    /** stage|junk_rule_id|band|open or closed. */
    private String state(UUID lead) {
        return admin.sql("""
                        select stage || '|' || coalesce(junk_rule_id, '') || '|' || coalesce(band, '') || '|'
                               || case when closed_at is null then 'open' else 'closed' end
                        from northstar.leads where id = :id""").param("id", lead).query(String.class).single();
    }

    private String stageOf(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    private int version(UUID lead) {
        return admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead)
                .query(Integer.class)
                .single();
    }

    /** The lead's stage changes after its creation, oldest first: kind|actor|from>to|rule_id. */
    private List<String> stageChanges(UUID lead) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || coalesce(data->>'from', '') || '>' || (data->>'to')
                               || '|' || coalesce(data->>'rule_id', '')
                        from northstar.timeline_events
                        where lead_id = :id and type = 'stage_changed'
                        order by occurred_at, id""").param("id", lead).query(String.class).list();
    }

    /** The lead's score actions: type|step action|recipient|status|hot|warm. */
    private List<String> scoreActions(UUID lead) {
        return admin.sql("""
                        select type || '|' || step_action || '|' || coalesce(recipient_contact_id::text, 'none') || '|' || status
                               || '|' || (payload->>'hot') || '|' || (payload->>'warm')
                        from northstar.actions where lead_id = :id and type = 'ai.score'
                        order by created_at, id""").param("id", lead).query(String.class).list();
    }

    /** The lead's step runs, oldest first: type|status|reason. */
    private List<String> runs(UUID lead) {
        return admin.sql("""
                        select step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where lead_id = :id order by created_at, id""").param("id", lead).query(String.class).list();
    }
}
