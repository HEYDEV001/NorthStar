package com.northstar.reporting.internal;

import static com.northstar.reporting.internal.ScoreDashboardApiTests.sql;
import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.AppUserDatabase;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The score dashboard's queries use their indexes (step 4.8, data-model.md section 13; workflow-spec.md section 11, The
 * score dashboard): each query as its service runs it, explained as {@code app_user} in a tenant's scope with RLS on,
 * for an admin and for a staff member (whose RLS policies add their own conditions). Sequential scans are turned off
 * for the explain: the test database is small and shared by every test, so the planner could read a whole table
 * whatever its indexes; the question asked is which index the query uses when it uses one.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ScoreDashboardPlanTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String READS = "com.northstar.workflow.internal.LeadScoreReadsService";
    private static final String MESSAGES = "com.northstar.contacts.internal.ContactMessagesService";

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    ScoreDashboardPlanTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business's admin and staff member, and a lead of the staff member's. */
    private record Shop(UUID tenant, UUID adminUser, UUID staffUser, UUID staff, UUID version, UUID lead) {}

    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID version = data.workflowVersion(owner.tenantId());
        return new Shop(
                owner.tenantId(),
                owner.userId(),
                staffUser,
                staff,
                version,
                data.lead(owner.tenantId(), version, staff));
    }

    @Test
    void theRangesCountsReadLeadsByTheScoreDashboardIndex() throws Exception {
        Shop shop = shop();
        history(shop, 2000);
        String summary = sql(READS, "SUMMARY");
        OffsetDateTime until = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime from = until.minusDays(30);

        for (Caller caller : callers(shop)) {
            Plan plan = explain(shop, caller, summary, shop.tenant(), from, until, shop.tenant(), from, until);
            assertThat(plan.indexes()).as(caller.role() + " " + plan).contains("leads_score_dashboard");
            assertThat(plan.seqScans()).as(caller.role() + " " + plan).doesNotContain("leads");
        }
    }

    /**
     * A business's history as the range's counts meet it in use: this many leads of the staff member's, of every origin
     * and band, created over about two years, then fresh statistics, so a range is a small part of the business's leads.
     * Postgres 17 skips no index column it is not given, so the query names each band (and then no band) to bound the
     * scan by all of the index's three columns; read without the band, every index of {@code leads} that starts with the
     * tenant cost the same, and the planner took another.
     */
    private void history(Shop shop, int leads) {
        admin.sql("""
                        with contacts as (
                          insert into northstar.contacts (tenant_id, normalized_phone)
                          select :t, '+9180' || lpad(g::text, 8, '0') from generate_series(1, :n) g
                          returning id)
                        insert into northstar.leads
                          (tenant_id, contact_id, workflow_version_id, stage, origin, band, score,
                           assigned_membership_id, created_at)
                        select :t, c.id, :v, 'qualifying', (array['meta_ad', 'chat_link', 'direct', 'manual'])[1 + n % 4],
                               (array['hot', 'warm', 'cold', null])[1 + n % 4],
                               case when n % 4 < 3 then (n * 7) % 101 end, :staff,
                               now() - n * interval '9 hours'
                        from (select id, row_number() over () as n from contacts) c""")
                .param("t", shop.tenant())
                .param("n", leads)
                .param("v", shop.version())
                .param("staff", shop.staff())
                .update();
        admin.sql("analyze northstar.leads").update();
    }

    @Test
    void theHotLeadsReadLeadsByTheScoreDashboardIndexAndCallsByTheNotesIndex() throws Exception {
        Shop shop = shop();
        String hot = sql(READS, "HOT_WITHOUT_CALL");

        for (Caller caller : callers(shop)) {
            Plan plan = explain(shop, caller, hot, shop.tenant(), shop.tenant());
            assertThat(plan.indexes())
                    .as(caller.role() + " " + plan)
                    .contains("leads_score_dashboard", "notes_by_lead");
            assertThat(plan.seqScans()).as(caller.role() + " " + plan).doesNotContain("leads", "notes");
        }
    }

    @Test
    void aMembersMessagesAreFoundByTheirPartialIndex() throws Exception {
        Shop shop = shop();
        String written = sql(MESSAGES, "MEMBER_MESSAGE_SINCE");
        String[] conversations = {
            UUID.randomUUID().toString(), UUID.randomUUID().toString()
        };
        String[] since = {"2026-12-01T10:00:00Z", "2026-12-02T10:00:00.123456Z"};

        for (Caller caller : callers(shop)) {
            Plan plan = explain(shop, caller, written, conversations, since, shop.tenant());
            assertThat(plan.indexes()).as(caller.role() + " " + plan).contains("messages_staff_by_conversation");
            assertThat(plan.seqScans()).as(caller.role() + " " + plan).doesNotContain("messages");
        }
    }

    @Test
    void aLeadsScoreHistoryIsPagedByItsIndex() throws Exception {
        Shop shop = shop();
        String history = sql(READS, "HISTORY");
        OffsetDateTime after = OffsetDateTime.ofInstant(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

        for (Caller caller : callers(shop)) {
            Plan first = explain(shop, caller, history, shop.tenant(), shop.lead(), null, null, null, 51);
            Plan next = explain(shop, caller, history, shop.tenant(), shop.lead(), after, after, UUID.randomUUID(), 51);
            assertThat(first.indexes()).as(caller.role() + " " + first).contains("lead_score_history_by_lead");
            assertThat(next.indexes()).as(caller.role() + " " + next).contains("lead_score_history_by_lead");
            assertThat(first.seqScans()).as(caller.role() + " " + first).doesNotContain("lead_score_history");
            assertThat(next.seqScans()).as(caller.role() + " " + next).doesNotContain("lead_score_history");
        }
    }

    private record Caller(UUID user, String role) {}

    private static List<Caller> callers(Shop shop) {
        return List.of(new Caller(shop.adminUser(), "admin"), new Caller(shop.staffUser(), "staff"));
    }

    /** The indexes a plan reads and the tables it scans whole. */
    private record Plan(List<String> indexes, List<String> seqScans, String json) {

        @Override
        public String toString() {
            return json;
        }
    }

    private Plan explain(Shop shop, Caller caller, String sql, Object... params) {
        String json = app.as(shop.tenant(), caller.user(), caller.role(), db -> {
            db.sql("set local enable_seqscan = off").update();
            JdbcClient.StatementSpec statement = db.sql("explain (format json) " + sql);
            for (Object param : params) statement = statement.param(param);
            return statement.query(String.class).single();
        });
        Plan plan = new Plan(new ArrayList<>(), new ArrayList<>(), json);
        collect(JSON.readTree(json).get(0).get("Plan"), plan);
        return plan;
    }

    private static void collect(JsonNode node, Plan plan) {
        if (node.has("Index Name")) plan.indexes().add(node.get("Index Name").stringValue());
        if (node.has("Node Type")
                && "Seq Scan".equals(node.get("Node Type").stringValue())
                && node.has("Relation Name")) {
            plan.seqScans().add(node.get("Relation Name").stringValue());
        }
        if (node.has("Plans")) {
            for (JsonNode child : node.get("Plans")) collect(child, plan);
        }
    }
}
