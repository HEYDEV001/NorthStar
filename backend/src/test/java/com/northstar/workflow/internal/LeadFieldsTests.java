package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadFields;
import com.northstar.workflow.LeadFields.Extracted;
import com.northstar.workflow.LeadFields.Outcome;
import com.northstar.workflow.LeadFields.Saved;
import com.northstar.workflow.LeadFields.Turn;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.StaleLeadException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Saving an AI turn's fields (step 4.4a, workflow-spec.md section 11) against Postgres with RLS on: the confidence
 * threshold, whose value is kept, the lead's columns and its version (P7), a turn saved once (P1), and the turns that
 * save nothing.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class LeadFieldsTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int ROUNDS = 5;

    private final LeadFields fields;
    private final LeadMoves moves;
    private final JdbcClient appJdbc;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    LeadFieldsTests(
            @Autowired LeadFields fields,
            @Autowired LeadMoves moves,
            @Autowired JdbcClient appJdbc,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.fields = fields;
        this.moves = moves;
        this.appJdbc = appJdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    /** A lead in Qualifying, in this stage entry, with a client's message. */
    private record Enquiry(TestData.Member owner, UUID lead, UUID entry, UUID message) {

        UUID tenant() {
            return owner.tenantId();
        }
    }

    private Enquiry enquiry() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID version = data.workflow(tenant, StageMoveConfigs.revision1()).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        UUID lead = data.lead(tenant, version, contact, conversation, null);
        UUID entry = UUID.randomUUID();
        admin.sql("update northstar.leads set stage_entry_id = :entry where id = :id")
                .param("entry", entry)
                .param("id", lead)
                .update();
        return new Enquiry(owner, lead, entry, data.message(tenant, conversation));
    }

    // What becomes of a value

    @Test
    void clearValuesGoOntoTheLeadInOneChangeAndUnclearOnesAreOnlyRecorded() {
        Enquiry enquiry = enquiry();
        admin.sql("""
                        update northstar.leads set requirements = '{"car": "sedan", "editing": "yes"}' where id = :id""").param("id", enquiry.lead()).update();
        aiRow(enquiry, "requirements.car", "\"sedan\"");

        Saved saved = save(
                        enquiry,
                        field(enquiry, "service", "\"Car shoot\"", "0.80"),
                        field(enquiry, "date", "\"2099-03-14\"", "0.95"),
                        field(enquiry, "time", "\"10:30\"", "1.00"),
                        field(enquiry, "location", "\"Pune\"", "0.79"),
                        field(enquiry, "budget", "5000000", "0.9"),
                        field(enquiry, "requirements.car", "\"hatchback\"", "0.85"),
                        field(enquiry, "requirements.guests", "\"none\"", "0.85"))
                .orElseThrow();

        assertThat(saved.leadVersion()).isEqualTo(1);
        assertThat(saved.outcomes())
                .containsExactly(
                        Map.entry("service", Outcome.ACCEPTED),
                        Map.entry("date", Outcome.ACCEPTED),
                        Map.entry("time", Outcome.ACCEPTED),
                        Map.entry("location", Outcome.UNCLEAR),
                        Map.entry("budget", Outcome.ACCEPTED),
                        Map.entry("requirements.car", Outcome.ACCEPTED),
                        Map.entry("requirements.guests", Outcome.ACCEPTED));
        assertThat(lead(enquiry)).isEqualTo("Car shoot|2099-03-14|10:30:00||5000000|1");
        assertThat(JSON.readTree(requirements(enquiry)))
                .as("the other keys stay")
                .isEqualTo(JSON.readTree("""
                        {"car": "hatchback", "editing": "yes", "guests": "none"}"""));
        assertThat(rows(enquiry))
                .contains(
                        "service|\"Car shoot\"|0.80|ai|accepted",
                        "location|\"Pune\"|0.79|ai|unclear",
                        "budget|5000000|0.90|ai|accepted",
                        "requirements.guests|\"none\"|0.85|ai|accepted");
    }

    @Test
    void aLaterClearValueReplacesTheAisOwnAndAnUnclearOneNeverDoes() {
        Enquiry enquiry = enquiry();
        save(enquiry, field(enquiry, "service", "\"Car shoot\"", "0.90"));

        Saved unclear = save(enquiry, field(enquiry, "service", "\"Bike shoot\"", "0.50"))
                .orElseThrow();
        assertThat(unclear).isEqualTo(new Saved(1, Map.of("service", Outcome.UNCLEAR)));
        assertThat(lead(enquiry)).isEqualTo("Car shoot|||||1");

        Saved clear = save(enquiry, field(enquiry, "service", "\"Bike shoot\"", "0.90"))
                .orElseThrow();
        assertThat(clear).isEqualTo(new Saved(2, Map.of("service", Outcome.ACCEPTED)));
        assertThat(lead(enquiry)).isEqualTo("Bike shoot|||||2");
    }

    @Test
    void aValueAMemberSetIsNeverReplaced() {
        Enquiry enquiry = enquiry();
        save(enquiry, field(enquiry, "location", "\"Mumbai\"", "0.95"));
        admin.sql("""
                        update northstar.leads
                        set service = 'Product shoot', location = 'Pune', budget_paise = 100, version = version + 1
                        where id = :id""").param("id", enquiry.lead()).update();
        staffRow(enquiry, "service", "\"Product shoot\"");
        staffRow(enquiry, "location", "\"Pune\"");

        Saved saved = save(
                        enquiry,
                        field(enquiry, "service", "\"Car shoot\"", "1.00"),
                        field(enquiry, "location", "\"Mumbai\"", "0.20"),
                        field(enquiry, "budget", "5000000", "1.00"))
                .orElseThrow();

        assertThat(saved.outcomes())
                .as("the member's later location replaced the AI's, and the budget has no row to show it is the AI's")
                .containsExactly(
                        Map.entry("service", Outcome.STAFF_VALUE_KEPT),
                        Map.entry("location", Outcome.STAFF_VALUE_KEPT),
                        Map.entry("budget", Outcome.STAFF_VALUE_KEPT));
        assertThat(saved.leadVersion()).as("nothing changed on the lead").isEqualTo(2);
        assertThat(lead(enquiry)).isEqualTo("Product shoot|||Pune|100|2");
    }

    @Test
    void aTurnThatChangesNoValueIsRecordedAndLeavesTheVersionAlone() {
        Enquiry enquiry = enquiry();
        save(enquiry, field(enquiry, "service", "\"Car shoot\"", "0.90"), field(enquiry, "budget", "0", "0.90"));

        Saved again = save(
                        enquiry,
                        field(enquiry, "service", "\"Car shoot\"", "0.95"),
                        field(enquiry, "budget", "0", "0.95"))
                .orElseThrow();
        assertThat(again.leadVersion()).isEqualTo(1);
        assertThat(again.outcomes()).containsValue(Outcome.ACCEPTED);
        assertThat(rows(enquiry)).hasSize(4);

        assertThat(save(enquiry).orElseThrow())
                .as("a turn that extracted nothing")
                .isEqualTo(new Saved(1, Map.of()));
        assertThat(lead(enquiry)).isEqualTo("Car shoot||||0|1");
    }

    // Once per turn, and only for the lead as it was

    @Test
    void P1_aTurnSavedAgainWritesNothingEvenAfterTheLeadMovedOn() {
        Enquiry enquiry = enquiry();
        UUID action = action(enquiry);
        Extracted service = field(enquiry, "service", "\"Car shoot\"", "0.90");
        Extracted location = field(enquiry, "location", "\"Pune\"", "0.30");
        Turn turn = new Turn(enquiry.lead(), enquiry.entry(), action, List.of(service, location));

        Saved first = asSystem(enquiry, () -> fields.save(turn)).orElseThrow();
        Saved second = asSystem(enquiry, () -> fields.save(turn)).orElseThrow();
        assertThat(second).isEqualTo(first);

        admin.sql("""
                        update northstar.leads
                        set stage = 'scored', stage_entry_id = gen_random_uuid(), service = 'Bike shoot', version = 5
                        where id = :id""").param("id", enquiry.lead()).update();
        Saved afterTheMove = asSystem(enquiry, () -> fields.save(turn)).orElseThrow();
        assertThat(afterTheMove).isEqualTo(new Saved(5, first.outcomes()));
        assertThat(rows(enquiry)).hasSize(2);
        assertThat(lead(enquiry)).startsWith("Bike shoot|");
    }

    @Test
    void aTurnForAnEarlierStageEntryOrADeletedLeadSavesNothing() {
        Enquiry enquiry = enquiry();
        Turn stale = new Turn(
                enquiry.lead(),
                UUID.randomUUID(),
                action(enquiry),
                List.of(field(enquiry, "service", "\"Car shoot\"", "0.90")));
        assertThat(asSystem(enquiry, () -> fields.save(stale))).isEmpty();

        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", enquiry.lead())
                .update();
        assertThat(save(enquiry, field(enquiry, "service", "\"Car shoot\"", "0.90")))
                .isEmpty();
        assertThat(rows(enquiry)).isEmpty();
        assertThat(lead(enquiry)).isEqualTo("|||||0");
    }

    @Test
    void P9_anotherBusinessesLeadIsNotFound() {
        Enquiry enquiry = enquiry();
        Enquiry other = enquiry();
        Turn foreign = new Turn(
                other.lead(), other.entry(), action(other), List.of(field(other, "service", "\"Car shoot\"", "0.90")));

        assertThat(asSystem(enquiry, () -> fields.save(foreign))).isEmpty();
        assertThat(rows(other)).isEmpty();
        assertThat(lead(other)).isEqualTo("|||||0");
    }

    // P7

    @Test
    void P7_aMemberWhoOpenedTheLeadBeforeTheSaveGetsAConflict() {
        Enquiry enquiry = enquiry();
        save(enquiry, field(enquiry, "service", "\"Car shoot\"", "0.90"));

        assertThatThrownBy(() -> asAdmin(
                        enquiry, () -> moves.move(enquiry.lead(), "needs_human", 0, MoveReason.CLIENT_REQUEST, false)))
                .isInstanceOf(StaleLeadException.class);
        assertThat(lead(enquiry)).as("the AI's value stays").isEqualTo("Car shoot|||||1");
        asAdmin(enquiry, () -> moves.move(enquiry.lead(), "needs_human", 1, MoveReason.CLIENT_REQUEST, false));
        assertThat(lead(enquiry)).isEqualTo("Car shoot|||||2");
    }

    @Test
    void P7_aMembersChangeMadeWhileTheModelWasAnsweringIsNeverOverwritten() throws Exception {
        Enquiry enquiry = enquiry();
        UUID action = action(enquiry);
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);

        // The member's change is written and not yet committed when the turn is saved.
        Future<?> member = threads.submit(() -> asAdmin(enquiry, () -> {
            appJdbc.sql("update northstar.leads set service = 'Product shoot', version = version + 1 where id = ?")
                    .param(enquiry.lead())
                    .update();
            appJdbc.sql("""
                            insert into northstar.lead_fields (tenant_id, lead_id, field, value, set_by, outcome)
                            values (?, ?, 'service', '"Product shoot"', 'staff', 'accepted')""").param(enquiry.tenant()).param(enquiry.lead()).update();
            changed.countDown();
            await(commit);
            return null;
        }));
        assertThat(changed.await(30, TimeUnit.SECONDS)).isTrue();
        Future<Optional<Saved>> turn = threads.submit(() -> asSystem(
                enquiry,
                () -> fields.save(new Turn(
                        enquiry.lead(),
                        enquiry.entry(),
                        action,
                        List.of(
                                field(enquiry, "service", "\"Car shoot\"", "0.99"),
                                field(enquiry, "location", "\"Pune\"", "0.99"))))));
        waitUntilBlocked();
        commit.countDown();
        member.get(30, TimeUnit.SECONDS);
        Saved saved = turn.get(30, TimeUnit.SECONDS).orElseThrow();

        assertThat(saved)
                .isEqualTo(new Saved(2, Map.of("service", Outcome.STAFF_VALUE_KEPT, "location", Outcome.ACCEPTED)));
        assertThat(lead(enquiry)).isEqualTo("Product shoot|||Pune||2");
    }

    @Test
    void P7_twoTurnsSavedAtOnceFollowOneAnotherAndTheLatestRowIsTheLeadsValue() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Enquiry enquiry = enquiry();
            UUID first = action(enquiry);
            UUID second = action(enquiry);
            CountDownLatch start = new CountDownLatch(1);
            Future<Optional<Saved>> one = threads.submit(() -> saveAt(start, enquiry, first, "\"Car shoot\""));
            Future<Optional<Saved>> two = threads.submit(() -> saveAt(start, enquiry, second, "\"Bike shoot\""));
            start.countDown();

            assertThat(List.of(
                            one.get(30, TimeUnit.SECONDS).orElseThrow().leadVersion(),
                            two.get(30, TimeUnit.SECONDS).orElseThrow().leadVersion()))
                    .as("round " + round)
                    .containsExactlyInAnyOrder(1, 2);
            String latest = admin.sql("""
                            select value #>> '{}' from northstar.lead_fields
                            where lead_id = :lead and field = 'service' and outcome = 'accepted'
                            order by created_at desc, id desc limit 1""")
                    .param("lead", enquiry.lead())
                    .query(String.class)
                    .single();
            assertThat(lead(enquiry)).as("round " + round).isEqualTo(latest + "|||||2");
        }
    }

    // What it refuses

    @Test
    void aValueThatIsNotItsFieldsIsRefusedWholeAndNeverQuoted(CapturedOutput output) {
        Enquiry enquiry = enquiry();
        String[][] wrong = {
            {"service", "7"},
            {"service", "\"  \""},
            {"service", "\"secret\\u0000\""},
            {"date", "\"2099-02-30\""},
            {"date", "\"secret\""},
            {"time", "\"24:30\""},
            {"time", "\"9:30\""},
            {"budget", "\"5000000\""},
            {"budget", "-1"},
            {"budget", "1.5"},
            {"budget", "9223372036854775808"},
            {"requirements.car", "{\"a\": 1}"}
        };
        for (String[] each : wrong) {
            for (String confidence : List.of("0.90", "0.10")) {
                assertThatThrownBy(() -> save(
                                enquiry,
                                field(enquiry, "location", "\"Pune\"", "0.90"),
                                field(enquiry, each[0], each[1], confidence)))
                        .as(String.join(" ", each))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("A value is not its field's")
                        .hasNoCause();
            }
        }
        assertThat(rows(enquiry)).as("nothing of the turn is kept").isEmpty();
        assertThat(lead(enquiry)).isEqualTo("|||||0");

        for (String name : List.of("score", "band", "source", "amount_due", "requirements.", "requirements.Car")) {
            assertThatThrownBy(() -> field(enquiry, name, "\"x\"", "0.90"))
                    .as(name)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String confidence : List.of("-0.01", "1.01", "0.805")) {
            assertThatThrownBy(() -> field(enquiry, "service", "\"x\"", confidence))
                    .as(confidence)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        Extracted twice = field(enquiry, "service", "\"x\"", "0.90");
        assertThatThrownBy(() -> new Turn(enquiry.lead(), enquiry.entry(), UUID.randomUUID(), List.of(twice, twice)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(output.getAll()).doesNotContain("secret");
    }

    @Test
    void onlyTheSystemActorSavesATurnAndOnlyInsideATransaction() {
        Enquiry enquiry = enquiry();
        Turn turn = new Turn(enquiry.lead(), enquiry.entry(), UUID.randomUUID(), List.of());
        assertThatThrownBy(() -> asAdmin(enquiry, () -> fields.save(turn)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Only the system actor saves a turn's fields");
        assertThatThrownBy(() -> SystemScope.call(enquiry.tenant(), () -> fields.save(turn)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void theLogsHoldCountsAndNeverAValue(CapturedOutput output) {
        Enquiry enquiry = enquiry();
        Extracted service = field(enquiry, "service", "\"Velvet-9431 shoot\"", "0.90");
        Extracted location = field(enquiry, "location", "\"Harbour-9431\"", "0.10");
        save(enquiry, service, location);

        assertThat(output.getAll())
                .contains("lead.fields_saved lead_id=" + enquiry.lead())
                .contains("accepted=1 unclear=1 staff_value_kept=0 lead_version=1")
                .doesNotContain("9431");
        assertThat(service.toString()).isEqualTo("LeadFields.Extracted[field=service, confidence=0.90]");
    }

    // Helpers

    private static Extracted field(Enquiry enquiry, String name, String json, String confidence) {
        JsonNode value = JSON.readTree(json);
        return new Extracted(name, value, new BigDecimal(confidence), enquiry.message());
    }

    /** Saves these fields as a turn of their own. */
    private Optional<Saved> save(Enquiry enquiry, Extracted... extracted) {
        Turn turn = new Turn(enquiry.lead(), enquiry.entry(), action(enquiry), List.of(extracted));
        return asSystem(enquiry, () -> fields.save(turn));
    }

    private Optional<Saved> saveAt(CountDownLatch start, Enquiry enquiry, UUID action, String service) {
        await(start);
        Turn turn =
                new Turn(enquiry.lead(), enquiry.entry(), action, List.of(field(enquiry, "service", service, "0.90")));
        return asSystem(enquiry, () -> fields.save(turn));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Waited too long");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Until a session locking a lead's row waits for another's lock. */
    private void waitUntilBlocked() throws InterruptedException {
        Instant limit = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(limit)) {
            long waiting = admin.sql("""
                            select count(*) from pg_stat_activity
                            where wait_event_type = 'Lock' and query like '%northstar.leads%for no key update%'""").query(Long.class).single();
            if (waiting > 0) return;
            Thread.sleep(20);
        }
        throw new AssertionError("The save never waited for the member's change");
    }

    private UUID action(Enquiry enquiry) {
        return admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                        values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day')
                        returning id""")
                .param("t", enquiry.tenant())
                .param("lead", enquiry.lead())
                .param("key", "ai-turn:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private void aiRow(Enquiry enquiry, String field, String value) {
        admin.sql("""
                        insert into northstar.lead_fields
                          (tenant_id, lead_id, field, value, confidence, source_message_id, set_by, outcome, action_id,
                           stage_entry_id)
                        values (:t, :lead, :field, cast(:value as jsonb), 0.9, :message, 'ai', 'accepted', :action,
                                :entry)""")
                .param("t", enquiry.tenant())
                .param("lead", enquiry.lead())
                .param("field", field)
                .param("value", value)
                .param("message", enquiry.message())
                .param("action", action(enquiry))
                .param("entry", enquiry.entry())
                .update();
    }

    private void staffRow(Enquiry enquiry, String field, String value) {
        admin.sql("""
                        insert into northstar.lead_fields (tenant_id, lead_id, field, value, set_by, outcome)
                        values (:t, :lead, :field, cast(:value as jsonb), 'staff', 'accepted')""")
                .param("t", enquiry.tenant())
                .param("lead", enquiry.lead())
                .param("field", field)
                .param("value", value)
                .update();
    }

    private <T> T asSystem(Enquiry enquiry, Supplier<T> work) {
        return SystemScope.call(enquiry.tenant(), () -> transactions.execute(status -> work.get()));
    }

    private <T> T asAdmin(Enquiry enquiry, Supplier<T> work) {
        return TenantScope.call(
                new TenantContext(enquiry.tenant(), enquiry.owner().userId(), Role.ADMIN),
                () -> transactions.execute(status -> work.get()));
    }

    /** service|event_date|event_time|location|budget_paise|version */
    private String lead(Enquiry enquiry) {
        return admin.sql("""
                        select coalesce(service, '') || '|' || coalesce(event_date::text, '') || '|'
                               || coalesce(event_time::text, '') || '|' || coalesce(location, '') || '|'
                               || coalesce(budget_paise::text, '') || '|' || version
                        from northstar.leads where id = :id""").param("id", enquiry.lead()).query(String.class).single();
    }

    private String requirements(Enquiry enquiry) {
        return admin.sql("select requirements::text from northstar.leads where id = :id")
                .param("id", enquiry.lead())
                .query(String.class)
                .single();
    }

    /** field|value|confidence|set_by|outcome, oldest first. */
    private List<String> rows(Enquiry enquiry) {
        return admin.sql("""
                        select field || '|' || value::text || '|' || coalesce(confidence::text, '') || '|' || set_by
                               || '|' || outcome
                        from northstar.lead_fields where lead_id = :lead order by created_at, id""").param("lead", enquiry.lead()).query(String.class).list();
    }
}
