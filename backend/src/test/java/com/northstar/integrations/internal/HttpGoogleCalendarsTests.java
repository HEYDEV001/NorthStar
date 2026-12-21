package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * The real Google OAuth adapter (step 6.2a; integration-specs.md section 4) against a stand-in Google on loopback (the
 * network guard blocks everything else): the exchange's form (the code, the PKCE verifier, the client ID and secret and
 * the configured redirect URL), the scopes read from Google's answer, how each answer is classified, the revoke, and
 * that no code, verifier, secret or token is ever logged.
 */
@ExtendWith(OutputCaptureExtension.class)
class HttpGoogleCalendarsTests {

    private static final String CLIENT_ID = "1234567890-northstar-test.apps.googleusercontent.com";
    private static final String CLIENT_SECRET = "GOCSPX-test-client-secret-value";
    private static final URI REDIRECT = URI.create("https://app.northstar.test/settings/calendar/google");
    private static final String CODE = "4/0AeaYSHtest-authorization-code";
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String REFRESH = "1//0gtest-refresh-token-value";
    private static final String ACCESS = "ya29.test-access-token-value";

    private HttpServer server;
    private boolean stopped;
    private final AtomicReference<Answer> answer = new AtomicReference<>();
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final CountDownLatch never = new CountDownLatch(1);

    private record Answer(int status, String body, boolean hang) {}

    private record Seen(String method, String path, String contentType, Map<String, String> form) {}

    @BeforeEach
    void startStandIn() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            seen.add(new Seen(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))));
            Answer next = answer.get();
            if (next.hang()) {
                try {
                    never.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            byte[] body = next.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(next.status(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopStandIn() {
        never.countDown();
        if (!stopped) server.stop(0);
    }

    @Test
    void anExchangeIsOneFormPostWithTheVerifierAndTheConfiguredRedirect() {
        answer(200, grantJson(GoogleCalendars.CALENDAR_FREEBUSY + " " + GoogleCalendars.CALENDAR_APP_CREATED, true));

        GoogleCalendars.Exchange exchange = google(Duration.ofSeconds(5)).exchange(CODE, VERIFIER);

        assertThat(seen).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo("/token");
            assertThat(request.contentType()).isEqualTo("application/x-www-form-urlencoded");
            assertThat(request.form())
                    .containsExactly(
                            Map.entry("grant_type", "authorization_code"),
                            Map.entry("code", CODE),
                            Map.entry("code_verifier", VERIFIER),
                            Map.entry("client_id", CLIENT_ID),
                            Map.entry("client_secret", CLIENT_SECRET),
                            Map.entry("redirect_uri", REDIRECT.toString()));
        });
        assertThat(exchange).isInstanceOf(GoogleCalendars.Granted.class);
        try (GoogleGrant grant = ((GoogleCalendars.Granted) exchange).grant()) {
            assertThat(grant.scopes()).containsExactlyInAnyOrderElementsOf(GoogleCalendars.SCOPES);
            assertThat(grant.refreshToken().utf8()).isEqualTo(REFRESH);
            assertThat(grant.accessToken().utf8()).isEqualTo(ACCESS);
            assertThat(grant.revocable().utf8())
                    .as("the refresh token revokes the whole grant")
                    .isEqualTo(REFRESH);
            assertThat(grant.toString()).doesNotContain(REFRESH).doesNotContain(ACCESS);
        }
    }

    @Test
    void theScopesAreReadFromGoogleAndARefreshTokenMayBeMissing() {
        answer(200, grantJson(GoogleCalendars.CALENDAR_FREEBUSY, false));
        try (GoogleGrant grant = granted()) {
            assertThat(grant.scopes()).containsExactly(GoogleCalendars.CALENDAR_FREEBUSY);
            assertThat(grant.refreshToken()).isNull();
            assertThat(grant.revocable().utf8())
                    .as("then the access token is revoked")
                    .isEqualTo(ACCESS);
        }

        answer(200, "{\"access_token\": \"" + ACCESS + "\", \"expires_in\": 3599, \"token_type\": \"Bearer\"}");
        try (GoogleGrant grant = granted()) {
            assertThat(grant.scopes()).as("no scope field: none granted").isEmpty();
        }

        answer(200, grantJson("  " + GoogleCalendars.CALENDAR_APP_CREATED + "   openid  ", true));
        try (GoogleGrant grant = granted()) {
            assertThat(grant.scopes()).containsExactlyInAnyOrder(GoogleCalendars.CALENDAR_APP_CREATED, "openid");
        }
    }

    @Test
    void googlesAnswersAreClassified() {
        Map<Answer, ActionOutcome.Failed> cases = new LinkedHashMap<>();
        cases.put(new Answer(400, error("invalid_grant"), false), permanent(GoogleCalendars.CODE_REJECTED));
        cases.put(new Answer(401, error("invalid_client"), false), permanent(GoogleCalendars.CLIENT_REJECTED));
        cases.put(new Answer(400, error("unauthorized_client"), false), permanent(GoogleCalendars.CLIENT_REJECTED));
        cases.put(new Answer(401, "", false), permanent(GoogleCalendars.CLIENT_REJECTED));
        cases.put(new Answer(400, error("invalid_request"), false), permanent(GoogleCalendars.REQUEST_REJECTED));
        cases.put(new Answer(403, "<html>forbidden</html>", false), permanent(GoogleCalendars.REQUEST_REJECTED));
        cases.put(new Answer(429, error("rate_limit_exceeded"), false), retryable("http_429"));
        cases.put(new Answer(500, error("internal_failure"), false), retryable("http_500"));
        cases.put(new Answer(503, "<html>unavailable</html>", false), retryable("http_503"));
        cases.put(
                new Answer(200, "{\"token_type\": \"Bearer\"}", false), permanent(GoogleCalendars.RESPONSE_UNREADABLE));
        cases.put(new Answer(200, "not json", false), permanent(GoogleCalendars.RESPONSE_UNREADABLE));
        cases.forEach((given, expected) -> {
            answer.set(given);
            GoogleCalendars.Exchange exchange = google(Duration.ofSeconds(5)).exchange(CODE, VERIFIER);
            assertThat(exchange).as(given.toString()).isInstanceOf(GoogleCalendars.Refused.class);
            assertThat(((GoogleCalendars.Refused) exchange).failure())
                    .as(given.toString())
                    .usingRecursiveComparison()
                    .ignoringFields("retryAfter")
                    .isEqualTo(expected);
        });
    }

    @Test
    void aTimeoutOrAClosedPortIsRetryable() {
        answer.set(new Answer(0, "", true));
        GoogleCalendars.Exchange timedOut = google(Duration.ofMillis(300)).exchange(CODE, VERIFIER);
        assertThat(((GoogleCalendars.Refused) timedOut).failure()).isEqualTo(retryable("timeout"));

        never.countDown(); // the hung handler holds the server's one thread; release it so the server stops at once
        server.stop(0);
        stopped = true;
        GoogleCalendars.Exchange closed = google(Duration.ofSeconds(2)).exchange(CODE, VERIFIER);
        assertThat(((GoogleCalendars.Refused) closed).failure()).isEqualTo(retryable("connection_error"));
    }

    @Test
    void aRevokeIsOneFormPostOfTheToken() {
        answer(200, "");
        assertThat(revoke(REFRESH)).isEmpty();
        assertThat(seen).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo("/revoke");
            assertThat(request.form()).containsExactly(Map.entry("token", REFRESH));
        });

        answer(400, error("invalid_token"));
        assertThat(revoke(REFRESH))
                .as("already revoked or expired: no grant left")
                .isEmpty();

        answer(400, error("invalid_request"));
        assertThat(revoke(REFRESH)).contains(permanent(GoogleCalendars.REVOKE_REJECTED));
        answer(503, "");
        assertThat(revoke(REFRESH)).contains(retryable("http_503"));
    }

    @Test
    void noCodeVerifierSecretOrTokenIsEverLogged(CapturedOutput output) {
        answer(200, grantJson(GoogleCalendars.CALENDAR_FREEBUSY + " " + GoogleCalendars.CALENDAR_APP_CREATED, true));
        granted().close();
        answer(400, "{\"error\": \"invalid_grant\", \"error_description\": \"Bad code " + CODE + "\"}");
        google(Duration.ofSeconds(5)).exchange(CODE, VERIFIER);
        answer(400, "{\"error\": \"" + REFRESH + "\"}");
        google(Duration.ofSeconds(5)).exchange(CODE, VERIFIER);
        answer(503, "");
        revoke(ACCESS);
        answer(200, "");
        revoke(REFRESH);

        assertThat(output.getAll())
                .contains("google.oauth.exchanged status=200 scopes=2 refresh_token=true")
                .contains("google.oauth.exchange_failed status=400 error=invalid_grant class=permanent"
                        + " code=authorization_code_rejected")
                .contains("google.oauth.exchange_failed status=400 error=other")
                .contains("google.oauth.revoke_failed status=503")
                .doesNotContain(CODE)
                .doesNotContain(VERIFIER)
                .doesNotContain(CLIENT_SECRET)
                .doesNotContain(REFRESH)
                .doesNotContain(ACCESS)
                .doesNotContain("Bad code");
        assertThat(google(Duration.ofSeconds(1)).toString()).doesNotContain(CLIENT_SECRET);
    }

    private GoogleGrant granted() {
        GoogleCalendars.Exchange exchange = google(Duration.ofSeconds(5)).exchange(CODE, VERIFIER);
        assertThat(exchange).isInstanceOf(GoogleCalendars.Granted.class);
        return ((GoogleCalendars.Granted) exchange).grant();
    }

    private Optional<ActionOutcome.Failed> revoke(String token) {
        try (Secret secret = Secret.ofUtf8(token)) {
            return google(Duration.ofSeconds(5)).revoke(secret);
        }
    }

    private HttpGoogleCalendars google(Duration timeout) {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        GoogleOAuthSettings settings = new GoogleOAuthSettings(
                true,
                CLIENT_ID,
                REDIRECT,
                URI.create("https://accounts.google.com/o/oauth2/v2/auth"),
                URI.create(base + "/token"),
                URI.create(base + "/revoke"));
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new HttpGoogleCalendars(http, settings, Secret.ofUtf8(CLIENT_SECRET), timeout);
    }

    private void answer(int status, String body) {
        seen.clear();
        answer.set(new Answer(status, body, false));
    }

    private static String grantJson(String scope, boolean refresh) {
        return "{\"access_token\": \"" + ACCESS + "\", \"expires_in\": 3599, \"scope\": \"" + scope + "\","
                + (refresh ? " \"refresh_token\": \"" + REFRESH + "\"," : "") + " \"token_type\": \"Bearer\"}";
    }

    private static String error(String code) {
        return "{\"error\": \"" + code + "\", \"error_description\": \"Described by Google\"}";
    }

    private static ActionOutcome.Failed permanent(String code) {
        return new ActionOutcome.Failed(FailureClass.PERMANENT, code, null);
    }

    private static ActionOutcome.Failed retryable(String code) {
        return new ActionOutcome.Failed(FailureClass.RETRYABLE, code, null);
    }

    private static Map<String, String> form(String body) {
        Map<String, String> form = new LinkedHashMap<>();
        if (body.isEmpty()) return form;
        for (String pair : body.split("&")) {
            int equals = pair.indexOf('=');
            form.put(
                    URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
        }
        return form;
    }
}
