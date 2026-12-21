package com.northstar.integrations.internal;

import static com.northstar.integrations.internal.GoogleConnectDriver.body;
import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.fakes.FakeCall;
import com.northstar.workflow.internal.ExecuteActionHandler;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/**
 * No state, code, PKCE verifier or token of a Google connect ever appears in a log line, an API response, an audit
 * entry, an action's payload, result or error, a job, or any other row (step 6.2a; CLAUDE.md, secrets and data). Every
 * way an attempt can go runs here, through the API and the worker as they run: connected, partly granted, no refresh
 * token (the business's), refused by Google, a code the worker never took (failed by the sweep), and a malformed body
 * (then expired by the sweep). Then every row of every table Northstar, JobRunr and the ingest schema hold is searched
 * for each secret, as text; the only row allowed to hold the verifier and the code is the attempt's own while it waits,
 * and none is still waiting at the end.
 */
@SpringBootTest(properties = {GoogleTestContext.PROVIDER, GoogleTestContext.CLIENT_ID, GoogleTestContext.REDIRECT})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, GoogleTestContext.class})
@ExtendWith(OutputCaptureExtension.class)
class GoogleConnectSecretsTests {

    private final GoogleConnectDriver driver;
    private final TenantGoogleConnectSweeper sweeper;
    private final FakeGoogleCalendars google;
    private final TestData data;
    private final JdbcClient admin;

    /** Every secret the flows below handled, and every response they got that must hold none of them. */
    private final List<String> secrets = new ArrayList<>();

    private final List<String> responses = new ArrayList<>();

    GoogleConnectSecretsTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired TenantGoogleConnectSweeper sweeper,
            @Autowired FakeGoogleCalendars google,
            @Autowired PostgresAdmin postgres) {
        this.driver = new GoogleConnectDriver(mvc, tokens, executeAction, postgres);
        this.sweeper = sweeper;
        this.google = google;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void noSecretOfAnyConnectReachesALogAResponseOrAnotherRow(CapturedOutput output) {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();

        // Connected.
        Flow connected = flow(owner.userId(), "me");
        complete(connected);
        driver.run(tenant, connected.attemptId());

        // Partly granted, revoked.
        Flow partial = flow(staff(tenant), "me");
        google.grantScopes(partial.code(), Set.of(GoogleCalendars.CALENDAR_FREEBUSY));
        complete(partial);
        driver.run(tenant, partial.attemptId());

        // The business's, granted with no refresh token: revoked by its access token.
        Flow noRefresh = flow(owner.userId(), "business");
        google.withoutRefreshToken(noRefresh.code());
        complete(noRefresh);
        driver.run(tenant, noRefresh.attemptId());

        // Refused by Google.
        Flow rejected = flow(staff(tenant), "me");
        google.exchanges()
                .script(
                        FakeGoogleCalendars.exchangeKey(rejected.code()),
                        FakeCall.rejected(GoogleCalendars.CODE_REJECTED));
        complete(rejected);
        driver.run(tenant, rejected.attemptId());

        // A code the worker never took, failed by the sweep; the action then finds nothing to do.
        Flow untaken = flow(staff(tenant), "me");
        complete(untaken);
        driver.age(untaken.attemptId(), "code_expires_at", "11 minutes");
        GoogleConnectDriver.outsideRequest(() -> sweeper.run(new SweepTenantGoogleConnectAttempts(tenant)));
        driver.run(tenant, untaken.attemptId());

        // A malformed body, carrying the state and a code, refused; then the state expires and the sweep clears it.
        Flow malformed = flow(staff(tenant), "me");
        responses.add(body(driver.completeWith(
                malformed.user(),
                "{\"state\": \"" + malformed.state() + "\", \"code\": \"" + malformed.code() + " \"}")));
        responses.add(body(driver.completeWith(
                malformed.user(),
                "{\"state\": \"" + malformed.state() + "\", \"code\": \"" + malformed.code()
                        + "\", \"extra\": true}")));
        driver.age(malformed.attemptId(), "state_expires_at", "11 minutes");
        GoogleConnectDriver.outsideRequest(() -> sweeper.run(new SweepTenantGoogleConnectAttempts(tenant)));

        // Replays of every state, and every read the API offers.
        for (Flow flow : List.of(connected, partial, noRefresh, rejected, untaken, malformed)) {
            responses.add(body(driver.complete(flow.user(), flow.state(), flow.code())));
            responses.add(
                    body(driver.get(flow.user(), "/api/v1/calendar-connections/connect-attempts/" + flow.attemptId())));
            responses.add(body(driver.get(flow.user(), "/api/v1/calendar-connections/me")));
        }
        responses.add(body(driver.get(owner.userId(), "/api/v1/calendar-connections/business")));

        assertThat(driver.row(connected.attemptId()).status()).isEqualTo("connected");
        assertThat(driver.row(partial.attemptId()).resultCode()).isEqualTo("scopes_missing");
        assertThat(driver.row(noRefresh.attemptId()).resultCode()).isEqualTo("refresh_token_missing");
        assertThat(driver.row(rejected.attemptId()).resultCode()).isEqualTo("authorization_code_rejected");
        assertThat(driver.row(untaken.attemptId()).resultCode()).isEqualTo("authorization_code_expired");
        assertThat(driver.row(malformed.attemptId()).status()).isEqualTo("expired");
        assertThat(google.revoked())
                .contains(
                        FakeGoogleCalendars.refreshTokenFor(partial.code()),
                        FakeGoogleCalendars.accessTokenFor(noRefresh.code()));

        String logs = output.getAll();
        for (String secret : secrets) {
            assertThat(logs).as("the logs").doesNotContain(secret);
            for (String response : responses)
                assertThat(response).as("a response").doesNotContain(secret);
        }
        assertThat(rowsHoldingASecret())
                .as("rows holding a secret, as schema.table")
                .isEmpty();
        assertThat(admin.sql("""
                        select count(*) from northstar.audit_log
                        where tenant_id = :t and action in ('calendar.connect_requested', 'calendar.connected',
                                                            'calendar.connect_failed')""").param("t", tenant).query(Long.class).single())
                .as("the flows were audited, and those entries were searched too")
                .isEqualTo(5 + 1 + 4);
    }

    private record Flow(UUID user, UUID attemptId, String state, String verifier, String code) {}

    private Flow flow(UUID user, String which) {
        GoogleConnectDriver.Started started = driver.start(user, which);
        assertThat(started.body())
                .as("the start's answer carries the state in Google's URL, and nothing else secret")
                .doesNotContain(driver.row(started.attemptId()).verifier());
        Flow flow = new Flow(
                user,
                started.attemptId(),
                started.state(),
                driver.row(started.attemptId()).verifier(),
                GoogleConnectDriver.code());
        secrets.addAll(List.of(
                flow.state(),
                flow.verifier(),
                flow.code(),
                FakeGoogleCalendars.refreshTokenFor(flow.code()),
                FakeGoogleCalendars.accessTokenFor(flow.code())));
        return flow;
    }

    private void complete(Flow flow) {
        MvcTestResult completed = driver.complete(flow.user(), flow.state(), flow.code());
        assertThat(completed).hasStatus(202);
        responses.add(body(completed));
    }

    private UUID staff(UUID tenant) {
        UUID user = data.user();
        data.membership(tenant, user, "staff", "active");
        return user;
    }

    /** Every table of the schemas Northstar writes, as schema.table, with a row whose text holds any secret. */
    private List<String> rowsHoldingASecret() {
        List<String> tables = admin.sql("""
                        select table_schema || '.' || table_name from information_schema.tables
                        where table_schema in ('northstar', 'secrets', 'ingest', 'jobrunr') and table_type = 'BASE TABLE'
                        order by 1""").query(String.class).list();
        assertThat(tables).contains("northstar.audit_log", "northstar.actions", "jobrunr.jobrunr_jobs");
        String[] values = secrets.toArray(String[]::new);
        List<String> holding = new ArrayList<>();
        for (String table : tables) {
            String[] parts = table.split("\\.");
            boolean found = admin.sql("select exists (select 1 from \"" + parts[0] + "\".\"" + parts[1]
                            + "\" x where exists (select 1 from unnest(cast(:secrets as text[])) s"
                            + " where strpos(x::text, s) > 0))")
                    .param("secrets", values)
                    .query(Boolean.class)
                    .single();
            if (found) holding.add(table);
        }
        return holding;
    }
}
