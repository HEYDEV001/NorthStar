package com.northstar.integrations.internal;

import com.northstar.workflow.ActionOutcome;
import java.util.List;
import java.util.Optional;

/**
 * Google OAuth and Calendar as the worker calls them (step 6.2a; integration-specs.md section 4). Three adapters:
 * {@link NoGoogleCalendars}, the default, which refuses every call as {@value #NOT_CONFIGURED}; {@link
 * HttpGoogleCalendars}, Google's real endpoints; and a deterministic fake in the tests. Step 6.3 adds free/busy and the
 * access token's refresh.
 *
 * <p>Only the worker calls these, outside any transaction, and nothing here logs a code, verifier, token or the client
 * secret. Failures are already classified, with fixed codes only.
 */
interface GoogleCalendars {

    /** When someone is busy, never what with. */
    String CALENDAR_FREEBUSY = "https://www.googleapis.com/auth/calendar.freebusy";

    /** Make a calendar, and write events only on calendars Northstar made. */
    String CALENDAR_APP_CREATED = "https://www.googleapis.com/auth/calendar.app.created";

    /** Exactly the scopes Northstar asks for, never more (decided 21 Dec 2026). */
    List<String> SCOPES = List.of(CALENDAR_FREEBUSY, CALENDAR_APP_CREATED);

    String NOT_CONFIGURED = "google_not_configured";

    /** Google rejected the code: used, expired or not issued for this client and redirect URL. */
    String CODE_REJECTED = "authorization_code_rejected";

    /** Google refused Northstar's own client (its ID or secret). */
    String CLIENT_REJECTED = "google_client_rejected";

    /** Google refused the request for any other reason. */
    String REQUEST_REJECTED = "google_request_rejected";

    /** Google answered with something that is not a token answer. */
    String RESPONSE_UNREADABLE = "google_response_unreadable";

    /** Google refused a revoke other than for a token that is already invalid. */
    String REVOKE_REJECTED = "google_revoke_rejected";

    /** What exchanging a code came to. */
    sealed interface Exchange {}

    /** Google granted tokens; the caller closes the grant. */
    record Granted(GoogleGrant grant) implements Exchange {}

    /** Google granted nothing: retryable (a timeout, network error, 429 or 5xx) or permanent. */
    record Refused(ActionOutcome.Failed failure) implements Exchange {}

    /**
     * Exchanges the code Google returned, with the PKCE verifier, the client secret and the configured redirect URL.
     * Google accepts a code once, so this is never retried.
     */
    Exchange exchange(String authorizationCode, String codeVerifier);

    /**
     * Revokes the token, and with it the whole grant, at Google. Empty when Google revoked it, or answered that the token
     * is already invalid; otherwise the failure.
     */
    Optional<ActionOutcome.Failed> revoke(Secret token);
}
