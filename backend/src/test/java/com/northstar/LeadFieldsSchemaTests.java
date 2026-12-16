package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * What the database itself holds about {@code lead_fields} since step 4.4a (data-model.md sections 6, 12 and 13),
 * whatever path a write takes: staff only the rows of their assigned leads, the AI's values only from the system actor
 * and a member's only from a member, insert-only, a field once per turn, and every row with its provenance.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LeadFieldsSchemaTests {

    private static final UUID SYSTEM_USER = new UUID(0, 0);

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    LeadFieldsSchemaTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with an admin and a staff member, whose lead is mine; theirs is a colleague's. */
    private record Shop(
            TestData.Member owner, UUID staffUser, UUID mine, UUID theirs, UUID unassigned, UUID message, UUID action) {

        UUID tenant() {
            return owner.tenantId();
        }
    }

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        UUID colleague = data.membership(tenant, data.user(), "staff", "active");
        UUID version = data.workflowVersion(tenant);
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, staff);
        UUID mine = data.lead(tenant, version, contact, conversation, staff);
        UUID action = admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                        values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day')
                        returning id""")
                .param("t", tenant)
                .param("lead", mine)
                .param("key", "ai-turn:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
        return new Shop(
                owner,
                staffUser,
                mine,
                data.lead(tenant, version, colleague),
                data.lead(tenant, version, null),
                data.message(tenant, conversation),
                action);
    }

    /** A value the AI set on the lead, as SQL; each column's value a SQL literal. */
    private static String ai(Shop shop, String field, String value, String confidence, String outcome) {
        return "insert into northstar.lead_fields (tenant_id, lead_id, field, value, confidence, source_message_id,"
                + " set_by, outcome, action_id, stage_entry_id) values ('" + shop.tenant() + "', '" + shop.mine()
                + "', '" + field + "', " + value + ", " + confidence + ", '" + shop.message() + "', 'ai', '" + outcome
                + "', '" + shop.action() + "', gen_random_uuid())";
    }

    private static String staff(UUID tenant, UUID lead, String field, String outcome) {
        return "insert into northstar.lead_fields (tenant_id, lead_id, field, value, set_by, outcome) values ('"
                + tenant + "', '" + lead + "', '" + field + "', '\"Car shoot\"', 'staff', '" + outcome + "')";
    }

    private int asSystem(Shop shop, String sql) {
        return update(shop, SYSTEM_USER, "system", sql);
    }

    private int asAdmin(Shop shop, String sql) {
        return update(shop, shop.owner().userId(), "admin", sql);
    }

    private int asStaff(Shop shop, String sql) {
        return update(shop, shop.staffUser(), "staff", sql);
    }

    private int update(Shop shop, UUID user, String role, String sql) {
        return app.as(shop.tenant(), user, role, jdbc -> jdbc.sql(sql).update());
    }

    private List<UUID> leadsOfRowsSeenBy(UUID tenant, UUID user, String role) {
        return app.as(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("select lead_id from northstar.lead_fields")
                        .query(UUID.class)
                        .list());
    }

    @Test
    void P11_staffSeeAndWriteOnlyTheFieldsOfTheirAssignedLeads() {
        Shop shop = shop();
        asSystem(shop, ai(shop, "service", "'\"Car shoot\"'", "0.90", "accepted"));
        asAdmin(shop, staff(shop.tenant(), shop.theirs(), "service", "accepted"));
        asAdmin(shop, staff(shop.tenant(), shop.unassigned(), "service", "accepted"));

        assertThat(leadsOfRowsSeenBy(shop.tenant(), shop.staffUser(), "staff")).containsExactly(shop.mine());
        assertThat(leadsOfRowsSeenBy(shop.tenant(), shop.owner().userId(), "admin"))
                .containsExactlyInAnyOrder(shop.mine(), shop.theirs(), shop.unassigned());
        assertThat(leadsOfRowsSeenBy(shop.tenant(), SYSTEM_USER, "system")).hasSize(3);

        assertThat(asStaff(shop, staff(shop.tenant(), shop.mine(), "location", "accepted")))
                .isOne();
        for (UUID lead : List.of(shop.theirs(), shop.unassigned())) {
            assertThatThrownBy(() -> asStaff(shop, staff(shop.tenant(), lead, "location", "accepted")))
                    .rootCause()
                    .hasMessageContaining("row-level security");
        }
    }

    @Test
    void P9_anotherBusinessesFieldsAreNeverSeenOrWritten() {
        Shop shop = shop();
        Shop other = shop();
        asSystem(other, ai(other, "service", "'\"Car shoot\"'", "0.90", "accepted"));

        assertThat(leadsOfRowsSeenBy(shop.tenant(), SYSTEM_USER, "system")).isEmpty();
        assertThatThrownBy(() -> asAdmin(shop, staff(other.tenant(), other.mine(), "location", "accepted")))
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThatThrownBy(() -> asAdmin(shop, staff(shop.tenant(), other.mine(), "location", "accepted")))
                .as("its own tenant ID with another business's lead")
                .rootCause()
                .hasMessageContaining("lead_fields_lead_fk");
        assertThatThrownBy(() -> asSystem(
                        shop,
                        ai(shop, "service", "'\"Car shoot\"'", "0.90", "accepted")
                                .replace(
                                        shop.message().toString(),
                                        other.message().toString())))
                .rootCause()
                .hasMessageContaining("lead_fields_source_message_fk");
        assertThatThrownBy(() -> asSystem(
                        shop,
                        ai(shop, "service", "'\"Car shoot\"'", "0.90", "accepted")
                                .replace(
                                        shop.action().toString(), other.action().toString())))
                .rootCause()
                .hasMessageContaining("lead_fields_action_fk");
    }

    @Test
    void P10_withNoTenantContextNoFieldIsSeenOrWritten() {
        Shop shop = shop();
        asSystem(shop, ai(shop, "service", "'\"Car shoot\"'", "0.90", "accepted"));

        assertThat(app.<Long>withoutContext(jdbc -> jdbc.sql("select count(*) from northstar.lead_fields")
                        .query(Long.class)
                        .single()))
                .isZero();
        assertThatThrownBy(() ->
                        app.withoutContext(jdbc -> jdbc.sql(staff(shop.tenant(), shop.mine(), "location", "accepted"))
                                .update()))
                .rootCause()
                .hasMessageContaining("row-level security");
    }

    @Test
    void neitherAMemberNorTheAiWritesAValueInTheOthersName() {
        Shop shop = shop();
        String fromTheAi = ai(shop, "service", "'\"Car shoot\"'", "0.90", "accepted");
        assertThatThrownBy(() -> asAdmin(shop, fromTheAi)).rootCause().hasMessageContaining("row-level security");
        assertThatThrownBy(() -> asStaff(shop, fromTheAi)).rootCause().hasMessageContaining("row-level security");
        assertThatThrownBy(() -> asSystem(shop, staff(shop.tenant(), shop.mine(), "service", "accepted")))
                .rootCause()
                .hasMessageContaining("row-level security");
    }

    @Test
    void aRowIsNeverChangedOrDeletedAndItsTimeIsTheDatabases() {
        Shop shop = shop();
        asSystem(shop, ai(shop, "service", "'\"Car shoot\"'", "0.90", "accepted"));
        for (String statement : List.of(
                "update northstar.lead_fields set outcome = 'unclear'",
                "delete from northstar.lead_fields",
                "truncate northstar.lead_fields",
                "insert into northstar.lead_fields (tenant_id, lead_id, field, value, set_by, outcome, created_at)"
                        + " values ('" + shop.tenant() + "', '" + shop.mine()
                        + "', 'location', '\"Pune\"', 'staff', 'accepted', now())")) {
            for (String role : List.of("admin", "staff", "system")) {
                UUID user = switch (role) {
                    case "admin" -> shop.owner().userId();
                    case "staff" -> shop.staffUser();
                    default -> SYSTEM_USER;
                };
                assertThatThrownBy(() -> update(shop, user, role, statement))
                        .as(role + ": " + statement)
                        .rootCause()
                        .hasMessageContaining("permission denied");
            }
        }
    }

    @Test
    void P1_aTurnSetsAFieldOnce() {
        Shop shop = shop();
        asSystem(shop, ai(shop, "service", "'\"Car shoot\"'", "0.90", "accepted"));
        assertThatThrownBy(() -> asSystem(shop, ai(shop, "service", "'\"Bike shoot\"'", "0.95", "accepted")))
                .rootCause()
                .hasMessageContaining("lead_fields_one_per_turn");
        assertThat(asSystem(shop, ai(shop, "location", "'\"Pune\"'", "0.95", "accepted")))
                .isOne();
        // A member's rows have no action, so a field is theirs to set as often as they like.
        assertThat(asAdmin(shop, staff(shop.tenant(), shop.mine(), "service", "accepted")))
                .isOne();
        assertThat(asAdmin(shop, staff(shop.tenant(), shop.mine(), "service", "accepted")))
                .isOne();
    }

    @Test
    void aRowHasItsProvenanceAndItsFixedForms() {
        Shop shop = shop();
        String text = "'\"Car shoot\"'";
        assertThat(asSystem(shop, ai(shop, "requirements.car", text, "0.00", "unclear")))
                .isOne();
        assertThat(asSystem(shop, ai(shop, "budget", "'5000000'", "1.00", "staff_value_kept")))
                .isOne();
        String[][] refused = {
            {ai(shop, "score", "'80'", "0.90", "accepted"), "lead_fields_field_check"},
            {ai(shop, "requirements.", text, "0.90", "accepted"), "lead_fields_field_check"},
            {ai(shop, "requirements.Car", text, "0.90", "accepted"), "lead_fields_field_check"},
            {ai(shop, "service", "'{\"a\": 1}'", "0.90", "accepted"), "lead_fields_value_check"},
            {ai(shop, "service", "'null'", "0.90", "accepted"), "lead_fields_value_check"},
            {ai(shop, "service", "to_jsonb(repeat('x', 4100))", "0.90", "accepted"), "lead_fields_value_check"},
            {ai(shop, "service", text, "1.01", "accepted"), "lead_fields_confidence_check"},
            {ai(shop, "service", text, "-0.01", "accepted"), "lead_fields_confidence_check"},
            {ai(shop, "service", text, "0.90", "used"), "lead_fields_outcome_check"},
            {ai(shop, "service", text, "null", "accepted"), "lead_fields_provenance"},
            {
                ai(shop, "service", text, "0.90", "accepted").replace("'" + shop.message() + "'", "null"),
                "lead_fields_provenance"
            },
            {
                ai(shop, "service", text, "0.90", "accepted").replace("'" + shop.action() + "'", "null"),
                "lead_fields_provenance"
            },
            {
                ai(shop, "service", text, "0.90", "accepted").replace("gen_random_uuid()", "null"),
                "lead_fields_provenance"
            }
        };
        for (String[] each : refused) {
            assertThatThrownBy(() -> asSystem(shop, each[0]))
                    .as(each[0])
                    .rootCause()
                    .hasMessageContaining(each[1]);
        }
        assertThatThrownBy(() -> asAdmin(shop, staff(shop.tenant(), shop.mine(), "service", "unclear")))
                .as("a member's value is used as it is")
                .rootCause()
                .hasMessageContaining("lead_fields_provenance");
    }
}
