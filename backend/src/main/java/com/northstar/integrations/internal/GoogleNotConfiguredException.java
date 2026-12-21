package com.northstar.integrations.internal;

import com.northstar.api.ApiException;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * Connecting Google asked of a process where Google is not configured ({@code NORTHSTAR_GOOGLE_PROVIDER=none}, step
 * 6.2a): 503 {@code google_not_configured}.
 */
final class GoogleNotConfiguredException extends ApiException {

    GoogleNotConfiguredException() {
        super(
                HttpStatus.SERVICE_UNAVAILABLE,
                GoogleCalendars.NOT_CONFIGURED,
                "Connecting Google is not configured here",
                Map.of());
    }
}
