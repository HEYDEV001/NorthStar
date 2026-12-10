package com.northstar.tenancy.internal;

import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** {@link AuditTrail} over audit_log. Joins the caller's transaction; the repository refuses work without one. */
@Service
class AuditTrailService implements AuditTrail {

    private final AuditLogRepository auditLog;

    AuditTrailService(AuditLogRepository auditLog) {
        this.auditLog = auditLog;
    }

    @Override
    public void record(String action, String targetTable, UUID targetId) {
        auditLog.save(new AuditLogEntry(actor(), action, targetTable, targetId));
    }

    @Override
    public void recordChange(String action, String targetTable, UUID targetId, String from, String to) {
        auditLog.save(AuditLogEntry.change(actor(), action, targetTable, targetId, from, to));
    }

    @Override
    public void recordChange(String action, String targetTable, UUID targetId, String from, String to, String reason) {
        auditLog.save(AuditLogEntry.change(actor(), action, targetTable, targetId, from, to, reason));
    }

    @Override
    public void recordIdChange(String action, String targetTable, UUID targetId, UUID from, UUID to, String reason) {
        auditLog.save(AuditLogEntry.idChange(actor(), action, targetTable, targetId, from, to, reason));
    }

    /**
     * The system and webhook actors have no profile, so their entries name no user (actor_user_id references
     * user_profiles).
     */
    private static UUID actor() {
        TenantContext context = TenantScope.require();
        return context.hasUser() ? context.userId() : null;
    }
}
