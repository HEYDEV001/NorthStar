package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.jobs.TenantJobHandler;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One tenant's timer sweep, run by the worker as the system actor in that tenant (step 3.6a). Reads the timers still
 * scheduled {@link TimerSweeper#GRACE} after their fire time ({@link TimerRows#due}) and queues each one's fire job once
 * per sweep interval; the job fires it once however often it runs (P1). Jobs are created after the transaction commits
 * ({@link Jobs}). While the business's automation is paused (step 3.8c) it leaves the timers that message the client
 * alone, as their jobs hold them; a resume queues them. Logs carry counts only.
 */
@Component
public class TenantTimerSweeper extends TenantJobHandler<SweepTenantTimers> {

    private static final Logger log = LoggerFactory.getLogger(TenantTimerSweeper.class);

    /** At most this many timers per sweep, oldest first; a full batch is logged as a backlog. */
    static final int BATCH = 2000;

    private final TimerRows rows;
    private final AutomationSwitch automation;
    private final Jobs jobs;
    private final TransactionTemplate transactions;

    TenantTimerSweeper(
            TenantDirectory tenants,
            TimerRows rows,
            AutomationSwitch automation,
            Jobs jobs,
            PlatformTransactionManager transactionManager) {
        super(tenants);
        this.rows = rows;
        this.automation = automation;
        this.jobs = jobs;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    protected void runForTenant(SweepTenantTimers request) {
        UUID tenantId = TenantScope.require().tenantId();
        long interval = Instant.now().getEpochSecond() / TimerSweeper.INTERVAL.toSeconds();
        Integer queued = transactions.execute(status -> {
            List<String> held = automation.held() ? StageTimers.CLIENT_FACING : List.of();
            List<UUID> due = rows.due(TimerSweeper.GRACE, held, BATCH);
            for (UUID timer : due) {
                jobs.enqueue(FireTimer.sweepJobIdFor(timer, interval), new FireTimer(tenantId, timer));
            }
            return due.size();
        });
        if (queued != null && queued >= BATCH) log.warn("timer.sweep_backlog batch={}", BATCH);
        log.info("timer.swept queued={}", queued);
    }
}
