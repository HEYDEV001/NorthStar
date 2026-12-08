package com.northstar.crm.internal;

import com.northstar.api.ForbiddenException;
import com.northstar.api.UnprocessableException;
import com.northstar.crm.internal.LeadResponses.LeadResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.DeleteReason;
import com.northstar.workflow.LeadAdministration;
import com.northstar.workflow.ReassignReason;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * An admin's reassignment and deletion of a lead through the API (step 3.9a, workflow-spec.md section 3):
 * {@link LeadAdministration} with the request's Idempotency-Key (P21). In order: the reason (400
 * {@code reason_invalid}); a staff member (403 {@code admin_only}, before the key); the key (400 when missing or
 * malformed); then, in one transaction, the key claimed and the change. A refused change rolls back, keeping no key.
 *
 * <p>A reassignment's key records its timeline row; a repeat answers with the lead as it is now, or 422
 * {@code idempotency_key_reused} when the caller can no longer see it (deleted since). A deletion's key records the
 * lead; a repeat answers 204 again. The same key with another request is 422 {@code idempotency_key_reused}.
 *
 * <p>Logs carry IDs and codes only, never the key.
 */
@Service
class LeadAdministrationRequests {

    private static final Logger log = LoggerFactory.getLogger(LeadAdministrationRequests.class);

    private final RequestKeys requestKeys;
    private final LeadAdministration administration;
    private final LeadViews views;
    private final TransactionTemplate transactions;

    LeadAdministrationRequests(
            RequestKeys requestKeys,
            LeadAdministration administration,
            LeadViews views,
            PlatformTransactionManager transactionManager) {
        this.requestKeys = requestKeys;
        this.administration = administration;
        this.views = views;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    LeadResponse reassign(UUID leadId, ReassignRequest request, String idempotencyKey) {
        Objects.requireNonNull(leadId, "leadId");
        ReassignReason reason = request.reassignReason();
        adminOnly(leadId, "reassign", "Only an admin may reassign a lead");
        String key = IdempotencyKeyHeader.require(idempotencyKey, "A reassignment");
        String hash = RequestHash.of(
                RequestKeys.LEAD_REASSIGN,
                leadId.toString(),
                request.membershipId().toString(),
                reason.code());
        return transactions.execute(status -> {
            switch (requestKeys.claim(RequestKeys.LEAD_REASSIGN, key, hash, UUID.randomUUID())) {
                case RequestKeys.Reused reused -> throw keyReused(leadId, "reassign");
                case RequestKeys.Repeat repeat -> {
                    log.info("lead.reassign_repeated lead_id={}", leadId);
                    return views.lead(leadId).orElseThrow(() -> keyReused(leadId, "reassign"));
                }
                case RequestKeys.Claimed claimed -> {
                    administration.reassign(leadId, request.membershipId(), reason, claimed.targetId());
                    return views.lead(leadId)
                            .orElseThrow(
                                    () -> new IllegalStateException("A lead just reassigned is visible to admins"));
                }
            }
        });
    }

    void delete(UUID leadId, DeleteLeadRequest request, String idempotencyKey) {
        Objects.requireNonNull(leadId, "leadId");
        DeleteReason reason = request.deleteReason();
        adminOnly(leadId, "delete", "Only an admin may delete a lead");
        String key = IdempotencyKeyHeader.require(idempotencyKey, "A deletion");
        String hash = RequestHash.of(RequestKeys.LEAD_DELETE, leadId.toString(), reason.code());
        transactions.executeWithoutResult(status -> {
            switch (requestKeys.claim(RequestKeys.LEAD_DELETE, key, hash, leadId)) {
                case RequestKeys.Reused reused -> throw keyReused(leadId, "delete");
                case RequestKeys.Repeat repeat -> log.info("lead.delete_repeated lead_id={}", leadId);
                case RequestKeys.Claimed claimed -> administration.delete(leadId, reason);
            }
        });
    }

    private static void adminOnly(UUID leadId, String operation, String message) {
        TenantContext context = TenantScope.require();
        if (context.role() == Role.ADMIN) return;
        if (context.role() != Role.STAFF) {
            throw new IllegalStateException("Leads are changed by hand by admins and staff only");
        }
        log.info("lead.{}_refused lead_id={} reason=admin_only", operation, leadId);
        throw new ForbiddenException("admin_only", message);
    }

    private static UnprocessableException keyReused(UUID leadId, String operation) {
        log.info("lead.{}_refused lead_id={} reason=idempotency_key_reused", operation, leadId);
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }
}
