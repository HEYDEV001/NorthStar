package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.workflow.EngineMoves;
import com.northstar.workflow.EngineMoves.Actor;
import com.northstar.workflow.EngineMoves.Result;
import com.northstar.workflow.EngineMoves.Trigger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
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

/**
 * The engine's exits with conditions (step 3.4b, workflow-spec.md sections 6 and 7) as the system actor, against
 * Postgres with RLS on: the first exit whose if is true wins, on the lead's own fields, its requirements, whether its
 * contact is a repeat customer (computed from leads) and whether they opted out; revision 1's all_required_fields; a
 * condition evaluated again on the lead as read again (P7); and each lead's conditions from its own version (W36).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class EngineExitConditionTests {

    /**
     * Exits with conditions that format v1 accepts. Scored has three exits on staff.action (the last with no if);
     * Quoted's only exit on button.clicked has one; New's exits read the contact; Negotiating's a requirement.
     */
    static final String CONFIG = """
            {"schema_version": 1, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New",
                "exits": [{"to": "scored", "on": "message.received", "if": {"eq": ["is_repeat_customer", true]}},
                          {"to": "qualifying", "on": "message.received", "if": {"eq": ["opt_out", false]}}]},
               {"key": "qualifying", "name": "Qualifying"},
               {"key": "scored", "name": "Scored", "step": "score",
                "exits": [{"to": "quoted", "on": "staff.action",
                           "if": {"all": [{"gte": ["budget", 5000000]}, {"in": ["band", ["hot", "warm"]]}]}},
                          {"to": "negotiating", "on": "staff.action", "if": {"contains": ["service", "wedding"]}},
                          {"to": "needs_human", "on": "staff.action"}]},
               {"key": "quoted", "name": "Quoted",
                "exits": [{"to": "payment_pending", "on": "button.clicked", "if": {"gte": ["budget", 5000000]}}]},
               {"key": "negotiating",
                "exits": [{"to": "quoted", "on": "staff.action",
                           "if": {"all": [{"contains": ["requirements.deliverables", "REEL"]},
                                          {"lt": ["date", "2027-01-01"]}, {"gte": ["time", "09:00"]}]}}]},
               {"key": "payment_pending", "name": "Payment pending"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    private final EngineMoves engine;
    private final TransactionTemplate transactions;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    EngineExitConditionTests(
            @Autowired EngineMoves engine,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.transactions = new TransactionTemplate(transactionManager);
        this.postgres = postgres;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    private record Shop(UUID tenant, UUID workflow, UUID version) {}

    private Shop shop(String config) {
        UUID tenant = data.member("admin").tenantId();
        TestData.Published published = data.workflow(tenant, config);
        return new Shop(tenant, published.workflowId(), published.versionId());
    }

    @Test
    void theConfigIsOneFormatV1Accepts() {
        assertThat(ConfigValidator.validate(ConfigJson.stored(CONFIG), "shoot_production"))
                .isEmpty();
    }

    @Test
    void theFirstExitWhoseConditionIsTrueWinsOnTheLeadsOwnFields(CapturedOutput output) {
        Shop shop = shop(CONFIG);
        UUID hot = scored(shop, "budget_paise = 6000000, band = 'hot'");
        UUID wedding = scored(shop, "budget_paise = 6000000, band = 'cold', service = '  Pre-WEDDING shoot '");
        UUID bare = scored(shop, "version = version");

        assertThat(asSystem(shop, () -> engine.followExit(hot, staffAction()))).isEqualTo(Result.MOVED);
        assertThat(stage(hot)).isEqualTo("quoted");
        assertThat(asSystem(shop, () -> engine.followExit(wedding, staffAction())))
                .isEqualTo(Result.MOVED);
        assertThat(stage(wedding))
                .as("the first exit is false (a cold band); the second's text ignores case and spaces")
                .isEqualTo("negotiating");
        assertThat(asSystem(shop, () -> engine.followExit(bare, staffAction())))
                .as("nothing captured: both conditions are false, and the exit with no if is taken")
                .isEqualTo(Result.MOVED);
        assertThat(stage(bare)).isEqualTo("needs_human");

        UUID cheap = lead(shop, "quoted", "budget_paise = 100000");
        assertThat(asSystem(shop, () -> engine.followExit(cheap, new Trigger("button.clicked", null, Actor.CONTACT))))
                .isEqualTo(Result.CONDITION_FALSE);
        assertThat(stage(cheap)).isEqualTo("quoted");
        assertThat(output.getAll())
                .contains("lead.exit_not_taken lead_id=" + cheap + " event=button.clicked reason=condition_false");
    }

    @Test
    void requirementsDatesAndTimesAreReadFromTheLead() {
        Shop shop = shop(CONFIG);
        UUID ready = lead(
                shop,
                "negotiating",
                "requirements = '{\"deliverables\": [\"reel\", \"photos\"]}', event_date = '2026-12-14',"
                        + " event_time = '10:30'");
        UUID late = lead(
                shop,
                "negotiating",
                "requirements = '{\"deliverables\": [\"reel\"]}', event_date = '2027-03-01', event_time = '10:30'");
        UUID asText = lead(
                shop,
                "negotiating",
                "requirements = '{\"deliverables\": \"reel\"}', event_date = '2026-12-14', event_time = '10:30'");

        assertThat(asSystem(shop, () -> engine.followExit(ready, staffAction())))
                .isEqualTo(Result.MOVED);
        assertThat(asSystem(shop, () -> engine.followExit(late, staffAction()))).isEqualTo(Result.CONDITION_FALSE);
        assertThat(asSystem(shop, () -> engine.followExit(asText, staffAction())))
                .as("a text requirement holding the word: contains is a substring, so this one is met")
                .isEqualTo(Result.MOVED);
        assertThat(stage(ready)).isEqualTo("quoted");
        assertThat(stage(late)).isEqualTo("negotiating");
    }

    @Test
    void aRepeatCustomerIsComputedFromTheContactsOtherLeadsAndOptOutFromTheirConsent() {
        Shop shop = shop(CONFIG);
        UUID returning = data.contact(shop.tenant());
        leadOf(shop, returning, "completed", null);
        UUID repeat = leadOf(shop, returning, "new", null);
        UUID lostBefore = data.contact(shop.tenant());
        leadOf(shop, lostBefore, "lost", null);
        UUID notRepeat = leadOf(shop, lostBefore, "new", null);
        UUID deletedBefore = data.contact(shop.tenant());
        leadOf(shop, deletedBefore, "completed", "now()");
        UUID afterDeleted = leadOf(shop, deletedBefore, "new", null);
        UUID optedOut = data.contact(shop.tenant());
        admin.sql("""
                        update northstar.contacts
                        set consent_state = 'opted_out', opt_out_at = now(), last_opt_out_at = now()
                        where id = :id""").param("id", optedOut).update();
        UUID stopped = leadOf(shop, optedOut, "new", null);

        assertThat(asSystem(shop, () -> engine.followExit(repeat, message()))).isEqualTo(Result.MOVED);
        assertThat(stage(repeat)).as("another lead of the contact is Completed").isEqualTo("scored");
        assertThat(asSystem(shop, () -> engine.followExit(notRepeat, message())))
                .isEqualTo(Result.MOVED);
        assertThat(stage(notRepeat))
                .as("a Lost lead is not a completed job; not opted out")
                .isEqualTo("qualifying");
        assertThat(asSystem(shop, () -> engine.followExit(afterDeleted, message())))
                .isEqualTo(Result.MOVED);
        assertThat(stage(afterDeleted)).as("a deleted lead does not count").isEqualTo("qualifying");
        assertThat(asSystem(shop, () -> engine.followExit(stopped, message())))
                .as("opted out and no Completed lead: neither exit is met")
                .isEqualTo(Result.CONDITION_FALSE);
        assertThat(stage(stopped)).isEqualTo("new");
    }

    @Test
    void qualifyingMovesToScoredOnRevisionOneOnceEveryRequiredFieldIsCaptured() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID partial = lead(shop, "qualifying", "service = 'Car shoot', event_date = '2026-12-14', budget_paise = 1");
        UUID blank = lead(
                shop,
                "qualifying",
                "service = '   ', event_date = '2026-12-14', event_time = '10:00', location = 'Pune',"
                        + " budget_paise = 2000000");
        UUID complete = lead(
                shop,
                "qualifying",
                "service = 'Car shoot', event_date = '2026-12-14', event_time = '10:00', location = 'Pune',"
                        + " budget_paise = 2000000");

        assertThat(asSystem(shop, () -> engine.followExit(partial, extracted())))
                .isEqualTo(Result.CONDITION_FALSE);
        assertThat(asSystem(shop, () -> engine.followExit(blank, extracted())))
                .as("a blank text is not captured")
                .isEqualTo(Result.CONDITION_FALSE);
        assertThat(asSystem(shop, () -> engine.followExit(complete, extracted())))
                .isEqualTo(Result.MOVED);
        assertThat(stage(complete)).isEqualTo("scored");
        assertThat(stage(partial)).isEqualTo("qualifying");
    }

    @Test
    void P7_aConditionIsEvaluatedAgainOnTheLeadAsReadAgain(CapturedOutput output) throws Exception {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "quoted", "budget_paise = 6000000");

        // The engine reads the lead with a budget that meets the exit's condition; another writer lowers it (and the
        // version) before the engine's update: the update finds the lead changed, reads it again and evaluates again.
        Result result = whileAnotherWriterHolds(
                lead,
                "update northstar.leads set budget_paise = 100000, version = version + 1 where id = ?",
                () -> asSystem(
                        shop, () -> engine.followExit(lead, new Trigger("button.clicked", null, Actor.CONTACT))));

        assertThat(result).isEqualTo(Result.CONDITION_FALSE);
        assertThat(stage(lead)).isEqualTo("quoted");
        assertThat(output.getAll()).contains("lead.move_retried lead_id=" + lead + " attempt=1");
    }

    @Test
    void W36_aLeadsConditionsComeFromItsOwnVersion() {
        Shop shop = shop(CONFIG);
        UUID onV1 = lead(shop, "quoted", "budget_paise = 6000000");
        UUID version2 = data.publish(
                shop.tenant(),
                shop.workflow(),
                2,
                CONFIG.replace(
                        "{\"to\": \"payment_pending\", \"on\": \"button.clicked\", \"if\": {\"gte\": [\"budget\","
                                + " 5000000]}}",
                        "{\"to\": \"payment_pending\", \"on\": \"button.clicked\", \"if\": {\"gte\": [\"budget\","
                                + " 9000000]}}"));
        UUID onV2 = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, origin, budget_paise)
                        values (:t, :c, :v, 'quoted', 'direct', 6000000) returning id""")
                .param("t", shop.tenant())
                .param("c", data.contact(shop.tenant()))
                .param("v", version2)
                .query(UUID.class)
                .single();

        assertThat(asSystem(shop, () -> engine.followExit(onV2, new Trigger("button.clicked", null, Actor.CONTACT))))
                .as("version 2 needs a larger budget")
                .isEqualTo(Result.CONDITION_FALSE);
        assertThat(asSystem(shop, () -> engine.followExit(onV1, new Trigger("button.clicked", null, Actor.CONTACT))))
                .as("the lead on version 1 keeps version 1's condition")
                .isEqualTo(Result.MOVED);
    }

    // Helpers

    private static Trigger staffAction() {
        return new Trigger("staff.action", null, Actor.SYSTEM);
    }

    private static Trigger message() {
        return new Trigger("message.received", null, Actor.CONTACT);
    }

    private static Trigger extracted() {
        return new Trigger("ai.fields_extracted", null, Actor.AI);
    }

    private UUID scored(Shop shop, String fields) {
        return lead(shop, "scored", fields);
    }

    /** An open lead for a new contact in this stage, then given these fields (a Postgres set list) as the owner. */
    private UUID lead(Shop shop, String stage, String fields) {
        UUID lead = data.leadInStage(shop.tenant(), shop.version(), null, stage, null);
        admin.sql("update northstar.leads set " + fields + " where id = :id")
                .param("id", lead)
                .update();
        return lead;
    }

    /** A lead of this contact in this stage (closed in a closing one), deleted at that time (null: not deleted). */
    private UUID leadOf(Shop shop, UUID contact, String stage, String deletedAt) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, origin, closed_at, deleted_at)
                        values (:t, :c, :v, :stage, 'direct',
                                case when :stage in ('junk', 'lost', 'completed', 'cancelled') then now() end,
                                %s)
                        returning id""".formatted(deletedAt == null ? "null" : deletedAt))
                .param("t", shop.tenant())
                .param("c", contact)
                .param("v", shop.version())
                .param("stage", stage)
                .query(UUID.class)
                .single();
    }

    private <T> T asSystem(Shop shop, Supplier<T> work) {
        return SystemScope.call(shop.tenant(), () -> transactions.execute(status -> work.get()));
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    /** As EngineMovesTests: the move runs while another connection holds the lead's row with an uncommitted change. */
    private Result whileAnotherWriterHolds(UUID lead, String change, Supplier<Result> move) throws Exception {
        try (Connection other = postgres.dataSource().getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement statement = other.prepareStatement(change)) {
                statement.setObject(1, lead);
                assertThat(statement.executeUpdate()).isOne();
            }
            Future<Result> result = threads.submit(move::get);
            awaitUpdateWaitingOnALock();
            other.commit();
            return result.get(30, TimeUnit.SECONDS);
        }
    }

    private void awaitUpdateWaitingOnALock() throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            long waiting = admin.sql("""
                            select count(*) from pg_stat_activity
                            where wait_event_type = 'Lock' and query like '%update northstar.leads%'""").query(Long.class).single();
            if (waiting > 0) return;
            Thread.sleep(20);
        }
        throw new AssertionError("The move's update never waited for the lead's row");
    }
}
