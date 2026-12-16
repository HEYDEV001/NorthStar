package com.northstar.ai.internal;

import com.northstar.api.ForbiddenException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The FAQ over the API (step 4.3a; workflow-spec.md section 11): an admin lists the entries, adds one, and edits,
 * deactivates or reactivates one, each write with an {@code Idempotency-Key} (P21). In one transaction per write: the
 * key is claimed in {@code request_keys} with the request's hash and the entry's ID, then the write is done; a write
 * that fails rolls the key back with it. A repeat answers with the entry as it is now and saves nothing, so a late
 * retry never overwrites a newer edit; the same key with another request is 422 {@code idempotency_key_reused}.
 *
 * <p>Logs carry IDs only, never a question, an answer, a hash or a key.
 */
@Service
class FaqEditor {

    private static final Logger log = LoggerFactory.getLogger(FaqEditor.class);

    private final FaqEntries entries;
    private final RequestKeys requestKeys;
    private final TransactionTemplate transactions;

    FaqEditor(FaqEntries entries, RequestKeys requestKeys, PlatformTransactionManager transactionManager) {
        this.entries = entries;
        this.requestKeys = requestKeys;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** A write's entry, and whether this request wrote it (false: a repeat of an earlier one with the same key). */
    record Written(FaqEntryView entry, boolean first) {}

    /** Only admins see or write the FAQ: 403 {@code admin_only} for anyone else, before a key is looked at. */
    static void requireAdmin() {
        if (TenantScope.require().role() != Role.ADMIN) {
            throw new ForbiddenException("admin_only", "Only an admin can do this");
        }
    }

    List<FaqEntryView> list() {
        requireAdmin();
        return transactions.execute(status -> entries.list());
    }

    Written create(String question, String answer, String idempotencyKey) {
        requireAdmin();
        Written written = write(
                RequestKeys.FAQ_CREATE,
                idempotencyKey,
                requestHash(RequestKeys.FAQ_CREATE, question, answer),
                UUID.randomUUID(),
                id -> entries.create(id, question, answer));
        log.info(
                written.first() ? "faq.entry_created faq_entry_id={}" : "faq.entry_create_repeated faq_entry_id={}",
                written.entry().id());
        return written;
    }

    Written update(UUID id, String question, String answer, boolean active, String idempotencyKey) {
        requireAdmin();
        Written written = write(
                RequestKeys.FAQ_UPDATE,
                idempotencyKey,
                requestHash(RequestKeys.FAQ_UPDATE, id.toString(), question, answer, Boolean.toString(active)),
                id,
                entry -> entries.update(entry, question, answer, active));
        log.info(
                written.first() ? "faq.entry_saved faq_entry_id={}" : "faq.entry_save_repeated faq_entry_id={}",
                written.entry().id());
        return written;
    }

    /** Claims the key and writes, in one transaction: the write when the key is new, the entry as it is on a repeat. */
    private Written write(
            String operation,
            String idempotencyKey,
            String requestHash,
            UUID entryId,
            Function<UUID, FaqEntryView> first) {
        return transactions.execute(status -> switch (requestKeys.claim(
                operation, idempotencyKey, requestHash, entryId)) {
            case RequestKeys.Reused reused ->
                throw new UnprocessableException(
                        "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
            case RequestKeys.Repeat earlier -> new Written(entries.get(earlier.targetId()), false);
            case RequestKeys.Claimed claimed -> new Written(first.apply(claimed.targetId()), true);
        });
    }

    /**
     * SHA-256, in lowercase hex, of the operation and the request's fields, each length-prefixed so no two requests
     * share an encoding (as manual lead entry's, step 2.10). Stored with the key, never logged.
     */
    private static String requestHash(String operation, String... fields) {
        StringBuilder canonical = new StringBuilder(operation).append(":v1");
        for (String field : fields) {
            canonical.append('|').append(field.length()).append(':').append(field);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is always available", impossible);
        }
    }
}
