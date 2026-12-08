package com.northstar.workflow.internal;

import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadTimers;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** {@link LeadTimers} (step 3.9a): the lead's scheduled timers, as the caller sees them (timers_staff_assigned). */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadTimersService implements LeadTimers {

    private final TimerRows timers;

    LeadTimersService(TimerRows timers) {
        this.timers = timers;
    }

    @Override
    public List<OpenTimer> open(UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("A lead's page is read by admins and staff only");
        }
        return timers.scheduledOf(leadId);
    }
}
