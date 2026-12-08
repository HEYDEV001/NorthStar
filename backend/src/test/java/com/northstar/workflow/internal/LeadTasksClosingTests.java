package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.LeadTasks;
import com.northstar.workflow.MoveReason;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * A lead's open tasks when it closes (step 3.9b, workflow-spec.md section 3), through the engine's processing of a
 * member's move against Postgres with RLS on: entering Junk, Lost or Cancelled cancels every open task of the lead,
 * whoever owns it, with reason {@code lead_closed} and a system {@code task} row each; a task already done or cancelled
 * stays as it is; entering Completed cancels nothing.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LeadTasksClosingTests {

    static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work"},
               {"key": "completed"},
               {"key": "cancelled"},
               {"key": "junk"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    private final ProcessEngineEventHandler job;
    private final LeadMoves moves;
    private final LeadTasks tasks;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    LeadTasksClosingTests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired LeadMoves moves,
            @Autowired LeadTasks tasks,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.moves = moves;
        this.tasks = tasks;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private record Shop(UUID tenant, TestData.Member owner, UUID staffUser, UUID staff, UUID version) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), false);
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        TestData.Published published = data.workflow(owner.tenantId(), CONFIG);
        return new Shop(owner.tenantId(), owner, staffUser, staff, published.versionId());
    }

    @Test
    void junkLostAndCancelledCancelEveryOpenTaskOfTheLeadWithASystemRowEach() {
        Shop shop = shop();
        for (String closing : List.of("junk", "lost", "cancelled")) {
            UUID lead = data.leadInStage(shop.tenant(), shop.version(), shop.staff(), "work", null);
            Instant due = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
            UUID staffs = asAdmin(shop, () -> open(lead, "Call back", due, shop.staff()));
            UUID admins = asAdmin(shop, () -> open(lead, "Check the invoice", null, null));
            UUID done = asStaff(shop, () -> open(lead, "Send the brochure", null, null));
            asStaff(shop, () -> tasks.complete(done));

            memberMove(shop, lead, closing, MoveReason.CLIENT_DECLINED);

            assertThat(stage(lead)).isEqualTo(closing);
            assertThat(state(staffs)).as(closing).isEqualTo("cancelled|lead_closed");
            assertThat(state(admins)).as(closing + ": an admin's task too").isEqualTo("cancelled|lead_closed");
            assertThat(state(done))
                    .as(closing + ": a task already done stays done")
                    .isEqualTo("done|");
            assertThat(cancelledRows(lead))
                    .as(closing + ": one system row each, naming the owner and the reason")
                    .containsExactlyInAnyOrder(
                            "cancelled|system||" + staffs + "|" + shop.staff() + "|lead_closed",
                            "cancelled|system||" + admins + "|" + shop.owner().membershipId() + "|lead_closed");
            assertThat(asAdmin(shop, () -> tasks.openOf(lead))).isEmpty();
        }
    }

    @Test
    void completedCancelsNoTask() {
        Shop shop = shop();
        UUID lead = data.leadInStage(shop.tenant(), shop.version(), shop.staff(), "work", null);
        UUID task = asAdmin(shop, () -> open(lead, "Ask for a review", null, shop.staff()));

        memberMove(shop, lead, "completed", MoveReason.HANDLED_OFFLINE);

        assertThat(stage(lead)).isEqualTo("completed");
        assertThat(state(task)).isEqualTo("open|");
        assertThat(cancelledRows(lead)).isEmpty();
        assertThat(asStaff(shop, () -> tasks.openOf(lead)))
                .extracting(LeadTasks.Task::id)
                .containsExactly(task);
    }

    // Helpers

    private UUID open(UUID lead, String title, Instant due, UUID owner) {
        return tasks.open(lead, title, due, owner, UUID.randomUUID()).id();
    }

    /** A member's forced move by the business's admin, then the engine's processing of its staff.action event. */
    private void memberMove(Shop shop, UUID lead, String to, MoveReason reason) {
        int version = admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead)
                .query(Integer.class)
                .single();
        asAdmin(shop, () -> moves.move(lead, to, version, reason, true));
        UUID moved = admin.sql("""
                        select id from northstar.events
                        where lead_id = :lead and type = 'staff.action' and processed_at is null
                        order by received_at desc limit 1""").param("lead", lead).query(UUID.class).single();
        asWorker(() -> job.run(new ProcessEngineEvent(shop.tenant(), moved)));
    }

    private static void asWorker(Runnable work) {
        RequestAttributes bound = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.resetRequestAttributes();
        try {
            work.run();
        } finally {
            if (bound != null) RequestContextHolder.setRequestAttributes(bound);
        }
    }

    private <T> T asAdmin(Shop shop, Supplier<T> work) {
        TenantContext context = new TenantContext(shop.tenant(), shop.owner().userId(), Role.ADMIN);
        return TenantScope.call(context, () -> transactions.execute(status -> work.get()));
    }

    private <T> T asStaff(Shop shop, Supplier<T> work) {
        TenantContext context = new TenantContext(shop.tenant(), shop.staffUser(), Role.STAFF);
        return TenantScope.call(context, () -> transactions.execute(status -> work.get()));
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    /** status|cancel reason. */
    private String state(UUID task) {
        return admin.sql("select status || '|' || coalesce(cancel_reason, '') from northstar.tasks where id = :id")
                .param("id", task)
                .query(String.class)
                .single();
    }

    /** summary|actor type|actor membership|ref|owner|reason of the lead's task rows that cancel. */
    private List<String> cancelledRows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || coalesce(cast(actor_membership_id as text), '')
                               || '|' || ref_id || '|' || (data ->> 'owner') || '|' || (data ->> 'reason')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'task' and ref_table = 'tasks' and summary = 'cancelled'""").param("lead", lead).query(String.class).list();
    }
}
