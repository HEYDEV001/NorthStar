package com.northstar.workflow.internal;

import com.northstar.jobs.TenantJobRequest;
import java.util.UUID;

/**
 * One tenant's engine-event sweep (step 3.4a): a safety net for processing jobs lost between a commit and their
 * creation, workers that died mid-job, and retries whose job was lost. IDs only.
 */
public record SweepTenantEvents(UUID tenantId) implements TenantJobRequest {

    @Override
    public Class<TenantEventSweeper> getJobRequestHandler() {
        return TenantEventSweeper.class;
    }
}
