package com.northstar.integrations.internal;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Google OAuth as this process is configured for it (step 6.2a, integration-specs.md sections 4 and 7): whether Google
 * is configured at all ({@code NORTHSTAR_GOOGLE_PROVIDER=google}), the client ID, the redirect URL and Google's pinned
 * addresses. Holds no secret: the client secret is the worker's alone, and only {@link HttpGoogleCalendars} holds it.
 * Built and checked by {@link GoogleConfiguration}.
 */
record GoogleOAuthSettings(
        boolean configured, String clientId, URI redirectUri, URI authorizeUrl, URI tokenUrl, URI revokeUrl) {

    /** The URL a member is sent to, asking for the two Calendar scopes only (integration-specs.md section 4). */
    URI authorizationUrl(String state, String codeChallenge) {
        if (!configured) throw new IllegalStateException("Google is not configured");
        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", clientId);
        query.put("redirect_uri", redirectUri.toString());
        query.put("scope", String.join(" ", GoogleCalendars.SCOPES));
        query.put("state", state);
        query.put("code_challenge", codeChallenge);
        query.put("code_challenge_method", "S256");
        query.put("access_type", "offline");
        query.put("prompt", "consent");
        query.put("include_granted_scopes", "false");
        return URI.create(authorizeUrl + "?" + form(query));
    }

    /** Form or query encoding: each name and value percent-encoded as UTF-8, joined with {@code &}. */
    static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(field -> encode(field.getKey()) + "=" + encode(field.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
