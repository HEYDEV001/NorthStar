package com.northstar.workflow.internal;

import com.northstar.jobs.TenantJobRequest;
import java.util.UUID;

/**
 * One tenant's timer sweep (step 3.6a): a safety net for fire jobs lost between a commit and their creation, and for
 * workers that died before running them. IDs only.
 */
public record SweepTenantTimers(UUID tenantId) implements TenantJobRequest {

    @Override
    public Class<TenantTimerSweeper> getJobRequestHandler() {
        return TenantTimerSweeper.class;
    }
}
