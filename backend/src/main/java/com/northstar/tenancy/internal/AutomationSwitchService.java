package com.northstar.tenancy.internal;

import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link AutomationSwitch} (step 3.8c). Native SQL on the business's own row, with the tenant bound from the scope (RLS
 * shows each tenant only its own row, and lets only an admin update it), read with the platform's one row (step 3.8d,
 * readable by every app_user caller, written by no app role). MANDATORY: it runs inside the caller's
 * transaction, so a resume's release commits with the switch. A pause or resume locks the row first, so two at once
 * are one after the other and the second finds what the first left. Logs carry IDs and codes only.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class AutomationSwitchService implements AutomationSwitch {

    private static final Logger log = LoggerFactory.getLogger(AutomationSwitchService.class);

    // The platform's switch is read in a sub-select, so the lock below takes the business's row only.
    private static final String READ = """
            select t.automation_paused_at, t.automation_paused_by_membership_id,
                   exists (select from northstar.platform_automation p where p.paused_at is not null) as platform_paused
            from northstar.tenants t where t.id = ?""";

    private static final String LOCK = READ + " for update of t";

    private static final String PAUSE = """
            update northstar.tenants set automation_paused_at = now(), automation_paused_by_membership_id = ?
            where id = ? and automation_paused_at is null""";

    private static final String RESUME = """
            update northstar.tenants set automation_paused_at = null, automation_paused_by_membership_id = null
            where id = ? and automation_paused_at is not null""";

    private final JdbcClient jdbc;
    private final TenantDirectory directory;
    private final AuditTrail audit;

    AutomationSwitchService(JdbcClient jdbc, TenantDirectory directory, AuditTrail audit) {
        this.jdbc = jdbc;
        this.directory = directory;
        this.audit = audit;
    }

    @Override
    public boolean held() {
        return read(READ, tenant()).held();
    }

    @Override
    public State state() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("The automation switch is shown to admins and staff");
        }
        return read(READ, context.tenantId());
    }

    @Override
    public Change pause() {
        UUID tenant = admin("pauses");
        UUID membership = directory
                .currentMembershipId()
                .orElseThrow(() -> new IllegalStateException("Only an admin with an active membership pauses"));
        if (read(LOCK, tenant).paused()) return new Change(read(READ, tenant), false);
        if (jdbc.sql(PAUSE).param(membership).param(tenant).update() != 1) {
            throw new IllegalStateException("A locked running business did not pause");
        }
        audit.recordChange(PAUSED_AUDIT, "tenants", tenant, RUNNING, PAUSED);
        log.info("business.automation_paused membership_id={}", membership);
        return new Change(read(READ, tenant), true);
    }

    @Override
    public Change resume() {
        UUID tenant = admin("resumes");
        if (!read(LOCK, tenant).paused()) return new Change(read(READ, tenant), false);
        if (jdbc.sql(RESUME).param(tenant).update() != 1) {
            throw new IllegalStateException("A locked paused business did not resume");
        }
        audit.recordChange(RESUMED_AUDIT, "tenants", tenant, PAUSED, RUNNING);
        log.info("business.automation_resumed");
        return new Change(read(READ, tenant), true);
    }

    private State read(String sql, UUID tenant) {
        return jdbc.sql(sql)
                .param(tenant)
                .query((row, n) -> {
                    OffsetDateTime at = row.getObject("automation_paused_at", OffsetDateTime.class);
                    UUID by = row.getObject("automation_paused_by_membership_id", UUID.class);
                    boolean platform = row.getBoolean("platform_paused");
                    return at == null
                            ? new State(false, null, null, platform)
                            : new State(true, at.toInstant(), by, platform);
                })
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
    }

    private static UUID admin(String verb) {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN) throw new IllegalStateException("Only an admin " + verb + " automation");
        return Objects.requireNonNull(context.tenantId());
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }
}
