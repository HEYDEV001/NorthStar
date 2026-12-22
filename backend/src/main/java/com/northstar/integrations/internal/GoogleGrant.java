package com.northstar.integrations.internal;

import java.util.Objects;
import java.util.Set;

/**
 * What Google granted for a code (step 6.2a): the refresh token (null when Google sent none), the access token, and the
 * scopes Google says it granted, from its token answer. The tokens exist only in the worker's memory, as {@link Secret}s
 * that print as redacted; {@link #close()} wipes both. Use it in try-with-resources.
 */
final class GoogleGrant implements AutoCloseable {

    private final Secret refreshToken;
    private final Secret accessToken;
    private final Set<String> scopes;

    GoogleGrant(Secret refreshToken, Secret accessToken, Set<String> scopes) {
        this.refreshToken = refreshToken;
        this.accessToken = Objects.requireNonNull(accessToken, "accessToken");
        this.scopes = Set.copyOf(scopes);
    }

    /** The refresh token, or null when Google sent none. */
    Secret refreshToken() {
        return refreshToken;
    }

    Secret accessToken() {
        return accessToken;
    }

    Set<String> scopes() {
        return scopes;
    }

    /** The token that revokes the whole grant: the refresh token when there is one, otherwise the access token. */
    Secret revocable() {
        return refreshToken != null ? refreshToken : accessToken;
    }

    @Override
    public void close() {
        if (refreshToken != null) refreshToken.close();
        accessToken.close();
    }

    @Override
    public String toString() {
        return "GoogleGrant[scopes=" + scopes + ", refreshToken=" + (refreshToken != null) + "]";
    }
}
