package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.TenantContext;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The database's backstop for an admin's reassignment and deletion of a lead (step 3.9a, trigger
 * {@code leads_admin_only_changes}, NSL02; workflow-spec.md section 3): through app_user, a lead's assignee changes only
 * in an admin's transaction, and deleted_at is set only in one, once, and never cleared; an operator's own login is not
 * bound by it. Also the 'reassigned' timeline type and the two new request key operations.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LeadAdminSchemaTests {

    private final PostgresAdmin postgres;
    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final TestData data;

    LeadAdminSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.postgres = postgres;
        this.admin = postgres.jdbc();
        this.app = app;
        this.data = new TestData(postgres);
    }

    private record Shop(UUID tenant, UUID adminUser, UUID staffUser, UUID staff, UUID colleague, UUID lead) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleague = data.membership(owner.tenantId(), data.user(), "staff", "active");
        UUID version = data.workflowVersion(owner.tenantId());
        UUID lead = data.lead(owner.tenantId(), version, staff);
        return new Shop(owner.tenantId(), owner.userId(), staffUser, staff, colleague, lead);
    }

    @Test
    void onlyAnAdminsTransactionChangesALeadsAssignee() {
        Shop shop = shop();

        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> jdbc.sql("update northstar.leads set assigned_membership_id = :m where id = :id")
                                .param("m", shop.colleague())
                                .param("id", shop.lead())
                                .update())))
                .as("a staff member giving their own lead away")
                .isEqualTo("NSL02");
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        TenantContext.SYSTEM_USER_ID,
                        "system",
                        jdbc -> jdbc.sql("update northstar.leads set assigned_membership_id = :m where id = :id")
                                .param("m", shop.colleague())
                                .param("id", shop.lead())
                                .update())))
                .as("the system actor")
                .isEqualTo("NSL02");
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("update northstar.leads set assigned_membership_id = null where id = :id")
                                .param("id", shop.lead())
                                .update())))
                .as("an admin may clear it too: the role is what counts")
                .isNull();
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("update northstar.leads set assigned_membership_id = :m where id = :id")
                                .param("m", shop.colleague())
                                .param("id", shop.lead())
                                .update())))
                .isNull();
        assertThat(assignee(shop.lead())).isEqualTo(shop.colleague());

        // Another column's change by staff or the system is not checked (the trigger fires on these two columns).
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        TenantContext.SYSTEM_USER_ID,
                        "system",
                        jdbc -> jdbc.sql("update northstar.leads set score = 50 where id = :id")
                                .param("id", shop.lead())
                                .update())))
                .isNull();
    }

    @Test
    void deletedAtIsSetOnlyByAnAdminOnceAndNeverCleared() {
        Shop shop = shop();

        for (String role : List.of("staff", "system")) {
            UUID user = role.equals("staff") ? shop.staffUser() : TenantContext.SYSTEM_USER_ID;
            assertThat(sqlState(() -> app.run(
                            shop.tenant(),
                            user,
                            role,
                            jdbc -> jdbc.sql("update northstar.leads set deleted_at = now() where id = :id")
                                    .param("id", shop.lead())
                                    .update())))
                    .as(role)
                    .isEqualTo("NSL02");
        }
        assertThat(sqlState(() -> app.run(
                        shop.tenant(),
                        shop.adminUser(),
                        "admin",
                        jdbc -> jdbc.sql("update northstar.leads set deleted_at = now() where id = :id")
                                .param("id", shop.lead())
                                .update())))
                .isNull();
        for (String change : List.of("deleted_at = null", "deleted_at = now() + interval '1 minute'")) {
            assertThat(sqlState(() -> app.run(
                            shop.tenant(),
                            shop.adminUser(),
                            "admin",
                            jdbc -> jdbc.sql("update northstar.leads set " + change + " where id = :id")
                                    .param("id", shop.lead())
                                    .update())))
                    .as(change)
                    .isEqualTo("NSL02");
        }

        // An operator's own login may correct it.
        Consumer<JdbcClient> correction = jdbc -> {
            jdbc.sql("set local role migrator").update();
            int corrected = jdbc.sql("update northstar.leads set deleted_at = null where id = :id")
                    .param("id", shop.lead())
                    .update();
            assertThat(corrected).isOne();
        };
        postgres.rolledBack(correction);
    }

    @Test
    void theTimelineTakesReassignedRowsAndRequestKeysTheNewOperations() {
        Shop shop = shop();
        UUID contact = admin.sql("select contact_id from northstar.leads where id = :id")
                .param("id", shop.lead())
                .query(UUID.class)
                .single();
        UUID adminMembership = admin.sql("select id from northstar.memberships where tenant_id = :t and user_id = :u")
                .param("t", shop.tenant())
                .param("u", shop.adminUser())
                .query(UUID.class)
                .single();

        int rows = app.as(
                shop.tenant(),
                shop.adminUser(),
                "admin",
                jdbc -> jdbc.sql("""
                        insert into northstar.timeline_events
                          (tenant_id, lead_id, contact_id, type, actor_type, actor_membership_id, summary, data)
                        values (:t, :lead, :contact, 'reassigned', 'staff', :m, 'reassigned',
                                '{"from": null, "to": "x", "reason": "other"}')""")
                        .param("t", shop.tenant())
                        .param("lead", shop.lead())
                        .param("contact", contact)
                        .param("m", adminMembership)
                        .update());
        assertThat(rows).isOne();

        for (String operation : List.of("lead.reassign", "lead.delete")) {
            int keys = app.as(
                    shop.tenant(),
                    shop.adminUser(),
                    "admin",
                    jdbc -> jdbc.sql("""
                            insert into northstar.request_keys
                              (tenant_id, membership_id, operation, idempotency_key, request_hash, target_id)
                            values (:t, :m, :op, :key, :hash, gen_random_uuid())""")
                            .param("t", shop.tenant())
                            .param("m", adminMembership)
                            .param("op", operation)
                            .param("key", "schema-" + UUID.randomUUID())
                            .param("hash", "0".repeat(64))
                            .update());
            assertThat(keys).as(operation).isOne();
        }
    }

    private UUID assignee(UUID lead) {
        return admin.sql("select assigned_membership_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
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
