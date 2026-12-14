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
 * What the database itself holds about {@code ai_tool_calls} since step 4.2 (data-model.md sections 10, 12 and 13),
 * whatever path a write takes: admins and the system actor only, insert-only, one row per part of an attempt, a code
 * exactly when a part was not accepted, and names, stage keys and codes in their fixed forms.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class AiToolCallsSchemaTests {

    private static final UUID SYSTEM_USER = new UUID(0, 0);

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    AiToolCallsSchemaTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private record Shop(TestData.Member owner, UUID staffUser, UUID staffMembership, UUID lead, UUID action) {

        UUID tenant() {
            return owner.tenantId();
        }
    }

    /** A business with an admin, a staff member, a lead assigned to the staff member, and an action on it. */
    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staffMembership = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID lead = data.lead(owner.tenantId(), data.workflowVersion(owner.tenantId()), staffMembership);
        UUID action = admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                        values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day')
                        returning id""")
                .param("t", owner.tenantId())
                .param("lead", lead)
                .param("key", "ai-turn:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
        return new Shop(owner, staffUser, staffMembership, lead, action);
    }

    /** An insert of one part, with these values for part_index, kind, name, outcome and code (SQL literals). */
    private static String insert(Shop shop, int index, String kind, String name, String outcome, String code) {
        return "insert into northstar.ai_tool_calls (tenant_id, lead_id, action_id, attempt, part_index, kind, name,"
                + " stage, stage_entry_id, outcome, code, model, prompt_version) values ('" + shop.tenant() + "', '"
                + shop.lead() + "', '" + shop.action() + "', 1, " + index + ", '" + kind + "', '" + name
                + "', 'qualifying', gen_random_uuid(), '" + outcome + "', " + code + ", 'fake-model', 'v1')";
    }

    private int asSystem(Shop shop, String sql) {
        return app.as(
                shop.tenant(), SYSTEM_USER, "system", jdbc -> jdbc.sql(sql).update());
    }

    private int asAdmin(Shop shop, String sql) {
        return app.as(
                shop.tenant(),
                shop.owner().userId(),
                "admin",
                jdbc -> jdbc.sql(sql).update());
    }

    @Test
    void onlyAdminsAndTheSystemActorSeeAndWriteOneAndNoOneChangesIt() {
        Shop shop = shop();
        assertThatThrownBy(() -> app.run(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> jdbc.sql(insert(shop, 0, "field", "service", "accepted", "null"))
                                .update()))
                .as("staff write none, on their own lead")
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThat(asSystem(shop, insert(shop, 0, "field", "service", "accepted", "null")))
                .isOne();
        assertThat(asAdmin(shop, insert(shop, 1, "tool", "draft_quote", "refused", "'tool_not_offered'")))
                .isOne();
        assertThat(app.<Long>as(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> jdbc.sql("select count(*) from northstar.ai_tool_calls")
                                .query(Long.class)
                                .single()))
                .as("staff see none")
                .isZero();
        for (String statement : List.of(
                "update northstar.ai_tool_calls set outcome = 'accepted', code = null",
                "delete from northstar.ai_tool_calls",
                "truncate northstar.ai_tool_calls")) {
            for (String role : List.of("admin", "system")) {
                UUID user = role.equals("admin") ? shop.owner().userId() : SYSTEM_USER;
                assertThatThrownBy(() -> app.run(
                                shop.tenant(),
                                user,
                                role,
                                jdbc -> jdbc.sql(statement).update()))
                        .as(role + ": " + statement)
                        .rootCause()
                        .hasMessageContaining("permission denied");
            }
        }
        assertThat(asSystem(
                        shop,
                        insert(shop, 0, "field", "location", "accepted", "null")
                                + " on conflict (tenant_id, action_id, attempt, part_index) do nothing"))
                .as("P1: an attempt's part is recorded once")
                .isZero();
        assertThatThrownBy(() -> asSystem(shop, insert(shop, 0, "field", "location", "accepted", "null")))
                .rootCause()
                .hasMessageContaining("ai_tool_calls_one_per_part");
    }

    @Test
    void aPartHasACodeExactlyWhenItWasNotAcceptedAndFixedFormsThroughout() {
        Shop shop = shop();
        assertThat(asSystem(shop, insert(shop, 0, "field", "requirements.car", "discarded", "'turn_refused'")))
                .isOne();
        assertThat(asSystem(shop, insert(shop, 1, "escalation", "complaint", "accepted", "null")))
                .isOne();
        String[][] refused = {
            {"field", "service", "accepted", "'turn_refused'", "ai_tool_calls_code_when_not_accepted"},
            {"field", "service", "refused", "null", "ai_tool_calls_code_when_not_accepted"},
            {"field", "service", "discarded", "null", "ai_tool_calls_code_when_not_accepted"},
            {"field", "service", "refused", "'Not allowed'", "ai_tool_calls_code_check"},
            {"field", "Shoot date", "accepted", "null", "ai_tool_calls_name_check"},
            {"field", "requirements.", "accepted", "null", "ai_tool_calls_name_check"},
            {"reply", "reply", "accepted", "null", "ai_tool_calls_kind_check"},
            {"field", "service", "skipped", "'x'", "ai_tool_calls_outcome_check"}
        };
        int index = 2;
        for (String[] each : refused) {
            int part = index++;
            assertThatThrownBy(() -> asSystem(shop, insert(shop, part, each[0], each[1], each[2], each[3])))
                    .as(String.join(" ", each))
                    .rootCause()
                    .hasMessageContaining(each[4]);
        }
        Shop other = shop();
        assertThatThrownBy(() -> asSystem(
                        shop,
                        insert(shop, 9, "field", "service", "accepted", "null")
                                .replace(
                                        shop.action().toString(), other.action().toString())))
                .as("another business's action")
                .rootCause()
                .hasMessageContaining("ai_tool_calls_action_fk");
    }
}
