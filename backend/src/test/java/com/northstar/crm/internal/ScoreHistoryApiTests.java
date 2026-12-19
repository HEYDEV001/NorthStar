package com.northstar.crm.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A lead's score history (step 4.8, workflow-spec.md section 11, The score dashboard), through the real login path
 * against Postgres with RLS on: the lead's AI scores newest first by pages, each its ID, score, band, reasons and time and
 * never its model or prompt version; a cursor only for its own lead; who may read which lead's (P9, P11).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ScoreHistoryApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;

    ScoreHistoryApiTests(
            @Autowired MockMvcTester mvc, @Autowired TestTokens tokens, @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with an admin and two staff members, each with a lead of their own. */
    private record Team(UUID tenant, UUID adminUser, UUID staffUser, UUID lead, UUID colleaguesLead) {}

    private Team team() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID version = data.workflowVersion(tenant);
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        UUID colleague = data.membership(tenant, data.user(), "staff", "active");
        return new Team(
                tenant,
                owner.userId(),
                staffUser,
                data.lead(tenant, version, staff),
                data.lead(tenant, version, colleague));
    }

    @Test
    void aLeadsScoresAreListedNewestFirstByPagesWithoutTheirModelOrPrompt() {
        Team team = team();
        Instant start = Instant.parse("2026-12-10T10:00:00Z");
        UUID first = score(team.tenant(), team.lead(), 40, "cold", "[\"vague_needs\"]", start);
        UUID second =
                score(team.tenant(), team.lead(), 62, "warm", "[\"engaged\", \"clear_needs\"]", start.plusSeconds(60));
        UUID third = score(
                team.tenant(), team.lead(), 88, "hot", "[\"ready_to_book\", \"clear_needs\"]", start.plusSeconds(120));
        score(team.tenant(), team.colleaguesLead(), 10, "cold", "[\"just_browsing\"]", start.plusSeconds(180));

        JsonNode page = json(get(team.staffUser(), "/api/v1/leads/" + team.lead() + "/score-history?limit=2"), 200);

        assertThat(ids(page)).containsExactly(third, second);
        JsonNode newest = page.get("items").get(0);
        assertThat(fields(newest)).containsExactly("id", "score", "band", "reasons", "createdAt");
        assertThat(newest.get("score").intValue()).isEqualTo(88);
        assertThat(newest.get("band").stringValue()).isEqualTo("hot");
        assertThat(newest.get("reasons").toString()).isEqualTo("[\"ready_to_book\",\"clear_needs\"]");
        assertThat(newest.get("createdAt").stringValue()).isEqualTo("2026-12-10T10:02:00Z");
        assertThat(fields(page)).containsExactly("items", "nextCursor");
        assertThat(body(get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/score-history")))
                .doesNotContain("fake-model", "scoring/1", "model", "prompt");

        String cursor = page.get("nextCursor").stringValue();
        JsonNode last = json(
                get(team.staffUser(), "/api/v1/leads/" + team.lead() + "/score-history?limit=2&cursor=" + cursor), 200);
        assertThat(ids(last)).containsExactly(first);
        assertThat(last.get("nextCursor").isNull()).isTrue();
    }

    @Test
    void aLeadNeverScoredHasAnEmptyHistoryAndALimitOutOfRangeOrAnotherLeadsCursorIsRefused() {
        Team team = team();
        JsonNode empty = json(get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/score-history"), 200);
        assertThat(empty.get("items").size()).isZero();
        assertThat(empty.get("nextCursor").isNull()).isTrue();

        assertThat(get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/score-history?limit=0"))
                .hasStatus(400);
        assertThat(get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/score-history?limit=101"))
                .hasStatus(400);

        Instant at = Instant.parse("2026-12-11T10:00:00Z");
        score(team.tenant(), team.colleaguesLead(), 50, "warm", "[\"engaged\"]", at);
        score(team.tenant(), team.colleaguesLead(), 51, "warm", "[\"engaged\"]", at.plusSeconds(1));
        String othersCursor = json(
                        get(team.adminUser(), "/api/v1/leads/" + team.colleaguesLead() + "/score-history?limit=1"), 200)
                .get("nextCursor")
                .stringValue();
        MvcTestResult refused =
                get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/score-history?cursor=" + othersCursor);
        assertThat(refused).hasStatus(400);
        assertThat(json(refused).get("code").stringValue()).isEqualTo("invalid_cursor");
    }

    @Test
    void P11_aStaffMemberReadsTheScoresOfTheirOwnLeadsOnlyAndAnAdminEveryLeads() {
        Team team = team();
        score(team.tenant(), team.colleaguesLead(), 77, "hot", "[\"clear_needs\"]", Instant.now());

        MvcTestResult refused = get(team.staffUser(), "/api/v1/leads/" + team.colleaguesLead() + "/score-history");
        assertThat(refused).hasStatus(404);
        assertThat(json(refused).get("code").stringValue()).isEqualTo("not_found");
        assertThat(json(get(team.adminUser(), "/api/v1/leads/" + team.colleaguesLead() + "/score-history"), 200)
                        .get("items")
                        .size())
                .isEqualTo(1);
    }

    @Test
    void P9_anotherBusinessesLeadsScoresAreTheSame404AsALeadThatDoesNotExist() {
        Team mine = team();
        Team theirs = team();
        score(theirs.tenant(), theirs.lead(), 90, "hot", "[\"ready_to_book\"]", Instant.now());

        MvcTestResult other = get(mine.adminUser(), "/api/v1/leads/" + theirs.lead() + "/score-history");
        MvcTestResult missing = get(mine.adminUser(), "/api/v1/leads/" + UUID.randomUUID() + "/score-history");

        assertThat(other).hasStatus(404);
        assertThat(missing).hasStatus(404);
        assertThat(json(other).get("code").stringValue())
                .isEqualTo(json(missing).get("code").stringValue());
        assertThat(body(other)).doesNotContain("ready_to_book");
    }

    @Test
    void aDeletedLeadsScoresAreGoneWithIt() {
        Team team = team();
        score(team.tenant(), team.lead(), 70, "warm", "[\"engaged\"]", Instant.now());
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", team.lead())
                .update();

        assertThat(get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/score-history"))
                .hasStatus(404);
    }

    /** A history row of the lead, by a fake action of its own, written as the table owner at the given time. */
    private UUID score(UUID tenant, UUID lead, int score, String band, String reasons, Instant at) {
        UUID action = admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                        values (:t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day')
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "ai.score:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
        return admin.sql("""
                        insert into northstar.lead_score_history
                          (tenant_id, lead_id, score, band, reasons, model, prompt_version, stage_entry_id, action_id,
                           created_at)
                        values (:t, :lead, :score, :band, cast(:reasons as jsonb), 'fake-model', 'scoring/1',
                                gen_random_uuid(), :action, cast(:at as timestamptz))
                        returning id""")
                .param("t", tenant)
                .param("lead", lead)
                .param("score", score)
                .param("band", band)
                .param("reasons", reasons)
                .param("action", action)
                .param("at", at.toString())
                .query(UUID.class)
                .single();
    }

    private static List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        for (JsonNode item : page.get("items"))
            ids.add(UUID.fromString(item.get("id").stringValue()));
        return ids;
    }

    private static List<String> fields(JsonNode node) {
        return new ArrayList<>(node.propertyNames());
    }

    private MvcTestResult get(UUID user, String uri) {
        return mvc.get()
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, "score-history-api-test")
                .exchange();
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).hasStatus(status);
        return json(result);
    }

    private static JsonNode json(MvcTestResult result) {
        return JSON.readTree(body(result));
    }

    private static String body(MvcTestResult result) {
        try {
            return result.getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
