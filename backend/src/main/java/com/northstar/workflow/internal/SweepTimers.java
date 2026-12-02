package com.northstar.workflow.internal;

import com.northstar.jobs.PlatformJobRequest;

/** The recurring sweep across tenants (step 3.6a): finds which tenants have timers whose job seems lost. */
public record SweepTimers() implements PlatformJobRequest {

    @Override
    public Class<TimerSweeper> getJobRequestHandler() {
        return TimerSweeper.class;
    }
}
