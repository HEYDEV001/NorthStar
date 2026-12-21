package com.northstar.integrations.internal;

import static com.northstar.integrations.internal.GoogleConnectDriver.code;
import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.workflow.internal.ExecuteActionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/**
 * With NORTHSTAR_GOOGLE_PROVIDER at its default, none (step 6.2a; integration-specs.md section 7), starting or completing
 * a connect is a 503 google_not_configured and creates nothing, while reading a calendar's connection still works, and
 * the adapter for that setting refuses every call. Test contexts reach Google through the fake, which is never asked.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class GoogleConnectNotConfiguredTests {

    private final GoogleConnectDriver driver;
    private final FakeGoogleCalendars google;
    private final TestData data;
    private final PostgresAdmin postgres;

    GoogleConnectNotConfiguredTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired FakeGoogleCalendars google,
            @Autowired PostgresAdmin postgres) {
        this.driver = new GoogleConnectDriver(mvc, tokens, executeAction, postgres);
        this.google = google;
        this.data = new TestData(postgres);
        this.postgres = postgres;
    }

    @Test
    void connectingIsUnavailableAndCreatesNothing() {
        TestData.Member owner = data.member("admin");

        for (String which : new String[] {"me", "business"}) {
            MvcTestResult refused = driver.startRequest(owner.userId(), which);
            assertThat(refused).as(which).hasStatus(503);
            assertThat(code(refused)).isEqualTo("google_not_configured");
        }
        MvcTestResult completed = driver.complete(owner.userId(), OAuthValues.randomToken(), "4/0Acode");
        assertThat(completed).hasStatus(503);
        assertThat(code(completed)).isEqualTo("google_not_configured");

        assertThat(postgres.jdbc()
                        .sql("select count(*) from northstar.google_connect_attempts where tenant_id = :t")
                        .param("t", owner.tenantId())
                        .query(Integer.class)
                        .single())
                .isZero();
        assertThat(driver.get(owner.userId(), "/api/v1/calendar-connections/me"))
                .hasStatus(200);
        assertThat(google.exchanged())
                .as("Google is never asked")
                .noneMatch(e -> owner.tenantId().equals(e.tenantId()));

        GoogleCalendars none = new NoGoogleCalendars();
        assertThat(none.exchange("4/0Acode", OAuthValues.randomToken()))
                .isInstanceOfSatisfying(
                        GoogleCalendars.Refused.class,
                        refused -> assertThat(refused.failure().code()).isEqualTo("google_not_configured"));
        try (Secret token = Secret.ofUtf8("ya29.token")) {
            assertThat(none.revoke(token))
                    .hasValueSatisfying(failure -> assertThat(failure.code()).isEqualTo("google_not_configured"));
        }
    }
}
