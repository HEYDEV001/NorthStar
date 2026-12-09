package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.TenantContext;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The tasks the engine opens and their overdue timers in the database (step 3.9c, data-model.md sections 6, 8 and 12;
 * workflow-spec.md sections 3 and 8), through app_user with RLS on: only a task the system opened may have no owner
 * (the check {@code tasks_owner_unless_system}, not only the code); only such a task names what opened it, once per
 * business; staff never see or change an unowned task; a task's owner is never taken away, and leaves null only for the
 * lead's own assignee, in an admin's transaction (NST01); an overdue timer names its task and nothing else; another
 * business's tasks and timers are out of reach (P9).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EngineTasksSchemaTests {

    private static final String DENIED = "42501";
    private static final String CHECK = "23514";
    private static final String UNIQUE = "23505";
    private static final String FOREIGN_KEY = "23503";

    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final TestData data;

    EngineTasksSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.admin = postgres.jdbc();
        this.app = app;
        this.data = new TestData(postgres);
    }

    /** A business with an admin and a staff member; a lead of the staff member's and one with no assignee. */
    private record Shop(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID lead,
            UUID unassigned) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID version = data.workflowVersion(owner.tenantId());
        return new Shop(
                owner.tenantId(),
                owner.userId(),
                owner.membershipId(),
                staffUser,
                staff,
                data.lead(owner.tenantId(), version, staff),
                data.lead(owner.tenantId(), version, null));
    }

    // Who may have no owner

    @Test
    void aMembersTaskAlwaysNamesItsOwnerAndOnlyTheSystemsMayBeUnowned() {
        Shop shop = shop();

        assertThat(sqlState(() -> systemTask(shop, shop.unassigned(), null, "step:" + UUID.randomUUID() + ":0:task:0")))
                .as("the system's task on a lead with no assignee")
                .isNull();
        assertThat(sqlState(
                        () -> systemTask(shop, shop.lead(), shop.staff(), "step:" + UUID.randomUUID() + ":0:task:0")))
                .as("the system's task for the lead's assignee")
                .isNull();
        assertThat(sqlState(
                        () -> task(shop, shop.adminUser(), "admin", shop.unassigned(), null, shop.adminMembership())))
                .as("an admin's task names its owner: the check, past RLS")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> task(shop, shop.staffUser(), "staff", shop.lead(), null, shop.staff())))
                .as("a staff member's task is their own")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> admin.sql("""
                                insert into northstar.tasks
                                  (tenant_id, lead_id, title, owner_membership_id, created_by_membership_id)
                                values (:t, :lead, 'Call back', null, :by)""")
                        .param("t", shop.tenant())
                        .param("lead", shop.lead())
                        .param("by", shop.staff())
                        .update()))
                .as("the check holds whoever writes: a member's task with no owner")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> systemTask(shop, shop.unassigned(), null, null)))
                .as("an unowned task names what opened it")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> admin.sql("""
                                insert into northstar.tasks
                                  (tenant_id, lead_id, title, owner_membership_id, created_by_membership_id, source_key)
                                values (:t, :lead, 'Call back', :m, :m, 'step:x:0:task:0')""")
                        .param("t", shop.tenant())
                        .param("lead", shop.lead())
                        .param("m", shop.adminMembership())
                        .update()))
                .as("only the system's task names what opened it")
                .isEqualTo(CHECK);
    }

    @Test
    void aSystemTaskIsOpenedOncePerKeyInItsBusiness() {
        Shop shop = shop();
        Shop other = shop();
        String key = "timer:" + UUID.randomUUID() + ":task";

        assertThat(sqlState(() -> systemTask(shop, shop.unassigned(), null, key)))
                .isNull();
        assertThat(sqlState(() -> systemTask(shop, shop.lead(), shop.staff(), key)))
                .as("P1: a key opens one task")
                .isEqualTo(UNIQUE);
        assertThat(sqlState(() -> systemTask(other, other.unassigned(), null, key)))
                .as("the key is the business's own")
                .isNull();
    }

    // Staff and unowned tasks

    @Test
    void P11_aStaffMemberNeverSeesOrChangesAnUnownedTaskEvenOnTheirOwnLead() {
        Shop shop = shop();
        // Unowned on the staff member's own lead: only a direct write makes one, and staff still see nothing of it.
        UUID unowned = systemTask(shop, shop.lead(), null, "step:" + UUID.randomUUID() + ":0:task:0");
        UUID owned = systemTask(shop, shop.lead(), shop.staff(), "step:" + UUID.randomUUID() + ":0:task:1");

        assertThat(visible(shop, shop.staffUser(), "staff", shop.lead()))
                .as("staff see their own task, never the unowned one")
                .containsExactly(owned);
        assertThat(visible(shop, shop.adminUser(), "admin", shop.lead())).containsExactlyInAnyOrder(owned, unowned);
        int changed = app.as(
                shop.tenant(),
                shop.staffUser(),
                "staff",
                jdbc -> jdbc.sql("update northstar.tasks set status = 'done', completed_at = now() where id = :id")
                        .param("id", unowned)
                        .update());
        assertThat(changed).as("nor complete it").isZero();
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> jdbc.sql("""
                                        insert into northstar.tasks
                                          (tenant_id, lead_id, title, owner_membership_id, created_by_membership_id,
                                           source_key)
                                        values (:t, :lead, 'x', null, null, 'step:x:0:task:9')""")
                                .param("t", shop.tenant())
                                .param("lead", shop.lead())
                                .update())))
                .as("nor open one")
                .isEqualTo(DENIED);
        assertThat(update(shop, shop.adminUser(), "admin", unowned, "status = 'done', completed_at = now()"))
                .as("an admin completes it")
                .isOne();
    }

    // NST01: the owner

    @Test
    void anUnownedTaskGoesOnlyToItsLeadsAssigneeAndAnOwnerIsNeverTakenAway() {
        Shop shop = shop();
        UUID unowned = systemTask(shop, shop.unassigned(), null, "step:" + UUID.randomUUID() + ":0:task:0");
        UUID owned = systemTask(shop, shop.lead(), shop.staff(), "step:" + UUID.randomUUID() + ":0:task:0");

        assertThat(sqlState(() -> update(shop, shop.adminUser(), "admin", unowned, owner(shop.staff()))))
                .as("not to anyone while the lead has no assignee")
                .isEqualTo("NST01");
        assertThat(sqlState(() -> update(shop, shop.adminUser(), "admin", owned, "owner_membership_id = null")))
                .as("an owner is never taken away")
                .isEqualTo("NST01");

        // The reassignment sets the lead's assignee, then moves its unowned tasks, in one admin transaction.
        admin.sql("update northstar.leads set assigned_membership_id = :m where id = :id")
                .param("m", shop.staff())
                .param("id", shop.unassigned())
                .update();
        assertThat(sqlState(() -> update(shop, shop.adminUser(), "admin", unowned, owner(shop.adminMembership()))))
                .as("only to the lead's own assignee")
                .isEqualTo("NST01");
        for (String role : List.of("staff", "system")) {
            UUID user = role.equals("staff") ? shop.staffUser() : TenantContext.SYSTEM_USER_ID;
            assertThat(sqlState(() -> update(shop, user, role, unowned, owner(shop.staff()))))
                    .as("and only in an admin's transaction: " + role)
                    .isIn("NST01", null);
            assertThat(ownerOf(unowned)).as(role).isNull();
        }
        assertThat(update(shop, shop.adminUser(), "admin", unowned, owner(shop.staff())))
                .isOne();
        assertThat(ownerOf(unowned)).isEqualTo(shop.staff());
    }

    // Overdue timers

    @Test
    void anOverdueTimerNamesItsTaskOnlyWithNoStageEntryAndOneAttempt() {
        Shop shop = shop();
        UUID task = systemTask(shop, shop.lead(), shop.staff(), "step:" + UUID.randomUUID() + ":0:task:0");

        assertThat(sqlState(() -> timer(shop, "task_overdue", task, null, 1, null)))
                .as("through app_user, as the system")
                .isNull();
        assertThat(sqlState(() -> timer(shop, "task_overdue", null, null, 1, null)))
                .as("it names its task")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> timer(shop, "task_overdue", task, UUID.randomUUID(), 1, null)))
                .as("and no stage entry")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> timer(shop, "task_overdue", task, null, 2, null)))
                .as("it fires once")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> timer(shop, "task_overdue", task, null, 1, 0)))
                .as("it is no step's")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> timer(shop, "follow_up", task, UUID.randomUUID(), 1, null)))
                .as("only an overdue timer names a task")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> timer(shop, "follow_up", null, null, 1, null)))
                .as("a follow-up still names its stage entry")
                .isEqualTo(CHECK);
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("""
                                        insert into northstar.attention_acknowledgements
                                          (tenant_id, kind, ref_id, lead_id, membership_id)
                                        values (:t, 'overdue_task', :task, :lead, :m)""")
                                .param("t", shop.tenant())
                                .param("task", task)
                                .param("lead", shop.lead())
                                .param("m", shop.adminMembership())
                                .update())))
                .as("an overdue task is acknowledged")
                .isNull();
    }

    // Another business (P9)

    @Test
    void P9_anotherBusinessesTasksAndOverdueTimersAreOutOfReach() {
        Shop shop = shop();
        Shop other = shop();
        UUID unowned = systemTask(shop, shop.unassigned(), null, "step:" + UUID.randomUUID() + ":0:task:0");
        UUID timer = timer(shop, "task_overdue", unowned, null, 1, null);

        for (String role : List.of("admin", "system")) {
            UUID user = role.equals("admin") ? other.adminUser() : TenantContext.SYSTEM_USER_ID;
            long tasks = app.as(
                    other.tenant(),
                    user,
                    role,
                    jdbc -> jdbc.sql("select count(*) from northstar.tasks where id = :id")
                            .param("id", unowned)
                            .query(Long.class)
                            .single());
            assertThat(tasks).as(role + " sees no other business's task").isZero();
            long timers = app.as(
                    other.tenant(),
                    user,
                    role,
                    jdbc -> jdbc.sql("select count(*) from northstar.timers where id = :id")
                            .param("id", timer)
                            .query(Long.class)
                            .single());
            assertThat(timers)
                    .as(role + " sees no other business's overdue timer")
                    .isZero();
            assertThat(update(other, user, role, unowned, owner(other.staff())))
                    .as(role + " gives it to no one")
                    .isZero();
        }
        assertThat(sqlState(() -> app.run(
                        other.tenant(),
                        TenantContext.SYSTEM_USER_ID,
                        "system",
                        jdbc -> jdbc.sql("""
                                        insert into northstar.tasks
                                          (tenant_id, lead_id, title, owner_membership_id, source_key)
                                        values (:t, :lead, 'x', null, 'step:x:0:task:0')""")
                                .param("t", shop.tenant())
                                .param("lead", shop.unassigned())
                                .update())))
                .as("nor opens one in it")
                .isEqualTo(DENIED);
        assertThat(sqlState(() -> timer(other, "task_overdue", unowned, null, 1, null)))
                .as("and an overdue timer never names another business's task")
                .isEqualTo(FOREIGN_KEY);
    }

    // Helpers

    /** Opens a task as the system actor, as the engine does (step 3.9c). */
    private UUID systemTask(Shop shop, UUID lead, UUID owner, String sourceKey) {
        return app.as(
                shop.tenant(),
                TenantContext.SYSTEM_USER_ID,
                "system",
                jdbc -> jdbc.sql("""
                                insert into northstar.tasks
                                  (tenant_id, lead_id, title, owner_membership_id, due_at, source_key)
                                values (:t, :lead, 'Prepare the shoot', :owner, now(), :key) returning id""")
                        .param("t", shop.tenant())
                        .param("lead", lead)
                        .param("owner", owner)
                        .param("key", sourceKey)
                        .query(UUID.class)
                        .single());
    }

    private UUID task(Shop shop, UUID user, String role, UUID lead, UUID owner, UUID createdBy) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("""
                                insert into northstar.tasks
                                  (tenant_id, lead_id, title, owner_membership_id, created_by_membership_id)
                                values (:t, :lead, 'Call back', :owner, :by) returning id""")
                        .param("t", shop.tenant())
                        .param("lead", lead)
                        .param("owner", owner)
                        .param("by", createdBy)
                        .query(UUID.class)
                        .single());
    }

    /** A timer on the shop's own lead, as the system actor. */
    private UUID timer(Shop shop, String type, UUID task, UUID stageEntry, int attempt, Integer stepIndex) {
        return app.as(
                shop.tenant(),
                TenantContext.SYSTEM_USER_ID,
                "system",
                jdbc -> jdbc.sql("""
                                insert into northstar.timers
                                  (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, step_index,
                                   step_action, task_id, started_at, due_at, fire_at, job_id)
                                values (:t, :lead, :entry, :type, :key, :attempt, :step, :action, :task, now(),
                                        now() + interval '4 hours', now() + interval '4 hours', gen_random_uuid())
                                returning id""")
                        .param("t", shop.tenant())
                        .param("lead", shop.lead())
                        .param("entry", stageEntry)
                        .param("type", type)
                        .param("key", "test:" + UUID.randomUUID())
                        .param("attempt", attempt)
                        .param("step", stepIndex)
                        .param("action", stepIndex == null ? null : "send_review_request")
                        .param("task", task)
                        .query(UUID.class)
                        .single());
    }

    private List<UUID> visible(Shop shop, UUID user, String role, UUID lead) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("select id from northstar.tasks where lead_id = :lead")
                        .param("lead", lead)
                        .query(UUID.class)
                        .list());
    }

    private int update(Shop shop, UUID user, String role, UUID task, String change) {
        return app.as(
                shop.tenant(),
                user,
                role,
                jdbc -> jdbc.sql("update northstar.tasks set " + change + " where id = :id")
                        .param("id", task)
                        .update());
    }

    private static String owner(UUID membership) {
        return "owner_membership_id = '" + membership + "'";
    }

    private UUID ownerOf(UUID task) {
        return admin.sql("select owner_membership_id from northstar.tasks where id = :id")
                .param("id", task)
                .query((row, n) -> row.getObject(1, UUID.class))
                .list()
                .getFirst();
    }

    /** The SQLSTATE the work failed with, or null when it succeeded. */
    private static String sqlState(Runnable work) {
        try {
            work.run();
            return null;
        } catch (RuntimeException e) {
            Throwable cause = e;
            while (cause != null && !(cause instanceof SQLException)) cause = cause.getCause();
            assertThat(cause).as("a database refusal").isNotNull();
            return ((SQLException) cause).getSQLState();
        }
    }
}
