package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Google OAuth's settings (step 6.2a; integration-specs.md section 7): none by default, the client ID and the redirect
 * URL checked for google, the client secret on the worker only, Google's own addresses https (or a loopback stand-in),
 * and every refusal names the setting and never its value.
 */
class GoogleConfigurationTests {

    private static final String CLIENT_ID = "1234567890-abcdefghijklmnop.apps.googleusercontent.com";
    private static final String REDIRECT = "https://app.northstar.example/settings/calendar/google";
    private static final String SECRET = "GOCSPX-config-test-secret";
    private static final String AUTHORIZE = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final String TOKEN = "https://oauth2.googleapis.com/token";
    private static final String REVOKE = "https://oauth2.googleapis.com/revoke";

    @Test
    void noneOrBlankIsNotConfigured() {
        for (String provider : new String[] {"none", "", null}) {
            GoogleOAuthSettings settings = settings(provider, "", "", "", false);
            assertThat(settings.configured()).as(String.valueOf(provider)).isFalse();
            assertThat(settings.clientId()).isNull();
            assertThat(settings.redirectUri()).isNull();
        }
        assertThat(settings("none", CLIENT_ID, REDIRECT, "", false).configured())
                .as("an ID and URL left over do not turn it on")
                .isFalse();
    }

    @Test
    void googleNeedsTheClientIdAndTheRedirectUrlEverywhere() {
        GoogleOAuthSettings api = settings("google", CLIENT_ID, REDIRECT, "", false);
        assertThat(api.configured()).isTrue();
        assertThat(api.clientId()).isEqualTo(CLIENT_ID);
        assertThat(api.redirectUri()).hasToString(REDIRECT);
        assertThat(settings("google", CLIENT_ID, REDIRECT, SECRET, true).configured())
                .isTrue();
        assertThat(settings("google", CLIENT_ID, "http://localhost:5173/settings/calendar/google", "", false)
                        .redirectUri())
                .as("local development")
                .hasToString("http://localhost:5173/settings/calendar/google");

        for (String id : List.of("", "has space", "x".repeat(256), "id/with/slash")) {
            refused(() -> settings("google", id, REDIRECT, "", false), "NORTHSTAR_GOOGLE_CLIENT_ID", id);
        }
        for (String url : List.of(
                "",
                "http://app.northstar.example/callback",
                "https://app.northstar.example/callback?next=x",
                "https://app.northstar.example/callback#f",
                "https://user:pass@app.northstar.example/callback",
                "ftp://app.northstar.example/callback",
                "/settings/calendar/google",
                "http://10.0.0.1/callback")) {
            refused(() -> settings("google", CLIENT_ID, url, "", false), "NORTHSTAR_GOOGLE_REDIRECT_URI", url);
        }
    }

    @Test
    void theClientSecretLivesOnTheWorkerOnly() {
        refused(() -> settings("google", CLIENT_ID, REDIRECT, SECRET, false), "NORTHSTAR_GOOGLE_CLIENT_SECRET", SECRET);
        refused(() -> settings("none", "", "", SECRET, false), "NORTHSTAR_GOOGLE_CLIENT_SECRET", SECRET);
        refused(() -> settings("google", CLIENT_ID, REDIRECT, "", true), "NORTHSTAR_GOOGLE_CLIENT_SECRET", "");
        for (String bad : List.of("short", "has a space in it", "x".repeat(513))) {
            refused(() -> settings("google", CLIENT_ID, REDIRECT, bad, true), "NORTHSTAR_GOOGLE_CLIENT_SECRET", bad);
        }
        assertThat(settings("none", "", "", "", true).configured())
                .as("a worker without Google needs no secret")
                .isFalse();
    }

    @Test
    void anyOtherProviderStopsTheProcess() {
        for (String provider : List.of("Google", "fake", "google ")) {
            refused(() -> settings(provider, CLIENT_ID, REDIRECT, "", false), "NORTHSTAR_GOOGLE_PROVIDER", provider);
        }
    }

    @Test
    void googlesAddressesAreHttpsOrALoopbackStandIn() {
        assertThat(GoogleConfiguration.endpoint("http://127.0.0.1:8089/token", "northstar.google.oauth.token-url"))
                .hasToString("http://127.0.0.1:8089/token");
        assertThat(GoogleConfiguration.endpoint("http://[::1]:8089/token", "northstar.google.oauth.token-url"))
                .hasToString("http://[::1]:8089/token");
        for (String url : List.of(
                "",
                "http://oauth2.googleapis.com/token",
                "http://localhost:8089/token",
                "http://10.1.2.3/token",
                "https://oauth2.googleapis.com/token?x=1",
                "https://u:p@oauth2.googleapis.com/token")) {
            assertThatThrownBy(() -> GoogleConfiguration.endpoint(url, "northstar.google.oauth.token-url"))
                    .as(url)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("northstar.google.oauth.token-url must be https://");
        }
    }

    @Test
    void theAdapterIsRealOnlyOnAConfiguredWorker() {
        GoogleConfiguration configuration = new GoogleConfiguration();
        assertThat(configuration.googleCalendars(settings("none", "", "", "", true), "", true))
                .isInstanceOf(NoGoogleCalendars.class);
        assertThat(configuration.googleCalendars(settings("google", CLIENT_ID, REDIRECT, "", false), "", false))
                .as("the API never calls Google")
                .isInstanceOf(NoGoogleCalendars.class);
        GoogleCalendars worker =
                configuration.googleCalendars(settings("google", CLIENT_ID, REDIRECT, SECRET, true), SECRET, true);
        assertThat(worker).isInstanceOf(HttpGoogleCalendars.class);
        assertThat(worker.toString()).doesNotContain(SECRET).contains("oauth2.googleapis.com");
    }

    private static GoogleOAuthSettings settings(
            String provider, String clientId, String redirect, String secret, boolean worker) {
        return GoogleConfiguration.settings(provider, clientId, redirect, secret, AUTHORIZE, TOKEN, REVOKE, worker);
    }

    private static void refused(Runnable start, String setting, String value) {
        assertThatThrownBy(start::run)
                .as(setting + " " + value)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(setting)
                .satisfies(e -> {
                    if (value != null && value.length() > 3)
                        assertThat(e.getMessage()).doesNotContain(value);
                });
    }
}
