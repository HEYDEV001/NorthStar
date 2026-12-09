package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadEntry;
import com.northstar.workflow.LeadIntake;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.LeadOrigin;
import com.northstar.workflow.MoveReason;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Returning contacts through the engine (step 3.10, W2; workflow-spec.md section 3), against Postgres with RLS on: a
 * lead the client's message opens for a contact whose latest earlier lead is Lost, Junk or Cancelled is marked
 * returning, and the client's message moves it from New to Qualifying (kind {@code returning}) before New's exits and
 * steps, once (P1); a Completed customer's new lead follows New's exits; a version without Qualifying leaves the lead to
 * New's exits; a lead that has left New, even back again, is never moved by it; paused automation moves nothing; a
 * manual lead is marked but never moved; the earlier lead's ID is never logged.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class ReturningContactsTests {

    // New's exit on a client's message goes to Booked, so a returning move (to Qualifying) is told apart from it. Each
    // stage's job step opens one task, so the steps that ran show.
    static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New",
                "steps": [{"type": "job", "params": {"tasks": [{"title": "Greet them"}]}}],
                "exits": [{"to": "booked", "on": "message.received"}, {"to": "qualifying", "on": "button.clicked"}]},
               {"key": "qualifying", "name": "Qualifying",
                "steps": [{"type": "job", "params": {"tasks": [{"title": "Welcome them back"}]}}],
                "exits": [{"to": "booked", "on": "button.clicked"}]},
               {"key": "booked", "name": "Booked"},
               {"key": "lost"},
               {"key": "junk"},
               {"key": "completed"},
               {"key": "cancelled"},
               {"key": "needs_human"}
             ]}""";

    static final String WITHOUT_QUALIFYING = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "booked", "on": "message.received"}]},
               {"key": "booked", "name": "Booked"},
               {"key": "lost"},
               {"key": "junk"},
               {"key": "completed"},
               {"key": "cancelled"},
               {"key": "needs_human"}
             ]}""";

    private final ProcessEngineEventHandler engine;
    private final LeadIntake intake;
    private final LeadEntry entry;
    private final LeadMoves moves;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    ReturningContactsTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired LeadIntake intake,
            @Autowired LeadEntry entry,
            @Autowired LeadMoves moves,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.intake = intake;
        this.entry = entry;
        this.moves = moves;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    // The move

    @Test
    void W2_aLeadReturningFromLostJunkOrCancelledMovesFromNewToQualifyingOnTheClientsMessageOnce(
            CapturedOutput output) {
        for (String closing : List.of("lost", "junk", "cancelled")) {
            Shop shop = shop(CONFIG);
            UUID contact = data.contact(shop.tenant());
            UUID conversation = data.conversation(shop.tenant(), contact, shop.staff());
            UUID earlier = closed(shop, contact, closing, 1);
            UUID lead = inbound(shop, contact, conversation);

            UUID message = event(shop, lead, "message.received");
            process(shop, message);

            assertThat(stage(lead)).as(closing).isEqualTo("qualifying");
            assertThat(outcome(message)).isEqualTo("moved");
            assertThat(stageRows(lead))
                    .as("%s: created as returning, then the engine's returning move on the message's event", closing)
                    .containsExactly(
                            "created|contact|message.received|true|messages",
                            "returning|system|message.received||events");
            assertThat(taskTitles(lead))
                    .as("New's steps never started; Qualifying's started at once")
                    .containsExactly("Welcome them back");
            assertThat(returningFrom(lead)).isEqualTo(earlier);
            assertThat(stage(earlier)).as("the earlier lead stays as it was").isEqualTo(closing);

            process(shop, message);
            UUID again = event(shop, lead, "message.received");
            process(shop, again);
            assertThat(stageRows(lead)).as("P1: once").hasSize(2);
            assertThat(stage(lead)).isEqualTo("qualifying");
            assertThat(output.getAll())
                    .as("the earlier lead's ID is never logged")
                    .doesNotContain(earlier.toString());
        }
    }

    @Test
    void W2_aCompletedCustomersNewLeadIsNotReturningAndFollowsNewsOwnExits() {
        Shop shop = shop(CONFIG);
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, null);
        closed(shop, contact, "completed", 1);
        UUID lead = inbound(shop, contact, conversation);

        process(shop, event(shop, lead, "message.received"));

        assertThat(stage(lead)).isEqualTo("booked");
        assertThat(returningFrom(lead)).isNull();
        assertThat(stageRows(lead))
                .containsExactly("created|contact|message.received||messages", "exit|contact|message.received||events");
    }

    @Test
    void W2_aVersionWithoutQualifyingLeavesAReturningLeadToNewsExits() {
        Shop shop = shop(WITHOUT_QUALIFYING);
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, null);
        closed(shop, contact, "lost", 1);
        UUID lead = inbound(shop, contact, conversation);

        process(shop, event(shop, lead, "message.received"));

        assertThat(stage(lead)).isEqualTo("booked");
        assertThat(stageRows(lead))
                .as("still marked returning")
                .containsExactly(
                        "created|contact|message.received|true|messages", "exit|contact|message.received||events");
    }

    // Never again

    @Test
    void W2_aReturningLeadThatHasLeftNewIsNeverMovedByItEvenAfterAHandBackToItsFirstEntry() {
        Shop shop = shop(CONFIG);
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, shop.staff());
        closed(shop, contact, "junk", 1);
        UUID lead = inbound(shop, contact, conversation);
        UUID first = entry(lead);

        memberMove(shop, lead, "needs_human", MoveReason.CLIENT_REQUEST);
        memberMove(shop, lead, "new", MoveReason.HANDED_BACK);
        assertThat(stage(lead)).isEqualTo("new");
        assertThat(entry(lead)).as("a hand back restores the entry it left").isEqualTo(first);

        process(shop, event(shop, lead, "message.received"));

        assertThat(stage(lead)).as("New's own exit").isEqualTo("booked");
        assertThat(stageRows(lead)).noneMatch(row -> row.startsWith("returning|"));
    }

    @Test
    void W2_whileAutomationIsPausedTheMessageMovesNothingAndALaterOneStillMovesALeadThatNeverLeftNew() {
        Shop shop = shop(CONFIG);
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, shop.staff());
        closed(shop, contact, "cancelled", 1);
        UUID lead = inbound(shop, contact, conversation);
        paused(conversation, true);

        UUID held = event(shop, lead, "message.received");
        process(shop, held);

        assertThat(outcome(held)).isEqualTo("automation_paused");
        assertThat(stage(lead)).isEqualTo("new");

        paused(conversation, false);
        process(shop, event(shop, lead, "message.received"));

        assertThat(stage(lead)).isEqualTo("qualifying");
        assertThat(stageRows(lead)).last().asString().startsWith("returning|system|");
    }

    // Manual entry

    @Test
    void W2_aManualLeadForAReturningContactIsMarkedButNeverMovedAndTheClientsMessageFollowsNewsExits() {
        Shop shop = shop(CONFIG);
        UUID contact = data.contact(shop.tenant());
        // Another member's lead, which the staff member entering this one cannot see.
        UUID earlier = closed(shop, contact, "lost", 1, shop.otherStaff());
        UUID lead = UUID.randomUUID();

        assertThat(asStaff(shop, () -> entry.open(lead, contact, shop.version(), shop.staff())))
                .isTrue();
        assertThat(asStaff(shop, () -> entry.lead(lead).orElseThrow().returning()))
                .isTrue();
        assertThat(returningFrom(lead)).isEqualTo(earlier);
        process(shop, unprocessed(lead, "lead.created"));
        assertThat(stage(lead)).isEqualTo("new");

        process(shop, event(shop, lead, "message.received"));

        assertThat(stage(lead)).as("never the returning move").isEqualTo("booked");
        assertThat(stageRows(lead)).containsExactly("created|staff||true|", "exit|contact|message.received||events");
        assertThat(taskTitles(lead))
                .as("New's step ran on the lead.created event")
                .containsExactly("Greet them");
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member owner, UUID staffUser, UUID staff, UUID otherStaff, UUID version) {

        TenantContext asAdmin() {
            return new TenantContext(tenant, owner.userId(), Role.ADMIN);
        }

        TenantContext asStaff() {
            return new TenantContext(tenant, staffUser, Role.STAFF);
        }
    }

    /** A business in automatic mode on this config, with an admin and two staff members. */
    private Shop shop(String config) {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), false);
        UUID version = data.workflow(owner.tenantId(), config).versionId();
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID otherStaff = data.membership(owner.tenantId(), data.user(), "staff", "active");
        return new Shop(owner.tenantId(), owner, staffUser, staff, otherStaff, version);
    }

    /** A closed lead of the contact, closed this many hours ago, the shop's staff member's. */
    private UUID closed(Shop shop, UUID contact, String stage, int hoursAgo) {
        return closed(shop, contact, stage, hoursAgo, shop.staff());
    }

    private UUID closed(Shop shop, UUID contact, String stage, int hoursAgo, UUID assignee) {
        Instant at = Instant.now().minus(hoursAgo, ChronoUnit.HOURS);
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, origin, assigned_membership_id, created_at,
                           closed_at)
                        values (:t, :contact, :version, :stage, 'direct', :assignee, :at, :at)
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("version", shop.version())
                .param("stage", stage)
                .param("assignee", assignee)
                .param("at", java.sql.Timestamp.from(at))
                .query(UUID.class)
                .single();
    }

    /** A lead the client's message opens, as the inbound job opens it (step 2.4b). */
    private UUID inbound(Shop shop, UUID contact, UUID conversation) {
        return SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> intake.open(new LeadIntake.NewLead(
                                contact, conversation, shop.version(), LeadOrigin.DIRECT, null, UUID.randomUUID()))
                        .id()));
    }

    private void memberMove(Shop shop, UUID lead, String to, MoveReason reason) {
        int version = admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead)
                .query(Integer.class)
                .single();
        asAdmin(shop, () -> moves.move(lead, to, version, reason, false));
        process(shop, unprocessed(lead, "staff.action"));
    }

    private void paused(UUID conversation, boolean paused) {
        admin.sql("update northstar.conversations set automation_paused = :p where id = :id")
                .param("p", paused)
                .param("id", conversation)
                .update();
    }

    private UUID event(Shop shop, UUID lead, String type) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private UUID unprocessed(UUID lead, String type) {
        return admin.sql("""
                        select id from northstar.events
                        where type = :type and processed_at is null and lead_id = :id
                        order by received_at desc limit 1""")
                .param("type", type)
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private <T> T asAdmin(Shop shop, Supplier<T> work) {
        return TenantScope.call(shop.asAdmin(), () -> transactions.execute(status -> work.get()));
    }

    private <T> T asStaff(Shop shop, Supplier<T> work) {
        return TenantScope.call(shop.asStaff(), () -> transactions.execute(status -> work.get()));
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

    private UUID returningFrom(UUID lead) {
        return admin.sql("select returning_from_lead_id from northstar.leads where id = :id")
                .param("id", lead)
                .query((row, n) -> row.getObject(1, UUID.class))
                .list()
                .getFirst();
    }

    private String outcome(UUID event) {
        return admin.sql("select outcome from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    /** The lead's stage_changed rows, oldest first: kind, actor, trigger, returning and the ref's table. */
    private List<String> stageRows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || coalesce(data ->> 'trigger', '') || '|'
                               || coalesce(data ->> 'returning', '') || '|' || coalesce(ref_table, '')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'stage_changed'
                        order by occurred_at, created_at, (summary = 'created') desc""").param("lead", lead).query(String.class).list();
    }

    private List<String> taskTitles(UUID lead) {
        return admin.sql("select title from northstar.tasks where lead_id = :lead order by created_at")
                .param("lead", lead)
                .query(String.class)
                .list();
    }
}
