package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.jobs.TenantJobRequest;
import java.time.Instant;
import java.util.UUID;

/**
 * Fires one timer (step 3.6a, workflow-spec.md section 8) at its time: scheduled with the timer, again when quiet hours
 * move it, by the timer sweep when its job seems lost, and by a release after the business's paused automation held it
 * (step 3.8c). IDs only.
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

    /**
     * A release's job for a timer held while the business's automation was paused (step 3.8c), once per release: a
     * resume and the next one never share a job, and the timer still fires once (P1).
     */
    static UUID releaseJobIdFor(UUID timerId, Instant releasedAt) {
        return Jobs.jobId("fire-timer", timerId, "release", releasedAt.toEpochMilli());
    }

    @Override
    public Class<FireTimerHandler> getJobRequestHandler() {
        return FireTimerHandler.class;
    }
}
