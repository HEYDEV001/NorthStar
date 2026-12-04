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
 * never changes it. And the action_review_decisions migration's (step 3.7b): a decision records its member, time and
 * decision together, which app_user writes only by deciding; request keys and timeline rows for decisions; the
 * indexes the list and the engine's cancellation use.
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

    @Test
    void aDecisionNamesItsMemberItsTimeAndWhatWasDecidedTogether() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID action = insert(admin, tenant, null, "needs_review", "admin");

        assertThatThrownBy(() -> decide(action, "approved", null))
                .as("a decision with no member")
                .rootCause()
                .hasMessageContaining("actions_review_complete");
        assertThatThrownBy(() -> decide(action, null, owner.membershipId()))
                .as("a member with no decision")
                .rootCause()
                .hasMessageContaining("actions_review_complete");
        assertThatThrownBy(() -> decide(action, "maybe", owner.membershipId()))
                .rootCause()
                .hasMessageContaining("actions_review_decision_check");
        decide(action, "rejected", owner.membershipId());
        assertThat(admin.sql("select review_decision from northstar.actions where id = :id")
                        .param("id", action)
                        .query(String.class)
                        .single())
                .isEqualTo("rejected");
        assertThat(appUserColumns("UPDATE")).as("app_user records a decision").contains("review_decision");
        assertThat(appUserColumns("INSERT")).as("never on a new action").doesNotContain("review_decision");
    }

    @Test
    void aDecisionsKeysAndTimelineRowsAreAllowed() {
        assertThat(checkOf("northstar.request_keys", "request_keys_operation_check"))
                .contains("'action.approve'", "'action.reject'", "'action.edit'");
        assertThat(checkOf("northstar.timeline_events", "timeline_events_type_check"))
                .contains("'approval'");
        assertThat(checkOf("northstar.timeline_events", "timeline_events_ref_table_check"))
                .contains("'actions'");
        assertThat(admin.sql("""
                                select count(*) from pg_indexes
                                where schemaname = 'northstar' and tablename = 'actions'
                                  and indexname in ('actions_waiting_for_review', 'actions_waiting_by_lead')""").query(Long.class).single()).isEqualTo(2);
    }

    private void decide(UUID action, String decision, UUID membership) {
        admin.sql("""
                        update northstar.actions
                        set review_decision = :decision, approver_membership_id = :membership,
                            approved_at = case when cast(:membership as uuid) is null then null else now() end
                        where id = :id""")
                .param("decision", decision)
                .param("membership", membership)
                .param("id", action)
                .update();
    }

    private String checkOf(String table, String constraint) {
        return admin.sql("""
                        select pg_get_constraintdef(oid) from pg_constraint
                        where conrelid = cast(:table as regclass) and conname = :name""")
                .param("table", table)
                .param("name", constraint)
                .query(String.class)
                .single();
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
