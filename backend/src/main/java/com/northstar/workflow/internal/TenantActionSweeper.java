package com.northstar.workflow.internal;

import com.northstar.jobs.TenantJobHandler;
import com.northstar.tenancy.TenantDirectory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One tenant's action sweep, run by the worker as the system actor in that tenant (step 1.10): queues the due actions'
 * jobs. Since step 3.8c it first releases a running business's held actions (the backstop for a claim that read the
 * switch just before a resume committed, and for those a resume found locked), in their own transaction, so the due
 * ones queued after it include them. Since step 3.8d it is also what releases them after the platform's resume.
 */
@Component
public class TenantActionSweeper extends TenantJobHandler<SweepTenantActions> {

    private final ActionExecutor executor;
    private final HeldAutomationService held;
    private final TransactionTemplate transactions;

    TenantActionSweeper(
            TenantDirectory tenants,
            ActionExecutor executor,
            HeldAutomationService held,
            PlatformTransactionManager transactionManager) {
        super(tenants);
        this.executor = executor;
        this.held = held;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    protected void runForTenant(SweepTenantActions request) {
        transactions.executeWithoutResult(status -> held.releaseHeldActions());
        executor.queueDue();
    }
}
