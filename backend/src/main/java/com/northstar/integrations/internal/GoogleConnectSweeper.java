package com.northstar.integrations.internal;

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
 * Every minute: asks the allowlisted lookup which tenants have Google connect attempts to tidy (IDs only) and queues one
 * {@link SweepTenantGoogleConnectAttempts} per tenant, which works inside that tenant's own scope (step 6.2a, as the
 * webhook sweep of step 2.4a). One sweep job per tenant per interval, so a slow sweep is not queued twice.
 */
@Component
public class GoogleConnectSweeper extends PlatformJobHandler<SweepGoogleConnectAttempts> {

    static final Duration INTERVAL = Duration.ofMinutes(1);

    private final TenantDirectory tenants;
    private final Jobs jobs;

    GoogleConnectSweeper(TenantDirectory tenants, Jobs jobs) {
        this.tenants = tenants;
        this.jobs = jobs;
    }

    @Override
    protected void runForPlatform(SweepGoogleConnectAttempts request) {
        long interval = Instant.now().getEpochSecond() / INTERVAL.toSeconds();
        for (UUID tenantId : tenants.tenantsWithGoogleConnectAttemptsToSweep()) {
            jobs.enqueue(sweepJobIdFor(tenantId, interval), new SweepTenantGoogleConnectAttempts(tenantId));
        }
    }

    static UUID sweepJobIdFor(UUID tenantId, long interval) {
        return Jobs.jobId("sweep-google-connect-attempts", tenantId, interval);
    }

    @Bean
    static RecurringPlatformJob googleConnectAttemptsSweep() {
        return new RecurringPlatformJob() {
            @Override
            public String id() {
                return "sweep-google-connect-attempts";
            }

            @Override
            public Duration interval() {
                return INTERVAL;
            }

            @Override
            public PlatformJobRequest request() {
                return new SweepGoogleConnectAttempts();
            }
        };
    }
}
