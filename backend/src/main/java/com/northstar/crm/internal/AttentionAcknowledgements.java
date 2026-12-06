package com.northstar.crm.internal;

import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.Attention;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A member's Acknowledge through the API (step 3.8a, workflow-spec.md section 10): {@link Attention#acknowledge} with
 * the request's Idempotency-Key (P21). In order: the kind (404 for a code that names none, as for any item the caller
 * cannot see); the key (400 when missing or malformed); then, in one transaction, the key claimed with a new
 * acknowledgement's ID as its record, and the acknowledgement. A repeat of the same request answers with the
 * acknowledgement it made; the same key with another request, or for an acknowledgement the caller can no longer see,
 * is 422 {@code idempotency_key_reused}. A refused acknowledgement rolls back, keeping no key.
 *
 * <p>Logs carry IDs and codes only, never the key.
 */
@Service
class AttentionAcknowledgements {

    private static final Logger log = LoggerFactory.getLogger(AttentionAcknowledgements.class);

    private final RequestKeys requestKeys;
    private final Attention attention;
    private final TransactionTemplate transactions;

    AttentionAcknowledgements(
            RequestKeys requestKeys, Attention attention, PlatformTransactionManager transactionManager) {
        this.requestKeys = requestKeys;
        this.attention = attention;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    Attention.Acknowledged acknowledge(String kindCode, UUID id, String idempotencyKey) {
        Objects.requireNonNull(id, "id");
        member();
        Attention.Kind kind =
                Attention.Kind.of(kindCode).orElseThrow(() -> new NotFoundException("attention_item", id));
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Acknowledging an item");
        String hash = RequestHash.of(RequestKeys.ATTENTION_ACKNOWLEDGE, kind.code(), id.toString());
        UUID acknowledgementId = UUID.randomUUID();
        return transactions.execute(status -> {
            switch (requestKeys.claim(RequestKeys.ATTENTION_ACKNOWLEDGE, key, hash, acknowledgementId)) {
                case RequestKeys.Reused reused -> throw keyReused(id);
                case RequestKeys.Repeat repeat -> {
                    // Its lead may no longer be the caller's to see (reassigned since): the key cannot be used again.
                    log.info("attention.repeated kind={} id={}", kind.code(), id);
                    return attention.acknowledgement(repeat.targetId()).orElseThrow(() -> keyReused(id));
                }
                case RequestKeys.Claimed claimed -> {
                    return attention.acknowledge(kind, id, claimed.targetId());
                }
            }
        });
    }

    private static void member() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Items that need attention are acknowledged by admins and staff only");
        }
    }

    private static UnprocessableException keyReused(UUID id) {
        log.info("attention.refused id={} reason=idempotency_key_reused", id);
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }
}
