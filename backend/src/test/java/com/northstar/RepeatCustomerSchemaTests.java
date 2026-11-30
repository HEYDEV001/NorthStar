package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.TenantContext;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * {@code northstar.lead_contact_is_repeat_customer} (step 3.4b; data-model.md section 12), the allowlisted function a
 * condition's is_repeat_customer reads, through the real app_user login: it answers the same for every caller who can
 * see the lead, a staff member included although RLS hides another member's leads from them, and nothing for a lead
 * they cannot see (P11), another tenant's (P9) or no context (P10). The RLS release gate checks that it pins its
 * search_path and only app_user may run it.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class RepeatCustomerSchemaTests {

    private static final UUID NIL_USER = TenantContext.SYSTEM_USER_ID;

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    RepeatCustomerSchemaTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private record Shop(UUID tenant, UUID version, UUID adminUser, UUID staffUser, UUID staff, UUID colleague) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleague = data.membership(owner.tenantId(), data.user(), "staff", "active");
        return new Shop(
                owner.tenantId(), data.workflowVersion(owner.tenantId()), owner.userId(), staffUser, staff, colleague);
    }

    @Test
    void P11_aStaffMemberLearnsItOnlyForTheirOwnLeadAndTheSameAsAnAdminAndTheSystem() {
        Shop shop = shop();
        UUID returning = data.contact(shop.tenant());
        UUID colleaguesCompleted = data.lead(shop.tenant(), shop.version(), returning, null, shop.colleague());
        data.closeLead(colleaguesCompleted, "completed");
        UUID mine = data.lead(shop.tenant(), shop.version(), returning, null, shop.staff());
        UUID colleaguesOpen =
                data.lead(shop.tenant(), shop.version(), data.contact(shop.tenant()), null, shop.colleague());

        assertThat(asStaff(shop, mine))
                .as("their own lead: the contact's Completed lead is another member's, and still counts")
                .isTrue();
        assertThat(asStaff(shop, colleaguesCompleted))
                .as("another member's lead: nothing")
                .isNull();
        assertThat(asStaff(shop, colleaguesOpen)).isNull();
        assertThat(as(shop.tenant(), shop.adminUser(), "admin", mine)).isTrue();
        assertThat(as(shop.tenant(), NIL_USER, "system", mine)).isTrue();
        assertThat(as(shop.tenant(), shop.adminUser(), "admin", colleaguesCompleted))
                .as("the Completed lead's own contact has no other Completed lead")
                .isFalse();

        admin.sql("update northstar.memberships set status = 'deactivated' where id = :id")
                .param("id", shop.staff())
                .update();
        assertThat(asStaff(shop, mine))
                .as("a staff member without an active membership sees no lead")
                .isNull();
    }

    @Test
    void P9_theFunctionAnswersNothingForAnotherTenantsLeadOrARoleThatSeesNoLead() {
        Shop shop = shop();
        Shop other = shop();
        UUID contact = data.contact(other.tenant());
        data.closeLead(data.lead(other.tenant(), other.version(), contact, null, null), "completed");
        UUID theirs = data.lead(other.tenant(), other.version(), contact, null, other.staff());

        assertThat(as(shop.tenant(), shop.adminUser(), "admin", theirs)).isNull();
        assertThat(as(shop.tenant(), NIL_USER, "system", theirs)).isNull();
        assertThat(as(other.tenant(), NIL_USER, "system", theirs))
                .as("in its own tenant")
                .isTrue();
        assertThat(as(other.tenant(), NIL_USER, "webhook", theirs)).isNull();
        assertThat(as(other.tenant(), NIL_USER, "owner", theirs)).isNull();
    }

    @Test
    void P10_withoutATenantContextTheFunctionAnswersNothing() {
        Shop shop = shop();
        UUID contact = data.contact(shop.tenant());
        data.closeLead(data.lead(shop.tenant(), shop.version(), contact, null, null), "completed");
        UUID lead = data.lead(shop.tenant(), shop.version(), contact, null, null);

        assertThat(app.<Boolean>withoutContext(jdbc -> call(jdbc, lead))).isNull();
    }

    @Test
    void onlyAnotherLeadOfTheContactInCompletedThatIsNotDeletedCounts() {
        Shop shop = shop();
        UUID completedItself = data.lead(shop.tenant(), shop.version(), data.contact(shop.tenant()), null, null);
        data.closeLead(completedItself, "completed");

        UUID lostOnly = data.contact(shop.tenant());
        data.closeLead(data.lead(shop.tenant(), shop.version(), lostOnly, null, null), "lost");
        UUID afterLost = data.lead(shop.tenant(), shop.version(), lostOnly, null, null);

        UUID deletedOnly = data.contact(shop.tenant());
        UUID deleted = data.lead(shop.tenant(), shop.version(), deletedOnly, null, null);
        data.closeLead(deleted, "completed");
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", deleted)
                .update();
        UUID afterDeleted = data.lead(shop.tenant(), shop.version(), deletedOnly, null, null);

        UUID returning = data.contact(shop.tenant());
        data.closeLead(data.lead(shop.tenant(), shop.version(), returning, null, null), "completed");
        UUID afterCompleted = data.lead(shop.tenant(), shop.version(), returning, null, null);

        assertThat(asSystem(shop, completedItself))
                .as("the lead itself is not another lead")
                .isFalse();
        assertThat(asSystem(shop, afterLost)).isFalse();
        assertThat(asSystem(shop, afterDeleted)).isFalse();
        assertThat(asSystem(shop, deleted)).as("a deleted lead: nothing").isNull();
        assertThat(asSystem(shop, afterCompleted)).isTrue();
        assertThat(asSystem(shop, UUID.randomUUID())).as("no such lead").isNull();
    }

    private Boolean asStaff(Shop shop, UUID lead) {
        return as(shop.tenant(), shop.staffUser(), "staff", lead);
    }

    private Boolean asSystem(Shop shop, UUID lead) {
        return as(shop.tenant(), NIL_USER, "system", lead);
    }

    private Boolean as(UUID tenant, UUID user, String role, UUID lead) {
        Function<JdbcClient, Boolean> work = jdbc -> call(jdbc, lead);
        return app.as(tenant, user, role, work);
    }

    private static Boolean call(JdbcClient jdbc, UUID lead) {
        // One row always, its value null for a lead the caller cannot see.
        return jdbc.sql("select northstar.lead_contact_is_repeat_customer(:id)")
                .param("id", lead)
                .query(Boolean.class)
                .list()
                .getFirst();
    }
}
