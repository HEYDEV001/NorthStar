package com.northstar.crm.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PlatformSwitch;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
import com.northstar.tenancy.MissingTenantContextException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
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
 * The business's automation switch through the API (step 3.8c, workflow-spec.md section 13) and the real login path,
 * against Postgres with RLS on: what each endpoint answers and records; staff see it and get 403 {@code admin_only}
 * for a change, with nothing changed; the Idempotency-Key (P21: required, and a repeat changes nothing again); a resume
 * releasing the business's held actions in its own transaction, and nothing while the platform's switch is paused
 * (step 3.8d), which both roles see as {@code platformPaused}; one business's switch never touching another's (P9);
 * and no tenant context (P10). What is held, and the sends, are {@code BusinessKillSwitchTests}' and
 * {@code HeldTimersTests}'.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class BusinessAutomationApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "business-automation-api-test";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final BusinessAutomation automation;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;

    BusinessAutomationApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired BusinessAutomation automation,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.automation = automation;
        this.postgres = postgres;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @AfterEach
    void platformRuns() {
        PlatformSwitch.reset(postgres);
    }

    @Test
    void anAdminPausesAndResumesAndBothRolesSeeTheSwitch() {
        Team team = team();
        UUID heldAction = heldAction(team.tenant());

        JsonNode running = json(get(team.staffUser()), 200);
        assertThat(running.get("paused").booleanValue()).isFalse();
        assertThat(running.get("pausedAt").isNull()).isTrue();
        assertThat(running.get("pausedBy").isNull()).isTrue();
        assertThat(running.get("platformPaused").booleanValue()).isFalse();

        JsonNode paused = json(post(team.ownerUser(), "pause", key()), 200);
        assertThat(paused.get("paused").booleanValue()).isTrue();
        assertThat(paused.get("pausedAt").stringValue()).endsWith("Z");
        assertThat(paused.get("pausedBy").stringValue())
                .isEqualTo(team.ownerMembership().toString());
        assertThat(paused.get("heldSends").intValue()).isOne();
        JsonNode seenByStaff = json(get(team.staffUser()), 200);
        assertThat(seenByStaff).isEqualTo(paused);

        JsonNode resumed = json(post(team.ownerUser(), "resume", key()), 200);

        assertThat(resumed.get("paused").booleanValue()).isFalse();
        assertThat(resumed.get("heldSends").intValue())
                .as("released by the resume")
                .isZero();
        assertThat(actionStatus(heldAction)).isEqualTo("pending");
        assertThat(audit(team))
                .containsExactly(
                        "business.automation_paused|running|paused|" + team.ownerUser() + "|" + team.tenant(),
                        "business.automation_resumed|paused|running|" + team.ownerUser() + "|" + team.tenant());
    }

    @Test
    void bothRolesSeeThePlatformsPauseAndAnAdminsResumeThenReleasesNothing() {
        Team team = team();
        UUID heldAction = heldAction(team.tenant());
        PlatformSwitch.set(postgres, true);

        JsonNode seenByStaff = json(get(team.staffUser()), 200);
        assertThat(seenByStaff.get("paused").booleanValue())
                .as("the business's own switch")
                .isFalse();
        assertThat(seenByStaff.get("platformPaused").booleanValue()).isTrue();
        assertThat(seenByStaff.get("heldSends").intValue()).isOne();

        json(post(team.ownerUser(), "pause", key()), 200);
        JsonNode resumed = json(post(team.ownerUser(), "resume", key()), 200);

        assertThat(resumed.get("paused").booleanValue()).isFalse();
        assertThat(resumed.get("platformPaused").booleanValue()).isTrue();
        assertThat(resumed.get("heldSends").intValue())
                .as("held by the platform: the resume released nothing")
                .isOne();
        assertThat(actionStatus(heldAction)).isEqualTo("paused");

        PlatformSwitch.set(postgres, false);
        assertThat(json(get(team.ownerUser()), 200).get("platformPaused").booleanValue())
                .isFalse();
    }

    @Test
    void staffMayNotPauseOrResumeAndAChangeNeedsAKey() {
        Team team = team();

        MvcTestResult staffPause = post(team.staffUser(), "pause", key());
        MvcTestResult staffResume = post(team.staffUser(), "resume", key());
        MvcTestResult noKey = post(team.ownerUser(), "pause", null);

        assertThat(staffPause).hasStatus(403);
        assertThat(code(staffPause)).isEqualTo("admin_only");
        assertThat(staffResume).hasStatus(403);
        assertThat(code(staffResume)).isEqualTo("admin_only");
        assertThat(noKey).hasStatus(400);
        assertThat(json(get(team.ownerUser()), 200).get("paused").booleanValue())
                .isFalse();
        assertThat(audit(team)).isEmpty();
    }

    @Test
    void P21_aRepeatChangesNothingAgainAndAnswersWithTheSwitchAsItIsThen() {
        Team team = team();
        String pauseKey = key();
        JsonNode first = json(post(team.ownerUser(), "pause", pauseKey), 200);

        JsonNode repeat = json(post(team.ownerUser(), "pause", pauseKey), 200);
        JsonNode another = json(post(team.ownerUser(), "pause", key()), 200);

        assertThat(repeat).isEqualTo(first);
        assertThat(another)
                .as("already paused: left as it is, its first pause kept")
                .isEqualTo(first);
        assertThat(audit(team)).hasSize(1);

        json(post(team.ownerUser(), "resume", key()), 200);
        JsonNode lateRepeat = json(post(team.ownerUser(), "pause", pauseKey), 200);
        assertThat(lateRepeat.get("paused").booleanValue())
                .as("the repeat pauses nothing again, and says how it is now")
                .isFalse();
        assertThat(audit(team)).hasSize(2);
    }

    @Test
    void P9_oneBusinesssSwitchNeverTouchesAnothers() {
        Team mine = team();
        Team theirs = team();
        UUID theirHeld = heldAction(theirs.tenant());
        json(post(theirs.ownerUser(), "pause", key()), 200);

        JsonNode myView = json(get(mine.ownerUser()), 200);
        json(post(mine.ownerUser(), "pause", key()), 200);
        json(post(mine.ownerUser(), "resume", key()), 200);

        assertThat(myView.get("paused").booleanValue()).isFalse();
        assertThat(myView.get("heldSends").intValue())
                .as("another business's held sends are not counted")
                .isZero();
        assertThat(json(get(theirs.ownerUser()), 200).get("paused").booleanValue())
                .isTrue();
        assertThat(actionStatus(theirHeld))
                .as("my resume releases nothing of theirs")
                .isEqualTo("paused");
        assertThat(audit(theirs)).hasSize(1);
    }

    @Test
    void P10_theSwitchNeedsATenantContext() {
        assertThatThrownBy(automation::state).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> automation.pause(key())).isInstanceOf(MissingTenantContextException.class);
    }

    // Helpers

    private record Team(UUID tenant, UUID ownerUser, UUID ownerMembership, UUID staffUser) {}

    private Team team() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        data.membership(owner.tenantId(), staffUser, "staff", "active");
        return new Team(owner.tenantId(), owner.userId(), owner.membershipId(), staffUser);
    }

    /** An internal test action held by a paused business, as a claim leaves one (its due time kept). */
    private UUID heldAction(UUID tenant) {
        return admin.sql("""
                        insert into northstar.actions
                          (tenant_id, type, status, idempotency_key, mode, next_attempt_at, last_error_class,
                           last_error_code)
                        values (:t, 'test.fake', 'paused', :key, 'automatic', now() - interval '1 minute', 'blocked',
                                'automation_held')
                        returning id""")
                .param("t", tenant)
                .param("key", "test:" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private String actionStatus(UUID action) {
        return admin.sql("select status from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    /** action|from|to|actor|target of the business's automation audit entries, oldest first. */
    private List<String> audit(Team team) {
        return admin.sql("""
                        select action || '|' || (metadata ->> 'from') || '|' || (metadata ->> 'to') || '|'
                               || actor_user_id || '|' || target_id
                        from northstar.audit_log
                        where tenant_id = :t and action like 'business.automation_%' order by created_at""").param("t", team.tenant()).query(String.class).list();
    }

    private MvcTestResult get(UUID user) {
        return mvc.get()
                .uri("/api/v1/business/automation")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .exchange();
    }

    private MvcTestResult post(UUID user, String change, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/business/automation/" + change)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID);
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).as(body(result)).hasStatus(status);
        return JSON.readTree(body(result));
    }

    private static String body(MvcTestResult result) {
        try {
            return result.getMvcResult().getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String code(MvcTestResult result) {
        return JSON.readTree(body(result)).get("code").stringValue();
    }
}
