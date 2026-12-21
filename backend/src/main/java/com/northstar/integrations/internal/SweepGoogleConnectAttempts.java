package com.northstar.integrations.internal;

import com.northstar.jobs.PlatformJobRequest;

/**
 * The recurring Google connect attempts' sweep across tenants (step 6.2a): finds which tenants have attempts to tidy and
 * queues a {@link SweepTenantGoogleConnectAttempts} for each.
 */
public record SweepGoogleConnectAttempts() implements PlatformJobRequest {

    @Override
    public Class<GoogleConnectSweeper> getJobRequestHandler() {
        return GoogleConnectSweeper.class;
    }
}
