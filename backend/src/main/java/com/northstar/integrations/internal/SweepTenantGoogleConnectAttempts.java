package com.northstar.integrations.internal;

import com.northstar.jobs.TenantJobRequest;
import java.util.UUID;

/** One tenant's Google connect attempts' sweep (step 6.2a). IDs only. */
public record SweepTenantGoogleConnectAttempts(UUID tenantId) implements TenantJobRequest {

    @Override
    public Class<TenantGoogleConnectSweeper> getJobRequestHandler() {
        return TenantGoogleConnectSweeper.class;
    }
}
