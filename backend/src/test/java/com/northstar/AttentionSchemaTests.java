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
 * The needs-attention migration's rules in the database (step 3.8a, data-model.md sections 3, 10, 12 and 13), through
 * the real app_user login with RLS: an item is acknowledged once; a template's acknowledgement names its change and no
 * lead, and nothing else names a change; the lead and the member are the tenant's own (P9); insert-only for every role;
 * staff see and write only their own leads' acknowledgements, and a lead-less one is an admin's (P11); a member
 * acknowledges only as themselves; other roles see and write nothing (P10); and Acknowledge's request key is allowed.
 * Another tenant's rows are covered for every table by CrossTenantLeakTests.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class AttentionSchemaTests {

    private static final UUID NIL_USER = TenantContext.SYSTEM_USER_ID;

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    AttentionSchemaTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with an admin, two staff members, and a lead for each staff member and one unassigned. */
    private record Shop(
            UUID tenant,
            TestData.Member owner,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague,
            UUID myLead,
            UUID theirLead,
            UUID unassignedLead) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(tenant, colleagueUser, "staff", "active");
        UUID version = data.workflowVersion(tenant);
        return new Shop(
                tenant,
                owner,
                staffUser,
                staff,
                colleagueUser,
                colleague,
                data.lead(tenant, version, staff),
                data.lead(tenant, version, colleague),
                data.lead(tenant, version, null));
    }

    @Test
    void anItemIsAcknowledgedOnceAndATemplatePerChange() {
        Shop shop = shop();
        UUID ref = UUID.randomUUID();
        insert(shop.tenant(), "event_failed", ref, null, shop.myLead(), shop.staff());

        assertThatThrownBy(() -> insert(
                        shop.tenant(),
                        "event_failed",
                        ref,
                        null,
                        shop.myLead(),
                        shop.owner().membershipId()))
                .rootCause()
                .hasMessageContaining("attention_acknowledgements_one_per_item");
        // The same row under another kind is another item (a failed message.status is also a delivery failure).
        insert(shop.tenant(), "delivery_failed", ref, null, shop.myLead(), shop.staff());

        UUID template = UUID.randomUUID();
        insert(
                shop.tenant(),
                "template_category_changed",
                template,
                "timestamptz '2026-12-01 10:00:00+00'",
                null,
                shop.staff());
        insert(
                shop.tenant(),
                "template_category_changed",
                template,
                "timestamptz '2026-12-02 10:00:00+00'",
                null,
                shop.staff());
        assertThatThrownBy(() -> insert(
                        shop.tenant(),
                        "template_category_changed",
                        template,
                        "timestamptz '2026-12-02 10:00:00+00'",
                        null,
                        shop.staff()))
                .as("the same change twice")
                .rootCause()
                .hasMessageContaining("attention_acknowledgements_one_per_item");
    }

    @Test
    void columnsAreChecked() {
        Shop shop = shop();
        for (Object[] refused : new Object[][] {
            // A stopped step is retried or skipped, never acknowledged; no other kind exists.
            {"stopped_step", null, shop.myLead()},
            {"failed_actions", null, shop.myLead()},
            // A template names its change, and no lead; nothing else names a change.
            {"template_category_changed", null, null},
            {"template_category_changed", "now()", shop.myLead()},
            {"failed_action", "now()", shop.myLead()}
        }) {
            assertThatThrownBy(() -> insert(
                            shop.tenant(),
                            (String) refused[0],
                            UUID.randomUUID(),
                            (String) refused[1],
                            (UUID) refused[2],
                            shop.staff()))
                    .as(refused[0] + " " + refused[1] + " " + refused[2])
                    .hasMessageContaining("check constraint");
        }
        UUID id = insert(shop.tenant(), "failed_action", UUID.randomUUID(), null, null, shop.staff());
        assertThat(admin.sql("select created_at is not null from northstar.attention_acknowledgements where id = :id")
                        .param("id", id)
                        .query(Boolean.class)
                        .single())
                .as("stamped by the database")
                .isTrue();
    }

    @Test
    void P9_theLeadAndTheMemberAreTheTenantsOwn() {
        Shop shop = shop();
        Shop other = shop();

        assertThatThrownBy(() ->
                        insert(shop.tenant(), "failed_action", UUID.randomUUID(), null, other.myLead(), shop.staff()))
                .rootCause()
                .hasMessageContaining("attention_acknowledgements_lead_fk");
        assertThatThrownBy(() ->
                        insert(shop.tenant(), "failed_action", UUID.randomUUID(), null, shop.myLead(), other.staff()))
                .rootCause()
                .hasMessageContaining("attention_acknowledgements_member_fk");
    }

    @Test
    void insertOnlyForEveryRole() {
        Shop shop = shop();
        UUID id = insertAs(
                shop.tenant(),
                shop.owner().userId(),
                "admin",
                null,
                shop.owner().membershipId());

        for (String role : List.of("admin", "system")) {
            UUID user = role.equals("admin") ? shop.owner().userId() : NIL_USER;
            assertThatThrownBy(() -> app.run(
                            shop.tenant(),
                            user,
                            role,
                            jdbc -> jdbc.sql("update northstar.attention_acknowledgements set kind = 'event_failed'"
                                            + " where id = :id")
                                    .param("id", id)
                                    .update()))
                    .as(role + " updating")
                    .rootCause()
                    .hasMessageContaining("permission denied");
            assertThatThrownBy(() -> app.run(
                            shop.tenant(),
                            user,
                            role,
                            jdbc -> jdbc.sql("delete from northstar.attention_acknowledgements where id = :id")
                                    .param("id", id)
                                    .update()))
                    .as(role + " deleting")
                    .rootCause()
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    void P11_staffSeeAndWriteOnlyTheirOwnLeadsAcknowledgementsAndALeadLessOneIsAnAdmins() {
        Shop shop = shop();
        UUID mine = insert(shop.tenant(), "failed_action", UUID.randomUUID(), null, shop.myLead(), shop.staff());
        UUID theirs =
                insert(shop.tenant(), "failed_action", UUID.randomUUID(), null, shop.theirLead(), shop.colleague());
        UUID unassigned = insert(
                shop.tenant(),
                "failed_action",
                UUID.randomUUID(),
                null,
                shop.unassignedLead(),
                shop.owner().membershipId());
        UUID leadless = insert(
                shop.tenant(),
                "failed_action",
                UUID.randomUUID(),
                null,
                null,
                shop.owner().membershipId());

        assertThat(idsSeenBy(shop.tenant(), shop.staffUser(), "staff")).containsExactly(mine);
        assertThat(idsSeenBy(shop.tenant(), shop.colleagueUser(), "staff")).containsExactly(theirs);
        assertThat(idsSeenBy(shop.tenant(), shop.owner().userId(), "admin"))
                .containsExactlyInAnyOrder(mine, theirs, unassigned, leadless);
        assertThat(idsSeenBy(shop.tenant(), NIL_USER, "system"))
                .containsExactlyInAnyOrder(mine, theirs, unassigned, leadless);

        insertAs(shop.tenant(), shop.staffUser(), "staff", shop.myLead(), shop.staff());
        for (UUID lead : new UUID[] {shop.theirLead(), shop.unassignedLead(), null}) {
            assertThatThrownBy(() -> insertAs(shop.tenant(), shop.staffUser(), "staff", lead, shop.staff()))
                    .as("staff acknowledging on lead " + lead)
                    .rootCause()
                    .hasMessageContaining("row-level security");
        }
    }

    @Test
    void P11_aMemberAcknowledgesOnlyAsThemselves() {
        Shop shop = shop();
        insertAs(
                shop.tenant(),
                shop.owner().userId(),
                "admin",
                shop.theirLead(),
                shop.owner().membershipId());
        insertAs(shop.tenant(), shop.staffUser(), "staff", shop.myLead(), shop.staff());

        for (Object[] refused : new Object[][] {
            {shop.owner().userId(), "admin", shop.theirLead(), shop.colleague()},
            {shop.staffUser(), "staff", shop.myLead(), shop.colleague()},
            {shop.staffUser(), "staff", shop.myLead(), shop.owner().membershipId()},
            // Nobody acknowledges as the system: only people do.
            {NIL_USER, "system", shop.myLead(), shop.staff()}
        }) {
            assertThatThrownBy(() ->
                            insertAs(shop.tenant(), (UUID) refused[0], (String) refused[1], (UUID) refused[2], (UUID)
                                    refused[3]))
                    .as(refused[1] + " acknowledging as " + refused[3])
                    .rootCause()
                    .hasMessageContaining("row-level security");
        }
        // A deactivated member acknowledges nothing any more.
        admin.sql("update northstar.memberships set status = 'deactivated' where id = :m")
                .param("m", shop.staff())
                .update();
        assertThatThrownBy(() -> insertAs(shop.tenant(), shop.staffUser(), "staff", shop.myLead(), shop.staff()))
                .rootCause()
                .hasMessageContaining("row-level security");
    }

    @Test
    void P10_webhookUnknownAndMissingRolesSeeAndWriteNothing() {
        Shop shop = shop();
        insert(shop.tenant(), "failed_action", UUID.randomUUID(), null, shop.myLead(), shop.staff());

        for (String role : List.of("webhook", "", "owner", "Admin", "System")) {
            UUID user = role.equals("webhook") ? NIL_USER : shop.owner().userId();
            assertThat(idsSeenBy(shop.tenant(), user, role))
                    .as("role '" + role + "'")
                    .isEmpty();
            assertThatThrownBy(() -> insertAs(
                            shop.tenant(),
                            user,
                            role,
                            shop.myLead(),
                            shop.owner().membershipId()))
                    .as("an acknowledgement written as role '" + role + "'")
                    .rootCause()
                    .hasMessageContaining("row-level security");
        }
        long withoutContext =
                app.withoutContext(jdbc -> jdbc.sql("select count(*) from northstar.attention_acknowledgements")
                        .query(Long.class)
                        .single());
        assertThat(withoutContext).as("no tenant context matches nothing").isZero();
    }

    @Test
    void acknowledgeTakesARequestKeyAndTheListHasItsIndexes() {
        String check = admin.sql("""
                        select pg_get_constraintdef(oid) from pg_constraint
                        where conname = 'request_keys_operation_check'""").query(String.class).single();
        assertThat(check).contains("'attention.acknowledge'");
        List<String> indexes = admin.sql("""
                        select indexname from pg_indexes where schemaname = 'northstar'
                          and indexname in ('actions_failed', 'step_runs_stopped', 'timers_follow_ups_unsent',
                                            'events_failed', 'events_delivery_failed',
                                            'message_templates_category_changed')""").query(String.class).list();
        assertThat(indexes).hasSize(6);
    }

    // Helpers

    /** Inserts as the database owner (no RLS), returning the ID; changedAt is SQL or null. */
    private UUID insert(UUID tenant, String kind, UUID ref, String changedAt, UUID lead, UUID membership) {
        return admin.sql("insert into northstar.attention_acknowledgements"
                        + " (tenant_id, kind, ref_id, changed_at, lead_id, membership_id)"
                        + " values (:t, :kind, :ref, " + (changedAt == null ? "null" : changedAt)
                        + ", :lead, :m) returning id")
                .param("t", tenant)
                .param("kind", kind)
                .param("ref", ref)
                .param("lead", lead)
                .param("m", membership)
                .query(UUID.class)
                .single();
    }

    /** Acknowledges a failed action on the lead (or none) as this role and membership, returning its ID. */
    private UUID insertAs(UUID tenant, UUID user, String role, UUID lead, UUID membership) {
        UUID id = UUID.randomUUID();
        app.run(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("""
                        insert into northstar.attention_acknowledgements
                          (id, tenant_id, kind, ref_id, lead_id, membership_id)
                        values (:id, :t, 'failed_action', gen_random_uuid(), :lead, :m)""")
                        .param("id", id)
                        .param("t", tenant)
                        .param("lead", lead)
                        .param("m", membership)
                        .update());
        return id;
    }

    private List<UUID> idsSeenBy(UUID tenant, UUID user, String role) {
        return app.as(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("select id from northstar.attention_acknowledgements where tenant_id = :t")
                        .param("t", tenant)
                        .query(UUID.class)
                        .list());
    }
}
