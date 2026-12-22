package com.northstar.integrations.internal;

import static com.northstar.integrations.internal.GoogleConnectDriver.JSON;
import static com.northstar.integrations.internal.GoogleConnectDriver.body;
import static com.northstar.integrations.internal.GoogleConnectDriver.code;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.workflow.internal.ExecuteActionHandler;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;

/**
 * Connecting a Google calendar through the API (step 6.2a; integration-specs.md section 4), through the real login path
 * against Postgres with RLS on, and the worker's connect action as the worker runs it, with Google faked: what Google is
 * asked for (the two scopes only, PKCE, the configured redirect URL), a member's own calendar and the business's (admins
 * only), a replayed, expired, replaced or someone else's state (one 404), a calendar already connected, malformed
 * bodies, staff (P11), another business (P9), and no tenant context or login (P10).
 */
@SpringBootTest(properties = {GoogleTestContext.PROVIDER, GoogleTestContext.CLIENT_ID, GoogleTestContext.REDIRECT})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, GoogleTestContext.class})
@ExtendWith(OutputCaptureExtension.class)
class GoogleConnectApiTests {

    private final MockMvcTester mvc;
    private final GoogleConnectDriver driver;
    private final GoogleConnect connect;
    private final FakeGoogleCalendars google;
    private final CredentialStore credentials;
    private final TestData data;
    private final JdbcClient admin;

    GoogleConnectApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired GoogleConnect connect,
            @Autowired FakeGoogleCalendars google,
            @Autowired CredentialStore credentials,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.driver = new GoogleConnectDriver(mvc, tokens, executeAction, postgres);
        this.connect = connect;
        this.google = google;
        this.credentials = credentials;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void aMemberConnectsTheirOwnCalendarAndOnlyTheWorkerExchangesTheCode(CapturedOutput output) {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");

        GoogleConnectDriver.Started started = driver.start(staffUser, "me");
        assertThat(started.url()).startsWith("https://accounts.google.com/o/oauth2/v2/auth?");
        assertThat(started.query())
                .containsOnlyKeys(
                        "response_type",
                        "client_id",
                        "redirect_uri",
                        "scope",
                        "state",
                        "code_challenge",
                        "code_challenge_method",
                        "access_type",
                        "prompt",
                        "include_granted_scopes")
                .containsEntry("response_type", "code")
                .containsEntry("client_id", "1234567890-northstar-test.apps.googleusercontent.com")
                .containsEntry("redirect_uri", GoogleTestContext.REDIRECT_URI)
                .containsEntry(
                        "scope",
                        "https://www.googleapis.com/auth/calendar.freebusy"
                                + " https://www.googleapis.com/auth/calendar.app.created")
                .containsEntry("code_challenge_method", "S256")
                .containsEntry("access_type", "offline")
                .containsEntry("prompt", "consent")
                .containsEntry("include_granted_scopes", "false");
        assertThat(started.state()).matches("[A-Za-z0-9_-]{43}");

        GoogleConnectDriver.Row row = driver.row(started.attemptId());
        assertThat(row.tenantId()).isEqualTo(owner.tenantId());
        assertThat(row.membershipId()).isEqualTo(staff);
        assertThat(row.targetMembershipId()).as("their own calendar").isEqualTo(staff);
        assertThat(row.status()).isEqualTo("started");
        assertThat(row.stateHash())
                .as("only the state's hash is stored")
                .isEqualTo(OAuthValues.sha256Hex(started.state()));
        assertThat(row.verifier()).matches("[A-Za-z0-9_-]{43}");
        assertThat(started.query().get("code_challenge"))
                .as("the S256 challenge of the stored verifier, which never leaves Northstar")
                .isEqualTo(OAuthValues.challenge(row.verifier()));
        assertThat(started.body()).doesNotContain(row.verifier());

        String code = GoogleConnectDriver.code();
        MvcTestResult completed = driver.complete(staffUser, started.state(), code);
        assertThat(completed).hasStatus(202);
        JsonNode answer = JSON.readTree(body(completed));
        assertThat(answer.get("attemptId").stringValue())
                .isEqualTo(started.attemptId().toString());
        assertThat(answer.get("status").stringValue()).isEqualTo("code_received");
        assertThat(body(completed)).doesNotContain(code);

        GoogleConnectDriver.Row waiting = driver.row(started.attemptId());
        assertThat(waiting.status()).isEqualTo("code_received");
        assertThat(waiting.code()).as("the code waits for the worker").isEqualTo(code);
        assertThat(waiting.codeExpiresInTenMinutes())
                .as("for 10 minutes, set by the database")
                .isTrue();
        assertThat(google.exchanged(code)).as("the API never calls Google").isEmpty();
        assertThat(driver.action(waiting.actionId()))
                .containsEntry("payload", "{\"attemptId\": \"" + started.attemptId() + "\"}");

        driver.run(owner.tenantId(), started.attemptId());

        GoogleConnectDriver.Row done = driver.row(started.attemptId());
        assertThat(done.status()).isEqualTo("connected");
        assertThat(done.code()).as("cleared on use").isNull();
        assertThat(done.verifier()).as("cleared on use").isNull();
        assertThat(google.exchanged(code))
                .as("exchanged once, with the verifier, in the attempt's own tenant")
                .containsExactly(new FakeGoogleCalendars.Exchanged(code, row.verifier(), owner.tenantId()));
        assertThat(driver.action(waiting.actionId())).containsEntry("status", "succeeded");
        assertThat(driver.connections(owner.tenantId(), staff)).isEqualTo(1);
        UUID credentialId = admin.sql("select credential_id from northstar.calendar_connections where id = :id")
                .param("id", done.connectionId())
                .query(UUID.class)
                .single();
        assertThat(credentialId).isEqualTo(GoogleConnectHandler.credentialIdFor(waiting.actionId()));
        String stored = SystemScope.call(owner.tenantId(), () -> {
            try (Secret secret = credentials.read(credentialId).orElseThrow()) {
                return secret.utf8();
            }
        });
        assertThat(stored)
                .as("the refresh token, through the credential store")
                .isEqualTo(FakeGoogleCalendars.refreshTokenFor(code));
        assertThat(admin.sql("select encrypted_secret from secrets.integration_credentials where id = :id")
                        .param("id", credentialId)
                        .query(byte[].class)
                        .single())
                .as("encrypted")
                .asString()
                .doesNotContain(FakeGoogleCalendars.refreshTokenFor(code));

        JsonNode attempt = JSON.readTree(
                body(driver.get(staffUser, "/api/v1/calendar-connections/connect-attempts/" + started.attemptId())));
        assertThat(attempt.propertyNames())
                .containsExactly("attemptId", "target", "status", "resultCode", "connectionId", "createdAt");
        assertThat(attempt.get("target").stringValue()).isEqualTo("member");
        assertThat(attempt.get("status").stringValue()).isEqualTo("connected");
        assertThat(attempt.get("connectionId").stringValue())
                .isEqualTo(done.connectionId().toString());
        JsonNode mine = JSON.readTree(body(driver.get(staffUser, "/api/v1/calendar-connections/me")));
        assertThat(mine.propertyNames())
                .containsExactly("target", "status", "connectionId", "lastSyncedAt", "lastErrorCode", "lastErrorAt");
        assertThat(mine.get("status").stringValue()).isEqualTo("connected");
        assertThat(audit(owner.tenantId(), GoogleConnect.REQUESTED)).containsExactly(started.attemptId());
        assertThat(audit(owner.tenantId(), GoogleConnectHandler.CONNECTED)).containsExactly(done.connectionId());
        assertThat(output.getAll())
                .contains("google_connect.started attempt_id=" + started.attemptId() + " target=member")
                .contains("google_connect.code_received attempt_id=" + started.attemptId())
                .contains("google_connect.connected attempt_id=" + started.attemptId());
    }

    @Test
    void onlyAnAdminConnectsOrReadsTheBusinesssCalendar() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        data.membership(owner.tenantId(), staffUser, "staff", "active");

        MvcTestResult refused = driver.startRequest(staffUser, "business");
        assertThat(refused).hasStatus(403);
        assertThat(code(refused)).isEqualTo("admin_only");
        MvcTestResult unread = driver.get(staffUser, "/api/v1/calendar-connections/business");
        assertThat(unread).hasStatus(403);
        assertThat(code(unread)).isEqualTo("admin_only");
        assertThat(attempts(owner.tenantId())).isZero();

        JsonNode before = JSON.readTree(body(driver.get(owner.userId(), "/api/v1/calendar-connections/business")));
        assertThat(before.get("status").stringValue()).isEqualTo("not_connected");
        assertThat(before.get("connectionId").isNull()).isTrue();

        GoogleConnectDriver.Started started = driver.start(owner.userId(), "business");
        assertThat(driver.row(started.attemptId()).targetMembershipId())
                .as("the business's calendar")
                .isNull();
        driver.completed(owner.userId(), started.state(), GoogleConnectDriver.code());
        driver.run(owner.tenantId(), started.attemptId());

        assertThat(driver.row(started.attemptId()).status()).isEqualTo("connected");
        assertThat(driver.connections(owner.tenantId(), null)).isEqualTo(1);
        assertThat(driver.connections(owner.tenantId(), owner.membershipId()))
                .as("not the admin's own")
                .isZero();
        JsonNode business = JSON.readTree(body(driver.get(owner.userId(), "/api/v1/calendar-connections/business")));
        assertThat(business.get("target").stringValue()).isEqualTo("business");
        assertThat(business.get("status").stringValue()).isEqualTo("connected");
        JsonNode attempt = JSON.readTree(body(
                driver.get(owner.userId(), "/api/v1/calendar-connections/connect-attempts/" + started.attemptId())));
        assertThat(attempt.get("target").stringValue()).isEqualTo("business");
        JsonNode own = JSON.readTree(body(driver.get(owner.userId(), "/api/v1/calendar-connections/me")));
        assertThat(own.get("status").stringValue())
                .as("the admin's own calendar is another")
                .isEqualTo("not_connected");
    }

    @Test
    void aReplayedStateIsRefusedAndChangesNothing() {
        TestData.Member owner = data.member("admin");
        GoogleConnectDriver.Started started = driver.start(owner.userId(), "me");
        String code = GoogleConnectDriver.code();
        driver.completed(owner.userId(), started.state(), code);
        UUID action = driver.row(started.attemptId()).actionId();

        for (String replayed : List.of(code, GoogleConnectDriver.code())) {
            MvcTestResult again = driver.complete(owner.userId(), started.state(), replayed);
            assertThat(again).as("before the worker ran").hasStatus(404);
            assertThat(code(again)).isEqualTo("not_found");
        }
        assertThat(driver.row(started.attemptId()).code())
                .as("the first code stays")
                .isEqualTo(code);

        driver.run(owner.tenantId(), started.attemptId());
        MvcTestResult afterwards = driver.complete(owner.userId(), started.state(), GoogleConnectDriver.code());
        assertThat(afterwards).as("after the worker ran").hasStatus(404);
        assertThat(actions(owner.tenantId())).as("one action").containsExactly(action);
        assertThat(google.exchanged(code)).hasSize(1);
        assertThat(audit(owner.tenantId(), GoogleConnect.REQUESTED)).containsExactly(started.attemptId());
    }

    @Test
    void anExpiredStateIsRefused() {
        TestData.Member owner = data.member("admin");
        GoogleConnectDriver.Started started = driver.start(owner.userId(), "me");
        driver.age(started.attemptId(), "state_expires_at", "10 minutes 1 second");

        MvcTestResult refused = driver.complete(owner.userId(), started.state(), GoogleConnectDriver.code());

        assertThat(refused).hasStatus(404);
        assertThat(code(refused)).isEqualTo("not_found");
        assertThat(driver.row(started.attemptId()).status()).isEqualTo("started");
        assertThat(driver.row(started.attemptId()).code()).isNull();
        assertThat(actions(owner.tenantId())).isEmpty();
    }

    @Test
    void startingAgainReplacesTheMembersOwnOpenAttemptOnly() {
        TestData.Member owner = data.member("admin");
        UUID colleagueUser = data.user();
        data.membership(owner.tenantId(), colleagueUser, "admin", "active");
        GoogleConnectDriver.Started first = driver.start(owner.userId(), "me");
        GoogleConnectDriver.Started business = driver.start(owner.userId(), "business");
        GoogleConnectDriver.Started colleagues = driver.start(colleagueUser, "business");

        GoogleConnectDriver.Started second = driver.start(owner.userId(), "me");

        assertThat(driver.row(first.attemptId()).status()).isEqualTo("replaced");
        assertThat(driver.row(first.attemptId()).verifier()).isNull();
        assertThat(driver.complete(owner.userId(), first.state(), GoogleConnectDriver.code()))
                .hasStatus(404);
        assertThat(driver.row(business.attemptId()).status())
                .as("another calendar's attempt")
                .isEqualTo("started");
        assertThat(driver.row(colleagues.attemptId()).status())
                .as("another admin's attempt for the business")
                .isEqualTo("started");
        driver.completed(owner.userId(), second.state(), GoogleConnectDriver.code());
    }

    @Test
    void aStateOfAnotherMemberIsRefusedLikeAnyOther() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        GoogleConnectDriver.Started staffs = driver.start(staffUser, "me");
        GoogleConnectDriver.Started owners = driver.start(owner.userId(), "business");

        for (UUID other : List.of(colleagueUser, owner.userId())) {
            MvcTestResult refused = driver.complete(other, staffs.state(), GoogleConnectDriver.code());
            assertThat(refused).hasStatus(404);
            assertThat(code(refused)).isEqualTo("not_found");
        }
        assertThat(driver.complete(staffUser, owners.state(), GoogleConnectDriver.code()))
                .as("staff with an admin's business state")
                .hasStatus(404);
        MvcTestResult unknown = driver.complete(owner.userId(), OAuthValues.randomToken(), GoogleConnectDriver.code());
        assertThat(unknown).hasStatus(404);
        assertThat(body(unknown).replaceAll("\"requestId\":\"[^\"]*\"", ""))
                .as("the same answer as a state that never existed")
                .isEqualTo(body(driver.complete(colleagueUser, staffs.state(), GoogleConnectDriver.code()))
                        .replaceAll("\"requestId\":\"[^\"]*\"", ""));
        assertThat(driver.row(staffs.attemptId()).status()).isEqualTo("started");
        assertThat(driver.row(owners.attemptId()).status()).isEqualTo("started");
        assertThat(actions(owner.tenantId())).isEmpty();
    }

    @Test
    void anAdminDemotedAfterStartingCannotCompleteTheBusinesssAttempt() {
        TestData.Member owner = data.member("admin");
        UUID otherAdmin = data.user();
        UUID membership = data.membership(owner.tenantId(), otherAdmin, "admin", "active");
        GoogleConnectDriver.Started started = driver.start(otherAdmin, "business");
        admin.sql("update northstar.memberships set role = 'staff' where id = :id")
                .param("id", membership)
                .update();

        assertThat(driver.complete(otherAdmin, started.state(), GoogleConnectDriver.code()))
                .hasStatus(404);
        assertThat(driver.row(started.attemptId()).status()).isEqualTo("started");
    }

    @Test
    void aCalendarWithAConnectionCannotStartAgainUntilReconnectingExists() {
        TestData.Member owner = data.member("admin");
        GoogleConnectDriver.Started started = driver.start(owner.userId(), "me");
        driver.completed(owner.userId(), started.state(), GoogleConnectDriver.code());
        driver.run(owner.tenantId(), started.attemptId());

        MvcTestResult again = driver.startRequest(owner.userId(), "me");

        assertThat(again).hasStatus(409);
        assertThat(code(again)).isEqualTo("calendar_already_connected");
        assertThat(attempts(owner.tenantId())).isEqualTo(1);
        driver.start(owner.userId(), "business");
    }

    @Test
    void malformedBodiesAreRefusedAndNeverEchoed() {
        TestData.Member owner = data.member("admin");
        GoogleConnectDriver.Started started = driver.start(owner.userId(), "me");
        String code = "4/0A-SECRETLOOKINGCODE-" + UUID.randomUUID();

        for (String body : List.of(
                "{}",
                "{\"state\": \"" + started.state() + "\"}",
                "{\"code\": \"" + code + "\"}",
                "{\"state\": \"short\", \"code\": \"" + code + "\"}",
                "{\"state\": \"" + started.state() + "\", \"code\": \"has space " + code + "\"}",
                "{\"state\": \"" + started.state() + "\", \"code\": \"" + "x".repeat(2049) + "\"}",
                "{\"state\": \"" + started.state() + "\", \"code\": \"\"}")) {
            MvcTestResult refused = driver.completeWith(owner.userId(), body);
            assertThat(refused).as(body).hasStatus(400);
            assertThat(code(refused)).isEqualTo("validation_failed");
            assertThat(body(refused)).doesNotContain(code).doesNotContain(started.state());
        }
        MvcTestResult extra = driver.completeWith(
                owner.userId(),
                "{\"state\": \"" + started.state() + "\", \"code\": \"" + code + "\", \"redirectUri\": \"x\"}");
        assertThat(code(extra))
                .as("the redirect URL is never taken from a request")
                .isEqualTo("malformed_request");
        assertThat(driver.row(started.attemptId()).status()).isEqualTo("started");
    }

    @Test
    void P11_staffConnectOnlyTheirOwnCalendarAndSeeOnlyTheirOwnAttempts() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        GoogleConnectDriver.Started colleagues = driver.start(colleagueUser, "me");
        GoogleConnectDriver.Started business = driver.start(owner.userId(), "business");

        assertThat(driver.startRequest(staffUser, "business")).hasStatus(403);
        for (UUID attempt : List.of(colleagues.attemptId(), business.attemptId())) {
            MvcTestResult hidden = driver.get(staffUser, "/api/v1/calendar-connections/connect-attempts/" + attempt);
            assertThat(hidden).hasStatus(404);
            assertThat(code(hidden)).isEqualTo("not_found");
        }
        assertThat(driver.get(
                        owner.userId(), "/api/v1/calendar-connections/connect-attempts/" + colleagues.attemptId()))
                .as("an admin sees only the attempts they started too")
                .hasStatus(404);
        assertThat(driver.complete(staffUser, colleagues.state(), GoogleConnectDriver.code()))
                .hasStatus(404);
        assertThat(driver.row(colleagues.attemptId()).status()).isEqualTo("started");

        GoogleConnectDriver.Started own = driver.start(staffUser, "me");
        driver.completed(staffUser, own.state(), GoogleConnectDriver.code());
        driver.run(owner.tenantId(), own.attemptId());
        JsonNode colleaguesView = JSON.readTree(body(driver.get(colleagueUser, "/api/v1/calendar-connections/me")));
        assertThat(colleaguesView.get("status").stringValue())
                .as("a colleague's connection is not theirs")
                .isEqualTo("not_connected");
    }

    @Test
    void P9_anotherBusinesssStateAndAttemptAreNotFound() {
        TestData.Member ours = data.member("admin");
        TestData.Member theirs = data.member("admin");
        GoogleConnectDriver.Started started = driver.start(theirs.userId(), "me");
        GoogleConnectDriver.Started theirBusiness = driver.start(theirs.userId(), "business");

        for (GoogleConnectDriver.Started attempt : List.of(started, theirBusiness)) {
            MvcTestResult refused = driver.complete(ours.userId(), attempt.state(), GoogleConnectDriver.code());
            assertThat(refused).hasStatus(404);
            assertThat(code(refused)).isEqualTo("not_found");
            MvcTestResult hidden =
                    driver.get(ours.userId(), "/api/v1/calendar-connections/connect-attempts/" + attempt.attemptId());
            assertThat(hidden).hasStatus(404);
            assertThat(driver.row(attempt.attemptId()).status()).isEqualTo("started");
        }
        assertThat(actions(ours.tenantId())).isEmpty();
        assertThat(actions(theirs.tenantId())).isEmpty();
    }

    @Test
    void P10_itNeedsATenantContextAndALogin() {
        TestData.Member owner = data.member("admin");
        assertThatThrownBy(() -> connect.start(GoogleConnect.Target.MEMBER))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> connect.complete(OAuthValues.randomToken(), "code"))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> connect.attempt(UUID.randomUUID())).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> connect.connection(GoogleConnect.Target.BUSINESS))
                .isInstanceOf(MissingTenantContextException.class);

        GoogleConnectDriver.Started started = driver.start(owner.userId(), "me");
        MockMvcTester anonymous = mvc;
        assertThat(anonymous
                        .post()
                        .uri("/api/v1/calendar-connections/me/connect")
                        .exchange())
                .hasStatus(401);
        assertThat(anonymous
                        .post()
                        .uri("/api/v1/calendar-connections/connect/complete")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.createObjectNode()
                                .put("state", started.state())
                                .put("code", "4/0Acode")
                                .toString())
                        .exchange())
                .hasStatus(401);
        assertThat(anonymous
                        .get()
                        .uri("/api/v1/calendar-connections/connect-attempts/" + started.attemptId())
                        .exchange())
                .hasStatus(401);
        assertThat(driver.row(started.attemptId()).status()).isEqualTo("started");
    }

    private int attempts(UUID tenant) {
        return admin.sql("select count(*) from northstar.google_connect_attempts where tenant_id = :t")
                .param("t", tenant)
                .query(Integer.class)
                .single();
    }

    private List<UUID> actions(UUID tenant) {
        return admin.sql("select id from northstar.actions where tenant_id = :t and type = :type order by created_at")
                .param("t", tenant)
                .param("type", GoogleConnectHandler.TYPE)
                .query(UUID.class)
                .list();
    }

    private List<UUID> audit(UUID tenant, String action) {
        return admin.sql("""
                        select target_id from northstar.audit_log
                        where tenant_id = :t and action = :a order by created_at""")
                .param("t", tenant)
                .param("a", action)
                .query(UUID.class)
                .list();
    }
}
