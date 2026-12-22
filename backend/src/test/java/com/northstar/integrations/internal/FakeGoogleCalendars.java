package com.northstar.integrations.internal;

import com.northstar.fakes.FakeClock;
import com.northstar.fakes.FakeProvider;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test-only (step 6.2a): Google OAuth as the connect flow sees it, deterministic. A code's tokens are derived from the
 * code ({@link #refreshTokenFor}, {@link #accessTokenFor}), so a test knows exactly which value must never leak. By
 * default an exchange grants exactly the two Calendar scopes with a refresh token; a test can grant other scopes or none
 * of the refresh token per code. Failures, delays, timeouts, hangs, 429s, 5xx and auth failures come from the 1.11 kit,
 * scripted through {@link #exchanges()} by {@link #exchangeKey} and {@link #revokes()} by {@link #revokeKey}.
 *
 * <p>Every exchange it sees lands in {@link #exchanged()} with the verifier and the tenant scope it ran in, and every
 * token it revokes in {@link #revoked()}. It lives beside the handler because the adapter interface and {@link Secret}
 * are package-private.
 */
final class FakeGoogleCalendars implements GoogleCalendars {

    /** One exchange the fake saw. */
    record Exchanged(String code, String verifier, UUID tenantId) {}

    private final FakeProvider exchanges;
    private final FakeProvider revokes;
    private final Map<String, Set<String>> scopes = new ConcurrentHashMap<>();
    private final Set<String> withoutRefresh = ConcurrentHashMap.newKeySet();
    private final List<Exchanged> exchanged = new CopyOnWriteArrayList<>();
    private final List<String> revoked = new CopyOnWriteArrayList<>();

    FakeGoogleCalendars(FakeClock clock) {
        this.exchanges = new FakeProvider(clock, false);
        this.revokes = new FakeProvider(clock, true);
    }

    static String exchangeKey(String code) {
        return "google-exchange:" + code;
    }

    static String revokeKey(String token) {
        return "google-revoke:" + token;
    }

    /** The refresh token the fake grants for a code. */
    static String refreshTokenFor(String code) {
        return "fake-google-refresh-" + OAuthValues.sha256Hex(code).substring(0, 40);
    }

    /** The access token the fake grants for a code. */
    static String accessTokenFor(String code) {
        return "fake-google-access-" + OAuthValues.sha256Hex(code).substring(0, 40);
    }

    FakeProvider exchanges() {
        return exchanges;
    }

    FakeProvider revokes() {
        return revokes;
    }

    /** Google grants these scopes, and only these, for this code. */
    void grantScopes(String code, Set<String> granted) {
        scopes.put(code, Set.copyOf(granted));
    }

    /** Google sends no refresh token for this code. */
    void withoutRefreshToken(String code) {
        withoutRefresh.add(code);
    }

    List<Exchanged> exchanged() {
        return List.copyOf(exchanged);
    }

    List<Exchanged> exchanged(String code) {
        return exchanged.stream().filter(e -> e.code().equals(code)).toList();
    }

    List<String> revoked() {
        return List.copyOf(revoked);
    }

    @Override
    public Exchange exchange(String authorizationCode, String codeVerifier) {
        UUID tenant = TenantScope.current().map(TenantContext::tenantId).orElse(null);
        exchanged.add(new Exchanged(authorizationCode, codeVerifier, tenant));
        ActionOutcome outcome = exchanges.call(exchangeKey(authorizationCode), () -> {});
        return switch (outcome) {
            case ActionOutcome.Succeeded succeeded ->
                new Granted(new GoogleGrant(
                        withoutRefresh.contains(authorizationCode)
                                ? null
                                : Secret.ofUtf8(refreshTokenFor(authorizationCode)),
                        Secret.ofUtf8(accessTokenFor(authorizationCode)),
                        scopes.getOrDefault(authorizationCode, Set.copyOf(SCOPES))));
            case ActionOutcome.Failed failed -> new Refused(failed);
        };
    }

    @Override
    public Optional<ActionOutcome.Failed> revoke(Secret token) {
        String value = token.utf8();
        ActionOutcome outcome = revokes.call(revokeKey(value), () -> revoked.add(value));
        return switch (outcome) {
            case ActionOutcome.Succeeded succeeded -> Optional.empty();
            case ActionOutcome.Failed failed -> Optional.of(failed);
        };
    }
}
