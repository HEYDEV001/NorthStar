package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.ApiException;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.MoveReason;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Approve and Reject (step 3.7b, workflow-spec.md section 9) through the engine, with a quote step's fake executor,
 * against Postgres with RLS on: approving runs the action as drafted and its result moves the lead; rejecting cancels it
 * and moves the lead to Needs Human as the member's own move, which the engine handles as a move already made, and its
 * step stops once the lead is handed back; a lead already in Needs Human stays there, and its actions can still be
 * decided; a closed lead's action, a left stage entry's, and one already decided are refused, and the engine cancels a
 * left entry's waiting actions (but not on entering Needs Human); each decision's audit entry and timeline row; P10.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
class ApprovalDecisionTests {

    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work", "steps": [{"type": "quote"}],
                "exits": [{"to": "done", "on": "action.succeeded", "action": "send_quote"}]},
               {"key": "done", "name": "Done"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    private final ProcessEngineEventHandler job;
    private final ExecuteActionHandler executeAction;
    private final Approvals approvals;
    private final LeadMoves moves;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    ApprovalDecisionTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired Approvals approvals,
            @Autowired LeadMoves moves,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.executeAction = executeAction;
        this.approvals = approvals;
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

    // Approve

    @Test
    void approvingRunsTheActionAsDraftedAndItsResultMovesTheLead() {
        Shop shop = shop();
        UUID lead = waitingQuote(shop);
        UUID quote = quote(lead);

        Approvals.Decided decided = as(shop.staff(), () -> approvals.approve(quote));

        assertThat(decided.action().status()).isEqualTo("pending");
        assertThat(decided.action().reviewDecision()).isEqualTo("approved");
        assertThat(decided.action().approverMembershipId())
                .isEqualTo(shop.staff().membershipId());
        assertThat(decided.action().approvedAt()).isNotNull();
        assertThat(decided.lead().stage()).isEqualTo("work");
        assertThat(actionRow(quote))
                .isEqualTo("pending|approval|staff|approved|" + shop.staff().membershipId() + "|");
        assertThat(audit(quote))
                .containsExactly("action.approved|" + shop.staff().userId()
                        + "|{\"to\": \"pending\", \"from\": \"needs_review\"}");
        assertThat(approvalRows(lead))
                .containsExactly("approved|staff|" + shop.staff().membershipId() + "|actions|" + quote
                        + "|send_quote|test.fake.contact|staff|approval|" + entry(lead) + "|");
        assertThat(count("select count(*) from northstar.events where lead_id = :id and type = 'staff.action'", lead))
                .as("an approval records no engine event: its result is what the engine sees")
                .isZero();

        executeAction.run(new ExecuteAction(shop.tenant(), quote));
        process(shop, eventByKey("action.succeeded:" + quote));

        assertThat(stage(lead)).isEqualTo("done");
    }

    // Reject

    @Test
    void rejectingCancelsTheActionAndMovesTheLeadToNeedsHumanAsTheMembersOwnMove() {
        Shop shop = shop();
        UUID lead = waitingQuote(shop);
        UUID quote = quote(lead);
        UUID entry = entry(lead);

        Approvals.Decided decided = as(shop.staff(), () -> approvals.reject(quote, MoveReason.PRICE_TOO_HIGH));

        assertThat(decided.action().status()).isEqualTo("cancelled");
        assertThat(decided.action().cancelReason()).isEqualTo("review_rejected");
        assertThat(decided.lead().stage()).isEqualTo("needs_human");
        assertThat(decided.lead().previousStage()).isEqualTo("work");
        assertThat(actionRow(quote))
                .isEqualTo("cancelled|approval|staff|rejected|" + shop.staff().membershipId() + "|review_rejected");
        assertThat(audit(quote))
                .containsExactly("action.rejected|" + shop.staff().userId()
                        + "|{\"to\": \"cancelled\", \"from\": \"needs_review\"}");
        assertThat(approvalRows(lead))
                .containsExactly("rejected|staff|" + shop.staff().membershipId() + "|actions|" + quote
                        + "|send_quote|test.fake.contact|staff|approval|" + entry + "|price_too_high");
        UUID reject = eventByKey("staff.action:reject:" + quote);
        assertThat(admin.sql("""
                                select summary || '|' || actor_type || '|' || (actor_membership_id = :staff) || '|'
                                       || (data->>'trigger') || '|' || (data->>'reason') || '|' || ref_table || '|'
                                       || (ref_id = :event)
                                from northstar.timeline_events
                                where lead_id = :lead and type = 'stage_changed' and data->>'to' = 'needs_human'""")
                        .param("staff", shop.staff().membershipId())
                        .param("event", reject)
                        .param("lead", lead)
                        .query(String.class)
                        .single())
                .isEqualTo("needs_human|staff|true|staff.action|price_too_high|events|true");
        assertThat(admin.sql("""
                                select (payload->>'action') || '|' || (payload->>'action_id') || '|' || (payload->>'from')
                                       || '>' || (payload->>'to') || '|' || (payload->>'reason')
                                from northstar.events where id = :id""").param("id", reject).query(String.class).single())
                .isEqualTo("reject|" + quote + "|work>needs_human|price_too_high");

        process(shop, reject);

        assertThat(outcome(reject)).as("a move already made").isEqualTo("member_move");
        assertThat(stage(lead)).isEqualTo("needs_human");
        assertThat(conversationFlags(lead)).as("Needs Human's effects ran").isEqualTo("true|true");

        UUID handBack = inTransaction(
                        shop.staff(), () -> moves.move(lead, "work", version(lead), MoveReason.HANDED_BACK, false))
                .timelineEventId();
        assertThat(handBack).isNotNull();
        process(shop, eventByKey("staff.action:move_stage:" + lead + ":" + version(lead)));

        assertThat(entry(lead)).as("the hand back restores the entry").isEqualTo(entry);
        assertThat(runs(entry))
                .as("its step stops on the rejected action")
                .containsExactly("0|quote|stopped|action_cancelled");
        assertThat(stage(lead)).isEqualTo("work");
    }

    @Test
    void aLeadAlreadyInNeedsHumanStaysThereAndItsActionsCanStillBeDecided() {
        Shop shop = shop();
        UUID approved = waitingQuote(shop);
        UUID rejected = waitingQuote(shop);
        for (UUID lead : List.of(approved, rejected)) {
            inTransaction(
                    shop.admin(),
                    () -> moves.move(lead, "needs_human", version(lead), MoveReason.CLIENT_REQUEST, false));
            process(shop, eventByKey("staff.action:move_stage:" + lead + ":" + version(lead)));
            assertThat(actionRow(quote(lead)))
                    .as("entering Needs Human cancels nothing: a hand back restores the entry")
                    .startsWith("needs_review|");
        }

        assertThat(as(shop.staff(), () -> approvals.approve(quote(approved)))
                        .action()
                        .status())
                .as("the entry left for Needs Human still counts as current")
                .isEqualTo("pending");
        int version = version(rejected);
        Approvals.Decided decided =
                as(shop.staff(), () -> approvals.reject(quote(rejected), MoveReason.CLIENT_DECLINED));

        assertThat(decided.lead().stage()).isEqualTo("needs_human");
        assertThat(version(rejected)).as("it stays where it is").isEqualTo(version);
        assertThat(actionRow(quote(rejected))).startsWith("cancelled|");
        assertThat(count(
                        "select count(*) from northstar.events where dedupe_key like 'staff.action:reject:%'"
                                + " and lead_id = :id",
                        rejected))
                .as("no move, so no event")
                .isZero();
        assertThat(approvalRows(rejected)).singleElement().asString().startsWith("rejected|");
    }

    // Refusals

    @Test
    void anActionAlreadyDecidedIsRefusedAndNothingChanges() {
        Shop shop = shop();
        UUID lead = waitingQuote(shop);
        UUID quote = quote(lead);
        as(shop.admin(), () -> approvals.approve(quote));

        assertRefused(shop.staff(), () -> approvals.approve(quote), "already_decided");
        assertRefused(shop.admin(), () -> approvals.reject(quote, MoveReason.OTHER), "already_decided");

        assertThat(actionRow(quote))
                .isEqualTo("pending|approval|staff|approved|" + shop.admin().membershipId() + "|");
        assertThat(stage(lead)).isEqualTo("work");
        assertThat(audit(quote)).hasSize(1);
        assertThat(approvalRows(lead)).hasSize(1);
    }

    @Test
    void aClosedLeadsActionIsRefused() {
        Shop shop = shop();
        UUID lead = waitingQuote(shop);
        UUID quote = quote(lead);
        // The member's move to Lost, before the engine processes it (which cancels the lead's client sends).
        inTransaction(shop.admin(), () -> moves.move(lead, "lost", version(lead), MoveReason.CLIENT_DECLINED, false));

        assertRefused(shop.staff(), () -> approvals.approve(quote), "lead_closed");
        assertRefused(shop.admin(), () -> approvals.reject(quote, MoveReason.OTHER), "lead_closed");

        assertThat(actionRow(quote)).startsWith("needs_review|");
        assertThat(audit(quote)).isEmpty();
    }

    @Test
    void anActionOfAStageEntryTheLeadLeftIsStaleAndTheEngineCancelsItAfterTheMove() {
        Shop shop = shop();
        UUID lead = waitingQuote(shop);
        UUID quote = quote(lead);
        inTransaction(shop.staff(), () -> moves.move(lead, "done", version(lead), MoveReason.HANDLED_OFFLINE, false));

        assertRefused(shop.staff(), () -> approvals.approve(quote), "action_stale");
        assertRefused(shop.staff(), () -> approvals.reject(quote, MoveReason.OTHER), "action_stale");
        assertThat(actionRow(quote)).startsWith("needs_review|");

        process(shop, eventByKey("staff.action:move_stage:" + lead + ":" + version(lead)));

        assertThat(actionRow(quote))
                .as("the engine cancels the left entry's waiting action")
                .isEqualTo("cancelled|approval|staff|||stage_changed");
        assertRefused(shop.staff(), () -> approvals.approve(quote), "already_decided");
    }

    @Test
    void P10_approvalsOutsideATenantScopeFailLoudlyAndTheSystemActorNeverDecides() {
        Shop shop = shop();
        UUID quote = quote(waitingQuote(shop));

        assertThatThrownBy(() -> approvals.approve(quote)).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> approvals.reject(quote, MoveReason.OTHER))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> approvals.waiting(null, 10)).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> approvals.find(quote)).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> SystemScope.call(shop.tenant(), () -> approvals.approve(quote)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(actionRow(quote)).startsWith("needs_review|");
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member admin, TestData.Member staff) {}

    /** A business in approval mode on {@link #CONFIG}, with an admin and a staff member. */
    private Shop shop() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), true);
        data.workflow(owner.tenantId(), CONFIG);
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        return new Shop(owner.tenantId(), owner, new TestData.Member(owner.tenantId(), staffUser, staff));
    }

    /** A lead assigned to the staff member, moved into Work, whose quote now waits for staff to approve it. */
    private UUID waitingQuote(Shop shop) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation =
                data.conversation(shop.tenant(), contact, shop.staff().membershipId());
        UUID lead = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           assigned_membership_id)
                        select :t, :contact, :conversation, current_version_id, 'new', 'direct', gen_random_uuid(), :staff
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("staff", shop.staff().membershipId())
                .query(UUID.class)
                .single();
        UUID message = admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
        process(shop, message);
        assertThat(stage(lead)).isEqualTo("work");
        assertThat(actionRow(quote(lead))).isEqualTo("needs_review|approval|staff|||");
        return lead;
    }

    private <T> T as(TestData.Member member, Supplier<T> work) {
        Role role = member.membershipId().equals(adminMembership(member.tenantId())) ? Role.ADMIN : Role.STAFF;
        return TenantScope.call(new TenantContext(member.tenantId(), member.userId(), role), work);
    }

    /** A member's stage move runs inside the caller's transaction (LeadMoves is MANDATORY). */
    private <T> T inTransaction(TestData.Member member, Supplier<T> work) {
        return as(member, () -> transactions.execute(status -> work.get()));
    }

    private void assertRefused(TestData.Member member, Runnable decision, String code) {
        assertThatThrownBy(() -> as(member, () -> {
                    decision.run();
                    return null;
                }))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        refused -> assertThat(refused.code()).isEqualTo(code));
    }

    private UUID adminMembership(UUID tenant) {
        return admin.sql("select id from northstar.memberships where tenant_id = :t and role = 'admin' limit 1")
                .param("t", tenant)
                .query(UUID.class)
                .single();
    }

    private void process(Shop shop, UUID event) {
        job.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private UUID quote(UUID lead) {
        return admin.sql("select id from northstar.actions where lead_id = :lead and step_action = 'send_quote'")
                .param("lead", lead)
                .query(UUID.class)
                .single();
    }

    /** status|mode|approval|decision|approver|cancel reason. */
    private String actionRow(UUID action) {
        return admin.sql("""
                        select status || '|' || mode || '|' || coalesce(approval, '') || '|'
                               || coalesce(review_decision, '') || '|' || coalesce(approver_membership_id::text, '')
                               || '|' || coalesce(cancel_reason, '')
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** action|actor user|metadata of the action's audit entries. */
    private List<String> audit(UUID action) {
        return admin.sql("""
                        select action || '|' || actor_user_id || '|' || metadata::text
                        from northstar.audit_log where target_id = :id order by created_at""").param("id", action).query(String.class).list();
    }

    /** summary|actor|member|ref table|ref|action|type|approval|mode|stage entry|reason of the lead's approval rows. */
    private List<String> approvalRows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || actor_membership_id || '|' || ref_table || '|'
                               || ref_id || '|' || coalesce(data->>'action', '') || '|' || (data->>'type') || '|'
                               || (data->>'approval') || '|' || (data->>'mode') || '|'
                               || coalesce(data->>'stage_entry_id', '') || '|' || coalesce(data->>'reason', '')
                        from northstar.timeline_events where lead_id = :lead and type = 'approval'
                        order by occurred_at""").param("lead", lead).query(String.class).list();
    }

    private UUID eventByKey(String key) {
        return admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private String outcome(UUID event) {
        return admin.sql("select coalesce(outcome, '') from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private String stage(UUID lead) {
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

    private UUID entry(UUID lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    /** index|type|status|reason, in step order. */
    private List<String> runs(UUID entry) {
        return admin.sql("""
                        select step_index || '|' || step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where stage_entry_id = :entry order by step_index""").param("entry", entry).query(String.class).list();
    }

    /** needs_human|automation_paused of the lead's conversation. */
    private String conversationFlags(UUID lead) {
        return admin.sql("""
                        select c.needs_human || '|' || c.automation_paused
                        from northstar.conversations c join northstar.leads l on l.conversation_id = c.id
                        where l.id = :id""").param("id", lead).query(String.class).single();
    }

    private long count(String sql, UUID id) {
        return admin.sql(sql).param("id", id).query(Long.class).single();
    }
}
