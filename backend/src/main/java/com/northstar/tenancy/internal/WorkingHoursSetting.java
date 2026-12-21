package com.northstar.tenancy.internal;

import com.northstar.api.BadRequestException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.tenancy.WorkingHours;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DayOfWeek;
import java.util.HexFormat;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The business's working hours ({@code tenants.working_hours}, step 6.1b; workflow-spec.md section 5): admins read and
 * set them, in the business's timezone; staff get 403 {@code admin_only}, as with every setting. Setting them takes the
 * request's Idempotency-Key (P21) and, in one transaction, claims the key (the record is the business), locks the
 * business's row, stores the week and audits {@code business.working_hours_changed}. Setting what is already in force
 * changes and audits nothing; a repeat answers with the hours as they are then, so a late retry never undoes a newer
 * change; the same key with another week is 422 {@code idempotency_key_reused}.
 *
 * <p>Native SQL with the tenant bound from the scope: RLS shows each tenant only its own row, and lets only an admin
 * update it. Logs carry codes only.
 */
@Service
class WorkingHoursSetting {

    private static final Logger log = LoggerFactory.getLogger(WorkingHoursSetting.class);

    static final String AUDIT = "business.working_hours_changed";

    private static final String LOCK = "select id from northstar.tenants where id = ? for update";
    private static final String SET = "update northstar.tenants set working_hours = cast(? as jsonb) where id = ?";

    /** The working hours as the API answers them, with the timezone they are in. */
    record WorkingHoursResponse(String timezone, WorkingHoursBody days) {}

    private final JdbcClient jdbc;
    private final TenantSettings settings;
    private final RequestKeys requestKeys;
    private final AuditTrail audit;
    private final TransactionTemplate transactions;

    WorkingHoursSetting(
            JdbcClient jdbc,
            TenantSettings settings,
            RequestKeys requestKeys,
            AuditTrail audit,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.requestKeys = requestKeys;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    static void requireAdmin() {
        if (TenantScope.require().role() != Role.ADMIN) {
            throw new ForbiddenException("admin_only", "Only an admin can do this");
        }
    }

    WorkingHoursResponse get() {
        requireAdmin();
        return transactions.execute(status -> response());
    }

    WorkingHoursResponse set(WorkingHoursBody body, String idempotencyKey) {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN) throw new ForbiddenException("admin_only", "Only an admin can do this");
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Setting the working hours");
        WorkingHours hours;
        try {
            hours = body.toWorkingHours();
        } catch (IllegalArgumentException invalid) {
            throw new BadRequestException("working_hours_invalid", invalid.getMessage());
        }
        String json = json(hours);
        UUID tenant = context.tenantId();
        return transactions.execute(status -> {
            switch (requestKeys.claim(RequestKeys.BUSINESS_WORKING_HOURS, key, requestHash(json), tenant)) {
                case RequestKeys.Reused reused ->
                    throw new UnprocessableException(
                            "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
                case RequestKeys.Repeat repeat -> log.info("business.working_hours_repeated");
                case RequestKeys.Claimed claimed -> change(tenant, hours, json);
            }
            return response();
        });
    }

    private void change(UUID tenant, WorkingHours hours, String json) {
        jdbc.sql(LOCK)
                .param(tenant)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
        if (settings.workingHours().equals(hours)) return;
        if (jdbc.sql(SET).param(json).param(tenant).update() != 1) {
            throw new IllegalStateException("A locked business's working hours did not change");
        }
        audit.record(AUDIT, "tenants", tenant);
        log.info("business.working_hours_changed");
    }

    private WorkingHoursResponse response() {
        return new WorkingHoursResponse(settings.timezone().getId(), WorkingHoursBody.of(settings.workingHours()));
    }

    /**
     * The stored form: every day, monday to sunday, each a list of {"start", "end"}. Only times the record checked reach
     * it, so it is built as text.
     */
    static String json(WorkingHours hours) {
        StringBuilder json = new StringBuilder("{");
        for (DayOfWeek day : DayOfWeek.values()) {
            if (day != DayOfWeek.MONDAY) json.append(", ");
            json.append('"').append(WorkingHours.name(day)).append("\": [");
            boolean first = true;
            for (WorkingHours.Range range : hours.on(day)) {
                if (!first) json.append(", ");
                json.append("{\"start\": \"")
                        .append(range.start())
                        .append("\", \"end\": \"")
                        .append(range.end())
                        .append("\"}");
                first = false;
            }
            json.append(']');
        }
        return json.append('}').toString();
    }

    /** SHA-256, in lowercase hex, of the operation and the week asked for, encoded as the other writes' hashes are. */
    private static String requestHash(String json) {
        String canonical = RequestKeys.BUSINESS_WORKING_HOURS + ":v1|" + json.length() + ":" + json;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is always available", impossible);
        }
    }
}
