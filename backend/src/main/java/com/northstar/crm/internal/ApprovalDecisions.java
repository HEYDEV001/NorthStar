package com.northstar.crm.internal;

import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.MoveReason;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A member's decision on an action waiting for review through the API (step 3.7b, workflow-spec.md section 9):
 * {@link Approvals} with the request's Idempotency-Key (P21). In order: a rejection's reason (400 {@code reason_invalid})
 * or an edit's fields (400 {@code edit_invalid}, {@code text_too_long}, step 3.7c);
 * the key (400 when missing or malformed); then, in one transaction, the key claimed with the action as its record, and
 * the decision. A repeat of the same request answers with the action as it is now and decides nothing; the same key
 * with another request, or for an action the caller can no longer see, is 422 {@code idempotency_key_reused}. A refused
 * decision rolls back, keeping no key.
 *
 * <p>Logs carry IDs and codes only, never the key.
 */
@Service
class ApprovalDecisions {

    private static final Logger log = LoggerFactory.getLogger(ApprovalDecisions.class);

    private final RequestKeys requestKeys;
    private final Approvals approvals;
    private final TransactionTemplate transactions;

    ApprovalDecisions(RequestKeys requestKeys, Approvals approvals, PlatformTransactionManager transactionManager) {
        this.requestKeys = requestKeys;
        this.approvals = approvals;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    Approvals.Decided approve(UUID actionId, String idempotencyKey) {
        Objects.requireNonNull(actionId, "actionId");
        member();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Approving an action");
        String hash = RequestHash.of(RequestKeys.ACTION_APPROVE, actionId.toString());
        return decide(RequestKeys.ACTION_APPROVE, actionId, key, hash, () -> approvals.approve(actionId));
    }

    Approvals.Decided reject(UUID actionId, RejectRequest request, String idempotencyKey) {
        Objects.requireNonNull(actionId, "actionId");
        member();
        MoveReason reason = request.moveReason();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Rejecting an action");
        String hash = RequestHash.of(RequestKeys.ACTION_REJECT, actionId.toString(), reason.code());
        return decide(RequestKeys.ACTION_REJECT, actionId, key, hash, () -> approvals.reject(actionId, reason));
    }

    Approvals.Decided edit(UUID actionId, EditRequest request, String idempotencyKey) {
        Objects.requireNonNull(actionId, "actionId");
        member();
        ClientMessages.Edit edit = request.toEdit();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Editing an action");
        String hash = RequestHash.of(
                RequestKeys.ACTION_EDIT, request.hashFields(actionId).toArray(String[]::new));
        return decide(RequestKeys.ACTION_EDIT, actionId, key, hash, () -> approvals.edit(actionId, edit));
    }

    private Approvals.Decided decide(
            String operation, UUID actionId, String key, String hash, Supplier<Approvals.Decided> decision) {
        return transactions.execute(status -> {
            switch (requestKeys.claim(operation, key, hash, actionId)) {
                case RequestKeys.Reused reused -> throw keyReused(actionId);
                case RequestKeys.Repeat repeat -> {
                    // Its lead may no longer be the caller's to see (reassigned since): the key cannot be used again.
                    log.info("approval.repeated action_id={} operation={}", actionId, operation);
                    return approvals.find(repeat.targetId()).orElseThrow(() -> keyReused(actionId));
                }
                case RequestKeys.Claimed claimed -> {
                    return decision.get();
                }
            }
        });
    }

    private static void member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Actions waiting for review are decided by admins and staff only");
        }
    }

    private static UnprocessableException keyReused(UUID actionId) {
        log.info("approval.refused action_id={} reason=idempotency_key_reused", actionId);
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }
}
