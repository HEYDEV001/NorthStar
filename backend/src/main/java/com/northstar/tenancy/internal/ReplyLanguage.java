package com.northstar.tenancy.internal;

import com.northstar.api.ForbiddenException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Whether the business replies in the client's language ({@code tenants.reply_in_client_language}, step 4.5c, W5;
 * workflow-spec.md section 11): an admin sets it, with the request's Idempotency-Key (P21). In one transaction: the key
 * claimed (the record is the business), the business's row locked, the setting changed and audited. Setting it to what
 * it already is changes and audits nothing; a repeat answers with the setting as it is then, so a late retry never
 * undoes a newer change; the same key with the other value is 422 {@code idempotency_key_reused}.
 *
 * <p>Native SQL with the tenant bound from the scope (RLS shows each tenant only its own row, and lets only an admin
 * update it). Logs carry codes only, never the key.
 */
@Service
class ReplyLanguage {

    private static final Logger log = LoggerFactory.getLogger(ReplyLanguage.class);

    static final String AUDIT = "business.reply_language_changed";
    static final String BUSINESS_LANGUAGE = "business_language";
    static final String CLIENT_LANGUAGE = "client_language";

    private static final String READ = "select reply_in_client_language from northstar.tenants where id = ?";
    private static final String LOCK = READ + " for update";
    private static final String SET = "update northstar.tenants set reply_in_client_language = ? where id = ?";

    /** The setting as the API answers it. */
    record ReplyLanguageResponse(boolean replyInClientLanguage) {}

    private final JdbcClient jdbc;
    private final RequestKeys requestKeys;
    private final AuditTrail audit;
    private final TransactionTemplate transactions;

    ReplyLanguage(
            JdbcClient jdbc, RequestKeys requestKeys, AuditTrail audit, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.requestKeys = requestKeys;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    ReplyLanguageResponse set(boolean replyInClientLanguage, String idempotencyKey) {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN) throw new ForbiddenException("admin_only", "Only an admin can do this");
        UUID tenant = context.tenantId();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Setting the reply language");
        String hash = requestHash(replyInClientLanguage);
        return transactions.execute(status -> {
            switch (requestKeys.claim(RequestKeys.BUSINESS_REPLY_LANGUAGE, key, hash, tenant)) {
                case RequestKeys.Reused reused ->
                    throw new UnprocessableException(
                            "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
                case RequestKeys.Repeat repeat -> log.info("business.reply_language_repeated");
                case RequestKeys.Claimed claimed -> change(tenant, replyInClientLanguage);
            }
            return new ReplyLanguageResponse(read(READ, tenant));
        });
    }

    private void change(UUID tenant, boolean replyInClientLanguage) {
        boolean before = read(LOCK, tenant);
        if (before == replyInClientLanguage) return;
        if (jdbc.sql(SET).param(replyInClientLanguage).param(tenant).update() != 1) {
            throw new IllegalStateException("A locked business's reply language did not change");
        }
        audit.recordChange(AUDIT, "tenants", tenant, code(before), code(replyInClientLanguage));
        log.info("business.reply_language_changed to={}", code(replyInClientLanguage));
    }

    private boolean read(String sql, UUID tenant) {
        return jdbc.sql(sql)
                .param(tenant)
                .query(Boolean.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
    }

    private static String code(boolean replyInClientLanguage) {
        return replyInClientLanguage ? CLIENT_LANGUAGE : BUSINESS_LANGUAGE;
    }

    /** SHA-256, in lowercase hex, of the operation and the value asked for, encoded as the other writes' hashes are. */
    private static String requestHash(boolean replyInClientLanguage) {
        String value = Boolean.toString(replyInClientLanguage);
        String canonical = RequestKeys.BUSINESS_REPLY_LANGUAGE + ":v1|" + value.length() + ":" + value;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is always available", impossible);
        }
    }
}
