package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.fakes.FakeCall;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.internal.ExecuteActionHandler;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

/**
 * The worker's connect action (step 6.2a; integration-specs.md section 4) as the worker runs it, through
 * ExecuteActionHandler, against Postgres with RLS on, the worker's real credential store, and Google faked: the code is
 * sent once (P1), an expired code is never sent, a grant with fewer or more scopes or no refresh token is revoked and
 * nothing is stored, a calendar connected meanwhile or a member gone is refused, Google's refusals fail the action with
 * no retry, and the action touches only its own tenant (P9) and needs a tenant context (P10).
 */
@SpringBootTest(properties = {GoogleTestContext.PROVIDER, GoogleTestContext.CLIENT_ID, GoogleTestContext.REDIRECT})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, GoogleTestContext.class})
@ExtendWith(OutputCaptureExtension.class)
class GoogleConnectHandlerTests {

    private final GoogleConnectDriver driver;
    private final GoogleConnectHandler handler;
    private final FakeGoogleCalendars google;
    private final TestData data;
    private final JdbcClient admin;

    GoogleConnectHandlerTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired GoogleConnectHandler handler,
            @Autowired FakeGoogleCalendars google,
            @Autowired PostgresAdmin postgres) {
        this.driver = new GoogleConnectDriver(mvc, tokens, executeAction, postgres);
        this.handler = handler;
        this.google = google;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with an admin, and an attempt of the admin's own calendar waiting for the worker with this code. */
    private record Waiting(TestData.Member owner, UUID attemptId, UUID actionId, String code) {}

    private Waiting waiting(String which) {
        TestData.Member owner = data.member("admin");
        return waiting(owner, owner.userId(), which);
    }

    private Waiting waiting(TestData.Member owner, UUID user, String which) {
        GoogleConnectDriver.Started started = driver.start(user, which);
        String code = GoogleConnectDriver.code();
        driver.completed(user, started.state(), code);
        return new Waiting(
                owner, started.attemptId(), driver.row(started.attemptId()).actionId(), code);
    }

    @Test
    void P1_theActionRunTwiceSendsTheCodeOnceAndConnectsOnce() {
        Waiting waiting = waiting("me");
        driver.run(waiting.owner().tenantId(), waiting.attemptId());

        ActionOutcome again = SystemScope.call(waiting.owner().tenantId(), () -> handler.execute(request(waiting)));

        assertThat(again).isInstanceOf(ActionOutcome.Succeeded.class);
        assertThat(((ActionOutcome.Succeeded) again).resultJson()).contains("\"status\": \"connected\"");
        assertThat(google.exchanged(waiting.code()))
                .as("the code went to Google once")
                .hasSize(1);
        assertThat(driver.connections(
                        waiting.owner().tenantId(), waiting.owner().membershipId()))
                .isEqualTo(1);
        assertThat(driver.credentials(waiting.owner().tenantId())).isEqualTo(1);
        assertThat(audit(waiting.owner().tenantId(), GoogleConnectHandler.CONNECTED))
                .hasSize(1);
        assertThat(google.revoked()).doesNotContain(FakeGoogleCalendars.refreshTokenFor(waiting.code()));
    }

    @Test
    void P1_twoAttemptsForOneCalendarConnectItOnceAndTheSecondGrantIsRevoked() {
        TestData.Member owner = data.member("admin");
        UUID otherAdmin = data.user();
        data.membership(owner.tenantId(), otherAdmin, "admin", "active");
        Waiting first = waiting(owner, owner.userId(), "business");
        Waiting second = waiting(owner, otherAdmin, "business");

        driver.run(owner.tenantId(), first.attemptId());
        driver.run(owner.tenantId(), second.attemptId());

        assertThat(driver.row(first.attemptId()).status()).isEqualTo("connected");
        assertThat(driver.row(second.attemptId()).status()).isEqualTo("failed");
        assertThat(driver.row(second.attemptId()).resultCode()).isEqualTo("already_connected");
        assertThat(driver.connections(owner.tenantId(), null)).isEqualTo(1);
        assertThat(driver.credentials(owner.tenantId()))
                .as("the second grant is not stored")
                .isEqualTo(1);
        assertThat(google.revoked()).contains(FakeGoogleCalendars.refreshTokenFor(second.code()));
        assertThat(google.revoked()).doesNotContain(FakeGoogleCalendars.refreshTokenFor(first.code()));
        assertThat(driver.action(second.actionId())).containsEntry("status", "succeeded");
    }

    @Test
    void anExpiredCodeIsNeverSentAndFailsTheAction() {
        Waiting waiting = waiting("me");
        driver.age(waiting.attemptId(), "code_expires_at", "10 minutes 1 second");

        driver.run(waiting.owner().tenantId(), waiting.attemptId());

        GoogleConnectDriver.Row row = driver.row(waiting.attemptId());
        assertThat(row.status()).isEqualTo("failed");
        assertThat(row.resultCode()).isEqualTo("authorization_code_expired");
        assertThat(row.code()).as("cleared").isNull();
        assertThat(row.verifier()).as("cleared").isNull();
        assertThat(google.exchanged(waiting.code())).isEmpty();
        assertThat(driver.action(waiting.actionId()))
                .containsEntry("status", "failed")
                .containsEntry("last_error_class", "permanent")
                .containsEntry("last_error_code", "authorization_code_expired");
        assertThat(audit(waiting.owner().tenantId(), GoogleConnectHandler.FAILED))
                .containsExactly(waiting.attemptId());
    }

    @Test
    void aGrantOfOnlySomeOfTheScopesIsRevokedAndNothingIsStored() {
        for (Set<String> granted : List.of(
                Set.of(GoogleCalendars.CALENDAR_FREEBUSY),
                Set.of(GoogleCalendars.CALENDAR_APP_CREATED),
                Set.<String>of())) {
            Waiting waiting = waiting("me");
            google.grantScopes(waiting.code(), granted);

            driver.run(waiting.owner().tenantId(), waiting.attemptId());

            assertRefused(waiting, "scopes_missing", FakeGoogleCalendars.refreshTokenFor(waiting.code()));
        }
    }

    @Test
    void aGrantOfMoreThanTheTwoScopesIsRevokedToo() {
        Waiting waiting = waiting("me");
        google.grantScopes(
                waiting.code(),
                Set.of(
                        GoogleCalendars.CALENDAR_FREEBUSY,
                        GoogleCalendars.CALENDAR_APP_CREATED,
                        "https://www.googleapis.com/auth/calendar"));

        driver.run(waiting.owner().tenantId(), waiting.attemptId());

        assertRefused(waiting, "scopes_unexpected", FakeGoogleCalendars.refreshTokenFor(waiting.code()));
    }

    @Test
    void aGrantWithoutARefreshTokenIsRevokedByItsAccessToken() {
        Waiting waiting = waiting("me");
        google.withoutRefreshToken(waiting.code());

        driver.run(waiting.owner().tenantId(), waiting.attemptId());

        assertRefused(waiting, "refresh_token_missing", FakeGoogleCalendars.accessTokenFor(waiting.code()));
    }

    @Test
    void aCalendarConnectedMeanwhileOrAMemberGoneIsRefused() {
        Waiting connected = waiting("me");
        admin.sql("""
                        insert into northstar.calendar_connections (tenant_id, membership_id, status)
                        values (:t, :m, 'disconnected')""")
                .param("t", connected.owner().tenantId())
                .param("m", connected.owner().membershipId())
                .update();
        driver.run(connected.owner().tenantId(), connected.attemptId());
        assertRefused(connected, "already_connected", FakeGoogleCalendars.refreshTokenFor(connected.code()));

        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        Waiting leaving = waiting(owner, staffUser, "me");
        admin.sql("update northstar.memberships set status = 'deactivated' where id = :id")
                .param("id", staff)
                .update();
        driver.run(owner.tenantId(), leaving.attemptId());
        assertRefused(leaving, "membership_inactive", FakeGoogleCalendars.refreshTokenFor(leaving.code()));

        TestData.Member business = data.member("admin");
        UUID otherAdmin = data.user();
        UUID demoted = data.membership(business.tenantId(), otherAdmin, "admin", "active");
        Waiting demotedAdmins = waiting(business, otherAdmin, "business");
        admin.sql("update northstar.memberships set role = 'staff' where id = :id")
                .param("id", demoted)
                .update();
        driver.run(business.tenantId(), demotedAdmins.attemptId());
        assertRefused(demotedAdmins, "membership_inactive", FakeGoogleCalendars.refreshTokenFor(demotedAdmins.code()));
        assertThat(driver.connections(business.tenantId(), null)).isZero();
    }

    @Test
    void aRevokeThatFailsFailsTheActionAsALiveGrantIsLeft(CapturedOutput output) {
        Waiting waiting = waiting("me");
        google.grantScopes(waiting.code(), Set.of(GoogleCalendars.CALENDAR_FREEBUSY));
        google.revokes()
                .script(
                        FakeGoogleCalendars.revokeKey(FakeGoogleCalendars.refreshTokenFor(waiting.code())),
                        FakeCall.serverError(503));

        driver.run(waiting.owner().tenantId(), waiting.attemptId());

        assertThat(driver.row(waiting.attemptId()).resultCode()).isEqualTo("scopes_missing");
        assertThat(driver.action(waiting.actionId()))
                .containsEntry("status", "failed")
                .containsEntry("last_error_code", "google_revoke_failed");
        assertThat(output.getAll())
                .contains("google_connect.revoke_failed attempt_id=" + waiting.attemptId() + " reason=scopes_missing");
    }

    @Test
    void googleRefusingTheExchangeFailsTheAttemptAndTheActionWithNoRetry() {
        Map<FakeCall, String> refusals = Map.of(
                FakeCall.rejected(GoogleCalendars.CODE_REJECTED), "authorization_code_rejected",
                FakeCall.rejected(GoogleCalendars.CLIENT_REJECTED), "google_client_rejected",
                FakeCall.serverError(503), "google_unavailable",
                FakeCall.rateLimited(Duration.ofSeconds(30)), "google_unavailable");
        for (Map.Entry<FakeCall, String> refusal : refusals.entrySet()) {
            Waiting waiting = waiting("me");
            google.exchanges().script(FakeGoogleCalendars.exchangeKey(waiting.code()), refusal.getKey());

            driver.run(waiting.owner().tenantId(), waiting.attemptId());

            GoogleConnectDriver.Row row = driver.row(waiting.attemptId());
            assertThat(row.status()).as(refusal.getValue()).isEqualTo("failed");
            assertThat(row.resultCode()).isEqualTo(refusal.getValue());
            assertThat(row.code()).isNull();
            assertThat(driver.action(waiting.actionId()))
                    .containsEntry("status", "failed")
                    .containsEntry("attempts", 1)
                    .containsEntry("last_error_code", refusal.getValue());
            assertThat(driver.credentials(waiting.owner().tenantId())).isZero();
            assertThat(google.exchanged(waiting.code())).hasSize(1);
        }
    }

    @Test
    void P9_anActionNeverReachesAnotherTenantsAttempt() {
        Waiting theirs = waiting("me");
        TestData.Member ours = data.member("admin");

        ActionOutcome outcome = SystemScope.call(ours.tenantId(), () -> handler.execute(request(theirs)));

        assertThat(outcome).isEqualTo(ActionOutcome.permanent(GoogleConnectHandler.ATTEMPT_NOT_FOUND));
        assertThat(driver.row(theirs.attemptId()).status()).isEqualTo("code_received");
        assertThat(driver.row(theirs.attemptId()).code()).isEqualTo(theirs.code());
        assertThat(google.exchanged(theirs.code())).isEmpty();
        assertThat(driver.connections(ours.tenantId(), ours.membershipId())).isZero();
    }

    @Test
    void P10_theActionNeedsATenantContext() {
        Waiting waiting = waiting("me");

        assertThatThrownBy(() -> handler.execute(request(waiting))).isInstanceOf(MissingTenantContextException.class);
        assertThat(driver.row(waiting.attemptId()).status()).isEqualTo("code_received");
        assertThat(google.exchanged(waiting.code())).isEmpty();
    }

    private void assertRefused(Waiting waiting, String reason, String revokedToken) {
        GoogleConnectDriver.Row row = driver.row(waiting.attemptId());
        assertThat(row.status()).as(reason).isEqualTo("failed");
        assertThat(row.resultCode()).isEqualTo(reason);
        assertThat(row.connectionId()).isNull();
        assertThat(google.revoked()).as("revoked at Google").contains(revokedToken);
        assertThat(driver.credentials(waiting.owner().tenantId()))
                .as("nothing stored")
                .isZero();
        assertThat(driver.action(waiting.actionId()))
                .as("the member's outcome, not a failure")
                .containsEntry("status", "succeeded");
        assertThat(audit(waiting.owner().tenantId(), GoogleConnectHandler.FAILED))
                .contains(waiting.attemptId());
    }

    private static ActionRequest request(Waiting waiting) {
        return new ActionRequest(
                waiting.owner().tenantId(),
                waiting.actionId(),
                GoogleConnectHandler.TYPE,
                GoogleConnectHandler.TYPE + ":" + waiting.attemptId(),
                GoogleConnectHandler.payloadFor(waiting.attemptId()),
                2);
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
