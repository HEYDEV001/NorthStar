package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.HeldAutomation;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link HeldAutomation} (step 3.8c). A release locks the held actions in ID order, skipping any another transaction
 * holds (workflow-spec.md section 6: it never waits on another path's order), and changes each through
 * {@link Action#unblock}, as a template coming back does (step 2.8c); their jobs, and the held timers', are created
 * only once the caller's transaction commits ({@link Jobs}). MANDATORY: a resume's release commits with the switch, or
 * not at all. At most {@value #BATCH} actions and as many timers per release; the action sweep and the timer sweep take
 * what is left. Logs carry IDs and counts only.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class HeldAutomationService implements HeldAutomation {

    private static final Logger log = LoggerFactory.getLogger(HeldAutomationService.class);

    static final int BATCH = 2000;

    private final ActionRepository actions;
    private final TimerRows timers;
    private final AutomationSwitch automation;
    private final Jobs jobs;

    HeldAutomationService(ActionRepository actions, TimerRows timers, AutomationSwitch automation, Jobs jobs) {
        this.actions = actions;
        this.timers = timers;
        this.automation = automation;
        this.jobs = jobs;
    }

    @Override
    public int heldSends() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem() && context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Held sends are counted for admins, staff and the system actor");
        }
        return Math.toIntExact(actions.countHeld(context.tenantId()));
    }

    @Override
    public Released release() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem() && context.role() != Role.ADMIN) {
            throw new IllegalStateException("Held automation is released by a resume or the system actor's sweep");
        }
        UUID tenant = Objects.requireNonNull(context.tenantId());
        if (automation.held()) return new Released(0, 0);
        Instant now = ActionExecutor.now();
        int released = releaseActions(tenant, now);
        List<UUID> due = timers.pastDueOfTypes(StageTimers.CLIENT_FACING, BATCH);
        for (UUID timer : due) {
            jobs.enqueue(FireTimer.releaseJobIdFor(timer, now), new FireTimer(tenant, timer));
        }
        log.info("automation.released actions={} timers={}", released, due.size());
        return new Released(released, due.size());
    }

    /**
     * The action sweep's backstop (step 3.8c): releases the held actions of a running business, the ones a resume found
     * locked or a claim held just after it; nothing while the business or the platform is paused. It is also how the
     * platform's resume (step 3.8d), which queues nothing, releases each business's held actions. The timer sweep needs
     * none: once the business runs, it fires a held timer whose job is past its time like any other. The system actor.
     * Returns how many.
     */
    int releaseHeldActions() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("The action sweep runs as the system actor");
        if (automation.held()) return 0;
        int released = releaseActions(Objects.requireNonNull(context.tenantId()), ActionExecutor.now());
        if (released > 0) log.info("automation.released actions={} timers=0 at=sweep", released);
        return released;
    }

    private int releaseActions(UUID tenant, Instant now) {
        List<Action> held = actions.findHeldLocked(tenant, BATCH);
        for (Action action : held) {
            action.unblock(now);
            ExecuteAction job = new ExecuteAction(tenant, action.getId());
            // A kept time still ahead gives the job ID it was first scheduled with, so that job runs it and no other.
            if (action.getNextAttemptAt().isAfter(now)) {
                jobs.schedule(ActionExecutor.jobIdFor(action), action.getNextAttemptAt(), job);
            } else {
                jobs.enqueue(ActionExecutor.jobIdFor(action), job);
            }
            log.info(
                    "action.released action_id={} type={} next_attempt_at={}",
                    action.getId(),
                    action.getType(),
                    action.getNextAttemptAt());
        }
        return held.size();
    }
}
