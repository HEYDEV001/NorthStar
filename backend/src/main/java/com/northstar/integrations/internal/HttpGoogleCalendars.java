package com.northstar.integrations.internal;

import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Google's own OAuth endpoints (step 6.2a; integration-specs.md section 4), on Java's HttpClient, never following a
 * redirect, so the client secret and tokens go to the configured addresses only:
 *
 * <ul>
 *   <li>the code exchange, {@code POST} the token URL as a form: {@code grant_type=authorization_code}, the code, the
 *       PKCE verifier, the client ID and secret, and the configured redirect URL. A 2xx with an access token is a grant,
 *       with the scopes from Google's {@code scope} field; {@code invalid_grant} is {@value #CODE_REJECTED}; a 401, {@code
 *       invalid_client} or {@code unauthorized_client} is {@value #CLIENT_REJECTED}; another 4xx is {@value
 *       #REQUEST_REJECTED}; a 429, a 5xx, a timeout or a network error is retryable;
 *   <li>the revoke, {@code POST} the revoke URL as a form with the token. A 2xx, or a 400 {@code invalid_token} (already
 *       revoked or expired), means no grant is left.
 * </ul>
 *
 * <p>Logs carry the HTTP status, Google's error code (a fixed word, checked) and ours; never the code, verifier, client
 * secret, a token, or Google's error description. Answers are parsed with the lenient provider mapper.
 */
final class HttpGoogleCalendars implements GoogleCalendars {

    private static final Logger log = LoggerFactory.getLogger(HttpGoogleCalendars.class);

    private final HttpClient http;
    private final GoogleOAuthSettings settings;
    private final Secret clientSecret;
    private final Duration requestTimeout;

    HttpGoogleCalendars(HttpClient http, GoogleOAuthSettings settings, Secret clientSecret, Duration requestTimeout) {
        this.http = Objects.requireNonNull(http, "http");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clientSecret = Objects.requireNonNull(clientSecret, "clientSecret");
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        if (!settings.configured()) throw new IllegalArgumentException("Google is not configured");
    }

    /** One request's answer: an HTTP response, or a transport failure already classified. */
    private sealed interface Answer {}

    private record Response(HttpResponse<String> response) implements Answer {}

    private record TransportFailure(ActionOutcome.Failed failure) implements Answer {}

    @Override
    public Exchange exchange(String authorizationCode, String codeVerifier) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", authorizationCode);
        form.put("code_verifier", codeVerifier);
        form.put("client_id", settings.clientId());
        form.put("client_secret", clientSecret.utf8());
        form.put("redirect_uri", settings.redirectUri().toString());
        Answer answer = post(settings.tokenUrl(), form);
        if (answer instanceof TransportFailure failed) {
            log.warn(
                    "google.oauth.exchange_failed status=none class=retryable code={}",
                    failed.failure().code());
            return new Refused(failed.failure());
        }
        HttpResponse<String> response = ((Response) answer).response();
        JsonNode json = GraphAnswers.parse(response.body());
        if (ok(response)) return grant(response, json);

        String error = googleError(json);
        ActionOutcome.Failed failure = classify(response, error);
        log.warn(
                "google.oauth.exchange_failed status={} error={} class={} code={}",
                response.statusCode(),
                error,
                failure.failureClass().databaseValue(),
                failure.code());
        return new Refused(failure);
    }

    @Override
    public Optional<ActionOutcome.Failed> revoke(Secret token) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("token", token.utf8());
        Answer answer = post(settings.revokeUrl(), form);
        if (answer instanceof TransportFailure failed) {
            log.warn(
                    "google.oauth.revoke_failed status=none class=retryable code={}",
                    failed.failure().code());
            return Optional.of(failed.failure());
        }
        HttpResponse<String> response = ((Response) answer).response();
        String error = googleError(GraphAnswers.parse(response.body()));
        if (ok(response) || (response.statusCode() == 400 && "invalid_token".equals(error))) {
            log.info("google.oauth.revoked status={} error={}", response.statusCode(), error);
            return Optional.empty();
        }
        ActionOutcome.Failed failure = retryable(response)
                ? new ActionOutcome.Failed(
                        FailureClass.RETRYABLE,
                        "http_" + response.statusCode(),
                        GraphAnswers.retryAfter(response).orElse(null))
                : new ActionOutcome.Failed(FailureClass.PERMANENT, REVOKE_REJECTED, null);
        log.warn(
                "google.oauth.revoke_failed status={} error={} class={} code={}",
                response.statusCode(),
                error,
                failure.failureClass().databaseValue(),
                failure.code());
        return Optional.of(failure);
    }

    @Override
    public String toString() {
        return "HttpGoogleCalendars[" + settings.tokenUrl().getHost() + "]";
    }

    private Exchange grant(HttpResponse<String> response, JsonNode json) {
        String access = text(json, "access_token");
        if (access == null || access.isEmpty()) {
            log.warn(
                    "google.oauth.exchange_failed status={} error=none class=permanent code={}",
                    response.statusCode(),
                    RESPONSE_UNREADABLE);
            return new Refused(new ActionOutcome.Failed(FailureClass.PERMANENT, RESPONSE_UNREADABLE, null));
        }
        String refresh = text(json, "refresh_token");
        String scope = text(json, "scope");
        Set<String> scopes = scope == null
                ? Set.of()
                : Arrays.stream(scope.trim().split("\\s+"))
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toUnmodifiableSet());
        log.info(
                "google.oauth.exchanged status={} scopes={} refresh_token={}",
                response.statusCode(),
                scopes.size(),
                refresh != null && !refresh.isEmpty());
        return new Granted(new GoogleGrant(
                refresh == null || refresh.isEmpty() ? null : Secret.ofUtf8(refresh), Secret.ofUtf8(access), scopes));
    }

    private static ActionOutcome.Failed classify(HttpResponse<String> response, String error) {
        if (retryable(response)) {
            return new ActionOutcome.Failed(
                    FailureClass.RETRYABLE,
                    "http_" + response.statusCode(),
                    GraphAnswers.retryAfter(response).orElse(null));
        }
        if ("invalid_grant".equals(error)) return permanent(CODE_REJECTED);
        if (response.statusCode() == 401 || "invalid_client".equals(error) || "unauthorized_client".equals(error)) {
            return permanent(CLIENT_REJECTED);
        }
        return permanent(REQUEST_REJECTED);
    }

    private static boolean retryable(HttpResponse<String> response) {
        return response.statusCode() == 429 || response.statusCode() >= 500;
    }

    private static ActionOutcome.Failed permanent(String code) {
        return new ActionOutcome.Failed(FailureClass.PERMANENT, code, null);
    }

    /** Google's {@code error} code when it is a plain word (RFC 6749's are), else "other"; "none" when absent. */
    private static String googleError(JsonNode json) {
        String error = text(json, "error");
        if (error == null) return "none";
        return error.matches("[a-z_]{1,64}") ? error : "other";
    }

    private static String text(JsonNode json, String field) {
        if (json == null || !json.isObject()) return null;
        JsonNode node = json.get(field);
        return node != null && node.isString() ? node.stringValue() : null;
    }

    private Answer post(URI url, Map<String, String> form) {
        HttpRequest request = HttpRequest.newBuilder(url)
                .timeout(requestTimeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GoogleOAuthSettings.form(form)))
                .build();
        try {
            return new Response(http.send(request, HttpResponse.BodyHandlers.ofString()));
        } catch (HttpTimeoutException e) {
            return new TransportFailure(new ActionOutcome.Failed(FailureClass.RETRYABLE, "timeout", null));
        } catch (IOException e) {
            return new TransportFailure(new ActionOutcome.Failed(FailureClass.RETRYABLE, "connection_error", null));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new TransportFailure(new ActionOutcome.Failed(FailureClass.RETRYABLE, "interrupted", null));
        }
    }

    private static boolean ok(HttpResponse<String> response) {
        return response.statusCode() >= 200 && response.statusCode() < 300;
    }
}
