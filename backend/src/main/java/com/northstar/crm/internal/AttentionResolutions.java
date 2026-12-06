package com.northstar.crm.internal;

import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.Attention;
import com.northstar.workflow.MoveReason;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A member's Retry and Skip through the API (step 3.8b, workflow-spec.md section 10): {@link Attention#retry} and
 * {@link Attention#skip} with the request's Idempotency-Key (P21). In order: the kind (404 for a code that names none,
 * as for any item the caller cannot see); a Skip's reason (400); the key (400 when missing or malformed); then, in one
 * transaction, the key claimed with a new event's ID as its record, and the Retry or Skip. A repeat of the same request
 * answers with what it did; the same key with another request, or for a Retry or Skip the caller can no longer see, is
 * 422 {@code idempotency_key_reused}. A refused Retry or Skip rolls back, keeping no key.
 *
 * <p>Logs carry IDs and codes only, never the key.
 */
@Service
class AttentionResolutions {

    private static final Logger log = LoggerFactory.getLogger(AttentionResolutions.class);

    private final RequestKeys requestKeys;
    private final Attention attention;
    private final TransactionTemplate transactions;

    AttentionResolutions(RequestKeys requestKeys, Attention attention, PlatformTransactionManager transactionManager) {
        this.requestKeys = requestKeys;
        this.attention = attention;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    Attention.Resolved retry(String kindCode, UUID id, String idempotencyKey) {
        Objects.requireNonNull(id, "id");
        member();
        Attention.Kind kind = kind(kindCode, id);
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Retrying a step");
        String hash = RequestHash.of(RequestKeys.STEP_RETRY, kind.code(), id.toString());
        return claimed(RequestKeys.STEP_RETRY, key, hash, id, resolutionId -> attention.retry(kind, id, resolutionId));
    }

    Attention.Resolved skip(String kindCode, UUID id, SkipRequest request, String idempotencyKey) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(request, "request");
        member();
        Attention.Kind kind = kind(kindCode, id);
        MoveReason reason = request.moveReason();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Skipping a step");
        String hash = RequestHash.of(RequestKeys.STEP_SKIP, kind.code(), id.toString(), reason.code());
        return claimed(
                RequestKeys.STEP_SKIP, key, hash, id, resolutionId -> attention.skip(kind, id, reason, resolutionId));
    }

    /** What the Retry or Skip does once its key is claimed, under the event ID claimed with it. */
    private interface Resolution {
        Attention.Resolved apply(UUID resolutionId);
    }

    private Attention.Resolved claimed(String operation, String key, String hash, UUID id, Resolution resolution) {
        UUID resolutionId = UUID.randomUUID();
        return transactions.execute(status -> {
            switch (requestKeys.claim(operation, key, hash, resolutionId)) {
                case RequestKeys.Reused reused -> throw keyReused(id);
                case RequestKeys.Repeat repeat -> {
                    // Its lead may no longer be the caller's to see (reassigned since): the key cannot be used again.
                    log.info("attention.repeated operation={} id={}", operation, id);
                    return attention.resolution(repeat.targetId()).orElseThrow(() -> keyReused(id));
                }
                case RequestKeys.Claimed claimed -> {
                    return resolution.apply(claimed.targetId());
                }
            }
        });
    }

    private static Attention.Kind kind(String code, UUID id) {
        return Attention.Kind.of(code).orElseThrow(() -> new NotFoundException("attention_item", id));
    }

    private static void member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Steps are retried and skipped by admins and staff only");
        }
    }

    private static UnprocessableException keyReused(UUID id) {
        log.info("attention.refused id={} reason=idempotency_key_reused", id);
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }
}
