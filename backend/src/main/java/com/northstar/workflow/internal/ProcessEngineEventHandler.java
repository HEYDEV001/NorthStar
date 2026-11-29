package com.northstar.workflow.internal;

import com.northstar.jobs.TenantJobHandler;
import com.northstar.tenancy.TenantDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The job for an engine event (step 3.4a), run by the worker as the system actor in the event's tenant: the
 * {@link EventProcessor} processes the queue the event is in. Running it twice changes nothing (P1): a processed event
 * is never processed again. A job naming an event its tenant does not have is a bug, and it fails loudly (P9), as does
 * one without a tenant (P10, {@link TenantJobHandler}).
 */
@Component
public class ProcessEngineEventHandler extends TenantJobHandler<ProcessEngineEvent> {

    private static final Logger log = LoggerFactory.getLogger(ProcessEngineEventHandler.class);

    private final EventProcessor processor;

    ProcessEngineEventHandler(TenantDirectory tenants, EventProcessor processor) {
        super(tenants);
        this.processor = processor;
    }

    @Override
    protected void runForTenant(ProcessEngineEvent request) {
        if (!processor.process(request.eventId())) {
            log.error("engine.event_missing event_id={}", request.eventId());
            throw new IllegalStateException("Engine event not found in the job's tenant");
        }
    }
}
