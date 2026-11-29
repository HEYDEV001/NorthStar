package com.northstar.workflow.internal;

import com.northstar.jobs.PlatformJobRequest;

/** The recurring sweep across tenants (step 3.4a): finds which tenants have due engine events and queues a sweep each. */
public record SweepEvents() implements PlatformJobRequest {

    @Override
    public Class<EventSweeper> getJobRequestHandler() {
        return EventSweeper.class;
    }
}
