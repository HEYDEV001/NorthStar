package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.tenancy.TenantContext;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The action_approval migration's rules in the database (step 3.7a, data-model.md section 6): an action waiting for
 * review names who may approve it, staff or admin and nothing else; app_user writes it when it creates the action and
 * never changes it.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ActionApprovalSchemaTests {

    private final JdbcClient admin;
    private final AppUserDatabase app;
    private final TestData data;

    ActionApprovalSchemaTests(@Autowired PostgresAdmin postgres, @Autowired AppUserDatabase app) {
        this.admin = postgres.jdbc();
        this.app = app;
        this.data = new TestData(postgres);
    }

    @Test
    void anActionWaitingForReviewNamesStaffOrAnAdminAsItsApprover() {
        UUID tenant = data.tenant();
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);

        UUID staff = app.as(
                tenant,
                TenantContext.SYSTEM_USER_ID,
                "system",
                jdbc -> insert(jdbc, tenant, lead, "needs_review", "staff"));
        assertThat(approval(staff))
                .as("app_user writes it as it creates the action")
                .isEqualTo("staff");
        assertThat(approval(insert(admin, tenant, null, "needs_review", "admin")))
                .isEqualTo("admin");
        assertThat(approval(insert(admin, tenant, lead, "succeeded", null)))
                .as("one that never waited")
                .isNull();

        assertThatThrownBy(() -> insert(admin, tenant, lead, "needs_review", null))
                .as("waiting with no approver")
                .rootCause()
                .hasMessageContaining("actions_waiting_names_approver");
        assertThatThrownBy(() -> insert(admin, tenant, lead, "needs_review", "owner"))
                .as("only staff or admin")
                .rootCause()
                .hasMessageContaining("actions_approval_check");
    }

    @Test
    void appUserWritesTheApprovalOnceAndNeverChangesIt() {
        assertThat(appUserColumns("INSERT")).contains("approval");
        assertThat(appUserColumns("UPDATE"))
                .as("a decision never reads the workflow again, nor rewrites who may make it")
                .doesNotContain("approval");
    }

    private static UUID insert(JdbcClient jdbc, UUID tenant, UUID lead, String status, String approval) {
        return jdbc.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, approval)
                        values (:t, :lead, 'test.fake', :status, :key, 'approval', :approval)
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("status", status)
                .param("key", "test:" + UUID.randomUUID())
                .param("approval", approval)
                .query(UUID.class)
                .single();
    }

    private String approval(UUID action) {
        return admin.sql("select approval from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    private List<String> appUserColumns(String privilege) {
        return admin.sql("""
                        select attname from pg_attribute
                        where attrelid = cast('northstar.actions' as regclass) and attnum > 0 and not attisdropped
                          and has_column_privilege('app_user', attrelid, attname, :privilege)""").param("privilege", privilege).query(String.class).list();
    }
}
