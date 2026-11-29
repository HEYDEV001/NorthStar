package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.jobs.TenantJobRequest;
import java.util.UUID;

/**
 * Processes the queue an engine event is in (step 3.4a): its lead's unprocessed events, oldest first, or the event
 * alone when it has no lead. Queued once for every event stored ({@link EngineEventsService}), again for each retry and
 * by the sweep. IDs only.
 */
public record ProcessEngineEvent(UUID tenantId, UUID eventId) implements TenantJobRequest {

    /** One job per stored event, so queueing it again creates nothing. */
    static UUID jobIdFor(UUID eventId) {
        return Jobs.jobId("engine-event", eventId);
    }

    /**
     * The retry after this failed attempt (1-based). JobRunr's own retries are off and it skips an ID it already has, so
     * each retry needs an ID of its own.
     */
    static UUID retryJobIdFor(UUID eventId, int failedAttempt) {
        return Jobs.jobId("engine-event", eventId, "retry", failedAttempt);
    }

    /** The sweep's job for a lead whose oldest event is due, once per sweep interval. */
    static UUID sweepJobIdFor(UUID eventId, long interval) {
        return Jobs.jobId("engine-event", eventId, "sweep", interval);
    }

    /** A long queue going on after a full batch, named by the batch's last event. */
    static UUID continueJobIdFor(UUID lastEventId) {
        return Jobs.jobId("engine-event", lastEventId, "continue");
    }

    @Override
    public Class<ProcessEngineEventHandler> getJobRequestHandler() {
        return ProcessEngineEventHandler.class;
    }
}
