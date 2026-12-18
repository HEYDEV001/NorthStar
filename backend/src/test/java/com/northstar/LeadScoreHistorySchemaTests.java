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
 * What the database itself holds about {@code lead_score_history} since step 4.6b (data-model.md sections 6, 12 and 13),
 * whatever path a write takes: staff only the rows of their assigned leads, a score only from the system actor,
 * insert-only, one score per action, and every row's fixed forms (a score 0 to 100, a band of hot, warm or cold, and 1
 * to 5 reasons from the fixed list).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LeadScoreHistorySchemaTests {

    private static final UUID SYSTEM_USER = new UUID(0, 0);

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    LeadScoreHistorySchemaTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with an admin and a staff member, whose lead is mine; theirs is a colleague's. */
    private record Shop(TestData.Member owner, UUID staffUser, UUID mine, UUID theirs, UUID unassigned) {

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
        return new Shop(
                owner,
                staffUser,
                data.lead(tenant, version, staff),
                data.lead(tenant, version, colleague),
                data.lead(tenant, version, null));
    }

    private UUID action(UUID tenant, UUID lead) {
        return admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                        values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day')
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "ai.score:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    /** A score of the lead by this action, as SQL; score, band and reasons as SQL literals. */
    private static String score(UUID tenant, UUID lead, UUID action, String score, String band, String reasons) {
        return "insert into northstar.lead_score_history (tenant_id, lead_id, score, band, reasons, model,"
                + " prompt_version, stage_entry_id, action_id) values ('" + tenant + "', '" + lead + "', " + score
                + ", " + band + ", " + reasons + ", 'fake-model', 'scoring/1', gen_random_uuid(), '" + action + "')";
    }

    private String score(UUID tenant, UUID lead) {
        return score(tenant, lead, action(tenant, lead), "80", "'hot'", "'[\"clear_needs\"]'");
    }

    private int asSystem(UUID tenant, String sql) {
        return update(tenant, SYSTEM_USER, "system", sql);
    }

    private int update(UUID tenant, UUID user, String role, String sql) {
        return app.as(tenant, user, role, jdbc -> jdbc.sql(sql).update());
    }

    private List<UUID> leadsOfRowsSeenBy(UUID tenant, UUID user, String role) {
        return app.as(
                tenant,
                user,
                role,
                jdbc -> jdbc.sql("select lead_id from northstar.lead_score_history")
                        .query(UUID.class)
                        .list());
    }

    @Test
    void P11_staffSeeOnlyTheScoresOfTheirAssignedLeads() {
        Shop shop = shop();
        for (UUID lead : List.of(shop.mine(), shop.theirs(), shop.unassigned())) {
            asSystem(shop.tenant(), score(shop.tenant(), lead));
        }

        assertThat(leadsOfRowsSeenBy(shop.tenant(), shop.staffUser(), "staff")).containsExactly(shop.mine());
        assertThat(leadsOfRowsSeenBy(shop.tenant(), shop.owner().userId(), "admin"))
                .containsExactlyInAnyOrder(shop.mine(), shop.theirs(), shop.unassigned());
        assertThat(leadsOfRowsSeenBy(shop.tenant(), SYSTEM_USER, "system")).hasSize(3);
    }

    @Test
    void onlyTheSystemActorScoresALead() {
        Shop shop = shop();
        String byAMember = score(shop.tenant(), shop.mine());
        assertThatThrownBy(() -> update(shop.tenant(), shop.owner().userId(), "admin", byAMember))
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThatThrownBy(() -> update(shop.tenant(), shop.staffUser(), "staff", byAMember))
                .as("not even on their own lead")
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThat(asSystem(shop.tenant(), byAMember)).isOne();
    }

    @Test
    void P9_anotherBusinessesScoresAreNeverSeenOrWritten() {
        Shop shop = shop();
        Shop other = shop();
        asSystem(other.tenant(), score(other.tenant(), other.mine()));

        assertThat(leadsOfRowsSeenBy(shop.tenant(), SYSTEM_USER, "system")).isEmpty();
        assertThatThrownBy(() -> asSystem(shop.tenant(), score(other.tenant(), other.mine())))
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThatThrownBy(() -> asSystem(
                        shop.tenant(),
                        score(
                                shop.tenant(),
                                other.mine(),
                                action(shop.tenant(), shop.mine()),
                                "80",
                                "'hot'",
                                "'[\"clear_needs\"]'")))
                .as("its own tenant ID with another business's lead")
                .rootCause()
                .hasMessageContaining("lead_score_history_lead_fk");
        assertThatThrownBy(() -> asSystem(
                        shop.tenant(),
                        score(
                                shop.tenant(),
                                shop.mine(),
                                action(other.tenant(), other.mine()),
                                "80",
                                "'hot'",
                                "'[\"clear_needs\"]'")))
                .rootCause()
                .hasMessageContaining("lead_score_history_action_fk");
    }

    @Test
    void P10_withNoTenantContextNoScoreIsSeenOrWritten() {
        Shop shop = shop();
        asSystem(shop.tenant(), score(shop.tenant(), shop.mine()));

        assertThat(app.<Long>withoutContext(jdbc -> jdbc.sql("select count(*) from northstar.lead_score_history")
                        .query(Long.class)
                        .single()))
                .isZero();
        String sql = score(shop.tenant(), shop.mine());
        assertThatThrownBy(() -> app.withoutContext(jdbc -> jdbc.sql(sql).update()))
                .rootCause()
                .hasMessageContaining("row-level security");
    }

    @Test
    void aScoreIsNeverChangedOrDeletedAndItsTimeIsTheDatabases() {
        Shop shop = shop();
        asSystem(shop.tenant(), score(shop.tenant(), shop.mine()));
        for (String statement : List.of(
                "update northstar.lead_score_history set score = 10",
                "delete from northstar.lead_score_history",
                "truncate northstar.lead_score_history",
                score(shop.tenant(), shop.mine())
                        .replace("action_id)", "action_id, created_at)")
                        .replaceFirst("'\\)$", "', now())"))) {
            for (String role : List.of("admin", "staff", "system")) {
                UUID user = switch (role) {
                    case "admin" -> shop.owner().userId();
                    case "staff" -> shop.staffUser();
                    default -> SYSTEM_USER;
                };
                assertThatThrownBy(() -> update(shop.tenant(), user, role, statement))
                        .as(role + ": " + statement)
                        .rootCause()
                        .hasMessageContaining("permission denied");
            }
        }
    }

    @Test
    void P1_anActionScoresALeadOnce() {
        Shop shop = shop();
        UUID action = action(shop.tenant(), shop.mine());
        String first = score(shop.tenant(), shop.mine(), action, "80", "'hot'", "'[\"clear_needs\"]'");
        assertThat(asSystem(shop.tenant(), first)).isOne();
        assertThatThrownBy(() -> asSystem(
                        shop.tenant(), score(shop.tenant(), shop.mine(), action, "20", "'cold'", "'[\"disengaged\"]'")))
                .rootCause()
                .hasMessageContaining("lead_score_history_one_per_action");
        assertThat(asSystem(shop.tenant(), score(shop.tenant(), shop.mine())))
                .as("another action scores it again")
                .isOne();
    }

    @Test
    void aScoreHasItsFixedForms() {
        Shop shop = shop();
        UUID tenant = shop.tenant();
        UUID lead = shop.mine();
        assertThat(asSystem(
                        tenant,
                        score(
                                tenant,
                                lead,
                                action(tenant, lead),
                                "0",
                                "'cold'",
                                "'[\"not_a_real_enquiry\", \"suspicious_content\", \"disengaged\", \"vague_needs\","
                                        + " \"just_browsing\"]'")))
                .isOne();
        assertThat(asSystem(tenant, score(tenant, lead, action(tenant, lead), "100", "'hot'", "'[\"engaged\"]'")))
                .isOne();
        String[][] refused = {
            {"101", "'hot'", "'[\"engaged\"]'", "lead_score_history_score_check"},
            {"-1", "'cold'", "'[\"engaged\"]'", "lead_score_history_score_check"},
            {"50", "'junk'", "'[\"engaged\"]'", "lead_score_history_band_check"},
            {"50", "'warm'", "'[]'", "lead_score_history_reasons_check"},
            {"50", "'warm'", "'\"engaged\"'", "lead_score_history_reasons_check"},
            {"50", "'warm'", "'[\"the model's own words\"]'".replace("'s", "''s"), "lead_score_history_reasons_check"},
            {"50", "'warm'", "'[1]'", "lead_score_history_reasons_check"},
            {"50", "'warm'", "'[[\"engaged\"]]'", "lead_score_history_reasons_check"},
            {
                "50",
                "'warm'",
                "'[\"engaged\", \"clear_needs\", \"vague_needs\", \"ready_to_book\", \"just_browsing\", \"disengaged\"]'",
                "lead_score_history_reasons_check"
            }
        };
        for (String[] each : refused) {
            String sql = score(tenant, lead, action(tenant, lead), each[0], each[1], each[2]);
            assertThatThrownBy(() -> asSystem(tenant, sql)).as(sql).rootCause().hasMessageContaining(each[3]);
        }
        String noPromptVersion = score(tenant, lead, action(tenant, lead), "50", "'warm'", "'[\"engaged\"]'")
                .replace("'scoring/1'", "'free text'");
        assertThatThrownBy(() -> asSystem(tenant, noPromptVersion))
                .rootCause()
                .hasMessageContaining("lead_score_history_prompt_version_check");
    }
}
