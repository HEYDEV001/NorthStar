package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.jobs.PlatformJobHandler;
import com.northstar.jobs.PlatformJobRequest;
import com.northstar.jobs.RecurringPlatformJob;
import com.northstar.tenancy.TenantDirectory;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

/**
 * Every minute: asks the allowlisted lookup which tenants have a lead whose oldest unprocessed engine event is due (IDs
 * only, step 3.4a) and queues one {@link SweepTenantEvents} per tenant, which reads that tenant's events inside its own
 * scope. One sweep job per tenant per interval, so a slow sweep is not queued twice (as the webhook sweep of step 2.4a).
 */
@Component
public class EventSweeper extends PlatformJobHandler<SweepEvents> {

    static final Duration INTERVAL = Duration.ofMinutes(1);

    /** How long an event waits for the job queued with it (or its scheduled retry) before the sweep queues it again. */
    static final Duration GRACE = Duration.ofMinutes(2);

    private final TenantDirectory tenants;
    private final Jobs jobs;

    EventSweeper(TenantDirectory tenants, Jobs jobs) {
        this.tenants = tenants;
        this.jobs = jobs;
    }

    @Override
    protected void runForPlatform(SweepEvents request) {
        long interval = Instant.now().getEpochSecond() / INTERVAL.toSeconds();
        for (UUID tenantId : tenants.tenantsWithUnprocessedEvents(GRACE)) {
            jobs.enqueue(sweepJobIdFor(tenantId, interval), new SweepTenantEvents(tenantId));
        }
    }

    static UUID sweepJobIdFor(UUID tenantId, long interval) {
        return Jobs.jobId("sweep-tenant-events", tenantId, interval);
    }

    @Bean
    static RecurringPlatformJob unprocessedEventSweep() {
        return new RecurringPlatformJob() {
            @Override
            public String id() {
                return "sweep-unprocessed-events";
            }

            @Override
            public Duration interval() {
                return INTERVAL;
            }

            @Override
            public PlatformJobRequest request() {
                return new SweepEvents();
            }
        };
    }
}
