package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.jobs.TenantJobRequest;
import java.time.Instant;
import java.util.UUID;

/**
 * Fires one timer (step 3.6a, workflow-spec.md section 8) at its time: scheduled with the timer, again when quiet hours
 * move it, and by the timer sweep when its job seems lost. IDs only.
 */
public record FireTimer(UUID tenantId, UUID timerId) implements TenantJobRequest {

    /** The job that fires the timer at this time, so scheduling it again for the same time creates nothing. */
    static UUID jobIdFor(UUID timerId, Instant fireAt) {
        return Jobs.jobId("fire-timer", timerId, fireAt.toEpochMilli());
    }

    /** The sweep's job for a timer whose job seems lost, once per sweep interval. */
    static UUID sweepJobIdFor(UUID timerId, long interval) {
        return Jobs.jobId("fire-timer", timerId, "sweep", interval);
    }

    @Override
    public Class<FireTimerHandler> getJobRequestHandler() {
        return FireTimerHandler.class;
    }
}
