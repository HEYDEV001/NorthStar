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
 * Every minute: asks the allowlisted lookup which tenants have a timer still scheduled {@link #GRACE} after its fire
 * time (IDs only, step 3.6a) and queues one {@link SweepTenantTimers} per tenant, which reads that tenant's timers inside
 * its own scope. One sweep job per tenant per interval, as the engine-event sweep does.
 */
@Component
public class TimerSweeper extends PlatformJobHandler<SweepTimers> {

    static final Duration INTERVAL = Duration.ofMinutes(1);

    /** How long a timer may stay scheduled past its fire time before the sweep fires it again. */
    static final Duration GRACE = Duration.ofMinutes(2);

    private final TenantDirectory tenants;
    private final Jobs jobs;

    TimerSweeper(TenantDirectory tenants, Jobs jobs) {
        this.tenants = tenants;
        this.jobs = jobs;
    }

    @Override
    protected void runForPlatform(SweepTimers request) {
        long interval = Instant.now().getEpochSecond() / INTERVAL.toSeconds();
        for (UUID tenantId : tenants.tenantsWithDueTimers(GRACE)) {
            jobs.enqueue(sweepJobIdFor(tenantId, interval), new SweepTenantTimers(tenantId));
        }
    }

    static UUID sweepJobIdFor(UUID tenantId, long interval) {
        return Jobs.jobId("sweep-tenant-timers", tenantId, interval);
    }

    @Bean
    static RecurringPlatformJob dueTimerSweep() {
        return new RecurringPlatformJob() {
            @Override
            public String id() {
                return "sweep-due-timers";
            }

            @Override
            public Duration interval() {
                return INTERVAL;
            }

            @Override
            public PlatformJobRequest request() {
                return new SweepTimers();
            }
        };
    }
}
