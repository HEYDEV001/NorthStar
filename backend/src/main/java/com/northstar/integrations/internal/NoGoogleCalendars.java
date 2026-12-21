package com.northstar.integrations.internal;

import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import java.util.Optional;

/**
 * {@link GoogleCalendars} when Google is not configured ({@code NORTHSTAR_GOOGLE_PROVIDER=none}, the default), and on
 * every process with the worker off, which never calls Google: every call fails as {@value #NOT_CONFIGURED}, without
 * any network call.
 */
final class NoGoogleCalendars implements GoogleCalendars {

    private static final ActionOutcome.Failed NOT_CONFIGURED_FAILURE =
            new ActionOutcome.Failed(FailureClass.PERMANENT, NOT_CONFIGURED, null);

    @Override
    public Exchange exchange(String authorizationCode, String codeVerifier) {
        return new Refused(NOT_CONFIGURED_FAILURE);
    }

    @Override
    public Optional<ActionOutcome.Failed> revoke(Secret token) {
        return Optional.of(NOT_CONFIGURED_FAILURE);
    }

    @Override
    public String toString() {
        return "NoGoogleCalendars";
    }
}
