package com.northstar.crm.internal;

import com.northstar.api.ForbiddenException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.HeldAutomation;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The business's automation switch through the API (step 3.8c, workflow-spec.md section 13). Admins and staff see it;
 * only an admin pauses or resumes it (403 {@code admin_only} for staff), with the request's Idempotency-Key (P21), in
 * one transaction: the key claimed (the record is the business), the switch set, and on a resume what was held released
 * ({@link HeldAutomation#release}), so the release commits with the switch or not at all. A repeat of the same request
 * changes nothing again and answers with the switch as it is then. Neither request has a body, so its hash is its
 * operation alone and a key is never reused with another request; the claim's {@code Reused} answer stays a 422. The
 * answer also says whether the platform's switch is paused (step 3.8d), which holds the business whatever its own says
 * and which no endpoint here changes.
 *
 * <p>Logs carry IDs and codes only, never the key.
 */
@Service
class BusinessAutomation {

    private static final Logger log = LoggerFactory.getLogger(BusinessAutomation.class);

    /**
     * The switch as the API answers it: the business's own, paused or running, since when and by whom; whether the
     * platform's is paused; and how many sends are held, by either.
     */
    record AutomationResponse(boolean paused, Instant pausedAt, UUID pausedBy, boolean platformPaused, int heldSends) {}

    private final AutomationSwitch automation;
    private final HeldAutomation held;
    private final RequestKeys requestKeys;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;

    BusinessAutomation(
            AutomationSwitch automation,
            HeldAutomation held,
            RequestKeys requestKeys,
            PlatformTransactionManager transactionManager) {
        this.automation = automation;
        this.held = held;
        this.requestKeys = requestKeys;
        this.transactions = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    AutomationResponse state() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("The automation switch is shown to admins and staff only");
        }
        return readOnly.execute(status -> view());
    }

    AutomationResponse pause(String idempotencyKey) {
        return change(RequestKeys.AUTOMATION_PAUSE, idempotencyKey, "Pausing automation", () -> automation.pause());
    }

    AutomationResponse resume(String idempotencyKey) {
        return change(RequestKeys.AUTOMATION_RESUME, idempotencyKey, "Resuming automation", () -> {
            automation.resume();
            HeldAutomation.Released released = held.release();
            log.info("automation.resume released_actions={} queued_timers={}", released.actions(), released.timers());
        });
    }

    private AutomationResponse change(String operation, String idempotencyKey, String what, Runnable work) {
        UUID tenant = admin();
        String key = IdempotencyKeyHeader.require(idempotencyKey, what);
        String hash = RequestHash.of(operation);
        return transactions.execute(status -> {
            switch (requestKeys.claim(operation, key, hash, tenant)) {
                case RequestKeys.Reused reused -> {
                    log.info("automation.refused operation={} reason=idempotency_key_reused", operation);
                    throw new UnprocessableException(
                            "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
                }
                case RequestKeys.Repeat repeat -> log.info("automation.repeated operation={}", operation);
                case RequestKeys.Claimed claimed -> work.run();
            }
            return view();
        });
    }

    private AutomationResponse view() {
        AutomationSwitch.State state = automation.state();
        return new AutomationResponse(
                state.paused(),
                state.pausedAt(),
                state.pausedByMembershipId(),
                state.platformPaused(),
                held.heldSends());
    }

    private static UUID admin() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN) throw new ForbiddenException("admin_only", "Only an admin can do this");
        return context.tenantId();
    }
}
