package com.northstar.integrations.internal;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Google OAuth's settings and adapter (step 6.2a; integration-specs.md sections 4 and 7), chosen by {@code
 * NORTHSTAR_GOOGLE_PROVIDER}: {@code none}, the default (blank included), or {@code google}. With {@code google} every
 * process needs the client ID and the redirect URL, and the worker the client secret. The secret is the worker's alone:
 * a process with the worker off refuses to start when it is set, and only the worker builds {@link
 * HttpGoogleCalendars}; every other process gets {@link NoGoogleCalendars}, as it never calls Google. Any other provider
 * stops every process. Each message names the setting, never its value; nothing is called at startup.
 */
@Configuration(proxyBeanMethods = false)
class GoogleConfiguration {

    /** Google's client IDs: {@code <number>-<letters>.apps.googleusercontent.com}, so letters, digits, dot, dash. */
    static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9._-]{1,255}");

    /** Printable ASCII, no spaces. */
    static final Pattern CLIENT_SECRET = Pattern.compile("[\\x21-\\x7e]{8,512}");

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /** With the connect timeout, 15 seconds a request: an exchange and a revoke fit well inside the handler's 45. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    @Bean
    GoogleOAuthSettings googleOAuthSettings(
            @Value("${northstar.google.provider}") String provider,
            @Value("${northstar.google.client-id}") String clientId,
            @Value("${northstar.google.redirect-uri}") String redirectUri,
            @Value("${northstar.google.client-secret}") String clientSecret,
            @Value("${northstar.google.oauth.authorize-url}") String authorizeUrl,
            @Value("${northstar.google.oauth.token-url}") String tokenUrl,
            @Value("${northstar.google.oauth.revoke-url}") String revokeUrl,
            @Value("${northstar.worker.enabled}") boolean workerEnabled) {
        return settings(
                provider, clientId, redirectUri, clientSecret, authorizeUrl, tokenUrl, revokeUrl, workerEnabled);
    }

    @Bean
    GoogleCalendars googleCalendars(
            GoogleOAuthSettings settings,
            @Value("${northstar.google.client-secret}") String clientSecret,
            @Value("${northstar.worker.enabled}") boolean workerEnabled) {
        if (!settings.configured() || !workerEnabled) return new NoGoogleCalendars();
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new HttpGoogleCalendars(http, settings, Secret.ofUtf8(clientSecret), REQUEST_TIMEOUT);
    }

    /** The checked settings; throws, naming the setting and never its value, when one is missing or malformed. */
    static GoogleOAuthSettings settings(
            String provider,
            String clientId,
            String redirectUri,
            String clientSecret,
            String authorizeUrl,
            String tokenUrl,
            String revokeUrl,
            boolean workerEnabled) {
        boolean secretSet = clientSecret != null && !clientSecret.isBlank();
        if (!workerEnabled && secretSet) {
            throw new IllegalStateException(
                    "NORTHSTAR_GOOGLE_CLIENT_SECRET is set only on the worker; remove it from this process");
        }
        URI authorize = endpoint(authorizeUrl, "northstar.google.oauth.authorize-url");
        URI token = endpoint(tokenUrl, "northstar.google.oauth.token-url");
        URI revoke = endpoint(revokeUrl, "northstar.google.oauth.revoke-url");
        String chosen = provider == null ? "" : provider;
        return switch (chosen) {
            case "none", "" -> new GoogleOAuthSettings(false, null, null, authorize, token, revoke);
            case "google" -> {
                if (clientId == null || !CLIENT_ID.matcher(clientId).matches()) {
                    throw new IllegalStateException(
                            "NORTHSTAR_GOOGLE_CLIENT_ID is required when NORTHSTAR_GOOGLE_PROVIDER is google, as"
                                    + " Google's client ID");
                }
                URI redirect = redirect(redirectUri);
                if (workerEnabled && !secretSet) {
                    throw new IllegalStateException(
                            "NORTHSTAR_GOOGLE_CLIENT_SECRET is required on the worker when NORTHSTAR_GOOGLE_PROVIDER is"
                                    + " google");
                }
                if (workerEnabled && !CLIENT_SECRET.matcher(clientSecret).matches()) {
                    throw new IllegalStateException(
                            "NORTHSTAR_GOOGLE_CLIENT_SECRET must be 8 to 512 printable characters with no spaces");
                }
                yield new GoogleOAuthSettings(true, clientId, redirect, authorize, token, revoke);
            }
            default -> throw new IllegalStateException("NORTHSTAR_GOOGLE_PROVIDER must be none or google");
        };
    }

    /**
     * The redirect URL: https to a host, or http to localhost or a loopback address for local development; a path is
     * allowed, a query, fragment or credentials are not, as Google matches it exactly.
     */
    static URI redirect(String value) {
        String problem = "NORTHSTAR_GOOGLE_REDIRECT_URI is required when NORTHSTAR_GOOGLE_PROVIDER is google, as"
                + " https://host/path with no query, fragment or credentials";
        if (value == null || value.isBlank() || value.length() > 2048) throw new IllegalStateException(problem);
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(problem);
        }
        boolean bare = uri.getHost() != null
                && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
        boolean scheme = "https".equals(uri.getScheme())
                || ("http".equals(uri.getScheme()) && LOCAL_HOSTS.contains(uri.getHost()));
        if (!bare || !scheme) throw new IllegalStateException(problem);
        return uri;
    }

    /**
     * One of Google's addresses, pinned in application.properties: https with no query, fragment or credentials, or
     * plain http only to a literal loopback address (a test stand-in).
     */
    static URI endpoint(String value, String setting) {
        String problem = setting + " must be https://host/path with no query, fragment or credentials";
        if (value == null || value.isBlank()) throw new IllegalStateException(problem);
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(problem);
        }
        boolean bare = uri.getHost() != null
                && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null;
        boolean scheme = "https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && loopback(uri.getHost()));
        if (!bare || !scheme) throw new IllegalStateException(problem);
        return uri;
    }

    /** A literal loopback address: names are not resolved, so no lookup can make a host local. */
    private static boolean loopback(String host) {
        if (!host.matches("[0-9.]+|\\[[0-9a-fA-F:]+]")) return false;
        try {
            return InetAddress.getByName(host.replace("[", "").replace("]", "")).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
