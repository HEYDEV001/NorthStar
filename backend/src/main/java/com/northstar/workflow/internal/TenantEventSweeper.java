package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.jobs.TenantJobHandler;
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
 * One tenant's engine-event sweep, run by the worker as the system actor in that tenant (step 3.4a). Reads each lead's
 * oldest unprocessed event that is due ({@link EngineEventRows#dueHeads}) and queues its processing job once per sweep
 * interval; the job then processes the lead's queue. Jobs are created after the transaction commits ({@link Jobs}).
 * Logs carry counts only.
 */
@Component
public class TenantEventSweeper extends TenantJobHandler<SweepTenantEvents> {

    private static final Logger log = LoggerFactory.getLogger(TenantEventSweeper.class);

    /** At most this many leads per sweep, oldest first; a full batch is logged as a backlog. */
    static final int BATCH = 2000;

    private final EngineEventRows rows;
    private final Jobs jobs;
    private final TransactionTemplate transactions;

    TenantEventSweeper(
            TenantDirectory tenants, EngineEventRows rows, Jobs jobs, PlatformTransactionManager transactionManager) {
        super(tenants);
        this.rows = rows;
        this.jobs = jobs;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    protected void runForTenant(SweepTenantEvents request) {
        UUID tenantId = TenantScope.require().tenantId();
        long interval = Instant.now().getEpochSecond() / EventSweeper.INTERVAL.toSeconds();
        Integer queued = transactions.execute(status -> {
            List<UUID> due = rows.dueHeads(EventSweeper.GRACE, BATCH);
            for (UUID head : due) {
                jobs.enqueue(ProcessEngineEvent.sweepJobIdFor(head, interval), new ProcessEngineEvent(tenantId, head));
            }
            return due.size();
        });
        if (queued != null && queued >= BATCH) log.warn("engine.event_sweep_backlog batch={}", BATCH);
        log.info("engine.events_swept queued={}", queued);
    }
}
