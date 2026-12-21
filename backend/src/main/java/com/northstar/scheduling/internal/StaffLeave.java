package com.northstar.scheduling.internal;

import com.northstar.api.BadRequestException;
import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Members' leave ({@code staff_leave}, step 6.1b; workflow-spec.md section 5, Skills, leave and working hours): whole
 * days in the business's timezone (P22), during which the member is not assigned. Admins mark any active member on
 * leave, list everyone's and cancel one; every member lists their own, its reason included. A leave ends today or
 * later, may have started earlier, lasts at most {@value #MAX_DAYS} days and never overlaps another of the member's that
 * is not cancelled; its dates change by cancelling it and adding another. Each write takes the request's
 * Idempotency-Key (P21) and is audited ({@code leave.created}, {@code leave.cancelled}).
 *
 * <p>A membership that is not an active member of this business, and a leave of another business, is a 404 (P9).
 * Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7). Logs carry IDs only, never a reason.
 */
@Service
class StaffLeave {

    private static final Logger log = LoggerFactory.getLogger(StaffLeave.class);

    static final int MAX_DAYS = 366;
    static final int MAX_REASON = 200;
    static final String CREATED = "leave.created";
    static final String CANCELLED = "leave.cancelled";

    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private static final String LOCK = """
            select pg_catalog.pg_advisory_xact_lock(
              pg_catalog.hashtext('northstar.staff_leave'), pg_catalog.hashtext(cast(? as text)))""";

    private static final String COLUMNS = """
            id, membership_id, starts_on, ends_on, reason, created_by, created_at, cancelled_at, cancelled_by""";

    private static final String ONE =
            "select " + COLUMNS + " from northstar.staff_leave where tenant_id = ? and id = ?";

    private static final String LIST = "select " + COLUMNS + """
             from northstar.staff_leave
            where tenant_id = ? and ends_on >= ? and (cast(? as uuid) is null or membership_id = ?)
            order by starts_on, created_at, id""";

    private static final String OVERLAPPING = """
            select id from northstar.staff_leave
            where tenant_id = ? and membership_id = ? and cancelled_at is null and starts_on <= ? and ends_on >= ?
            order by starts_on limit 1""";

    private static final String INSERT = """
            insert into northstar.staff_leave (id, tenant_id, membership_id, starts_on, ends_on, reason, created_by)
            values (?, ?, ?, ?, ?, ?, ?)""";

    private static final String CANCEL = """
            update northstar.staff_leave set cancelled_at = now(), cancelled_by = ?
            where tenant_id = ? and id = ? and cancelled_at is null""";

    /** A leave as the API answers it; dates are yyyy-MM-dd in the business's timezone. */
    record LeaveView(
            UUID id,
            UUID membershipId,
            String startsOn,
            String endsOn,
            String reason,
            UUID createdBy,
            Instant createdAt,
            Instant cancelledAt,
            UUID cancelledBy) {

        @Override
        public String toString() {
            return "LeaveView[id=" + id + "]";
        }
    }

    /** A write's leave, and whether this request wrote it (false: a repeat of an earlier one with the same key). */
    record Written(LeaveView leave, boolean first) {}

    private final JdbcClient jdbc;
    private final TenantDirectory directory;
    private final TenantSettings settings;
    private final RequestKeys requestKeys;
    private final AuditTrail audit;
    private final TransactionTemplate transactions;

    StaffLeave(
            JdbcClient jdbc,
            TenantDirectory directory,
            TenantSettings settings,
            RequestKeys requestKeys,
            AuditTrail audit,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.directory = directory;
        this.settings = settings;
        this.requestKeys = requestKeys;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** The caller's own leave ending on or after {@code from} (today in the business's timezone when null). */
    List<LeaveView> own(String from) {
        TenantScope.require();
        LocalDate first = date(from, "from");
        UUID member = directory
                .currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
        return transactions.execute(status -> list(member, first));
    }

    /** Everyone's leave, or one member's, ending on or after {@code from}, for an admin. */
    List<LeaveView> all(UUID member, String from) {
        StaffSkills.requireAdmin();
        LocalDate first = date(from, "from");
        return transactions.execute(status -> list(member, first));
    }

    /** Marks a member on leave; the dates are yyyy-MM-dd, the reason optional. */
    Written create(UUID member, String startsOn, String endsOn, String reason, String idempotencyKey) {
        StaffSkills.requireAdmin();
        LocalDate starts = date(startsOn, "startsOn");
        LocalDate ends = date(endsOn, "endsOn");
        if (starts == null || ends == null) throw invalid("A leave has startsOn and endsOn");
        if (ends.isBefore(starts))
            throw new BadRequestException("leave_dates_invalid", "A leave ends on or after it starts");
        if (ChronoUnit.DAYS.between(starts, ends) + 1 > MAX_DAYS) {
            throw new BadRequestException("leave_too_long", "A leave lasts at most " + MAX_DAYS + " days");
        }
        if (reason != null) {
            if (reason.isBlank()) throw invalid("A leave's reason has text, or is left out");
            if (reason.codePointCount(0, reason.length()) > MAX_REASON) {
                throw invalid("A leave's reason is at most " + MAX_REASON + " characters");
            }
        }
        String hash = RequestHashes.of(
                RequestKeys.LEAVE_CREATE,
                member.toString(),
                starts.toString(),
                ends.toString(),
                reason == null ? "-" : "+" + reason);
        Written written = transactions.execute(status -> switch (requestKeys.claim(
                RequestKeys.LEAVE_CREATE, idempotencyKey, hash, UUID.randomUUID())) {
            case RequestKeys.Reused reused -> throw reused();
            case RequestKeys.Repeat earlier -> new Written(get(earlier.targetId()), false);
            case RequestKeys.Claimed claimed ->
                new Written(insert(claimed.targetId(), member, starts, ends, reason), true);
        });
        log.info(
                written.first()
                        ? "leave.created leave_id={} membership_id={}"
                        : "leave.create_repeated leave_id={}" + " membership_id={}",
                written.leave().id(),
                written.leave().membershipId());
        return written;
    }

    /**
     * Cancels a leave that has not ended; one already cancelled is answered as it is, and one that has ended is a 409
     * {@code leave_ended}.
     */
    LeaveView cancel(UUID leaveId, String idempotencyKey) {
        StaffSkills.requireAdmin();
        String hash = RequestHashes.of(RequestKeys.LEAVE_CANCEL, leaveId.toString());
        return transactions.execute(
                status -> switch (requestKeys.claim(RequestKeys.LEAVE_CANCEL, idempotencyKey, hash, leaveId)) {
                    case RequestKeys.Reused reused -> throw reused();
                    case RequestKeys.Repeat earlier -> get(earlier.targetId());
                    case RequestKeys.Claimed claimed -> cancelOnce(leaveId);
                });
    }

    private LeaveView insert(UUID id, UUID member, LocalDate starts, LocalDate ends, String reason) {
        if (!directory.lockActiveMembership(member)) throw new NotFoundException("membership", member);
        if (ends.isBefore(today())) {
            throw new UnprocessableException("leave_in_past", "A leave ends today or later");
        }
        UUID tenant = tenant();
        jdbc.sql(LOCK).param(member).query((rs, row) -> true).single();
        jdbc.sql(OVERLAPPING)
                .param(tenant)
                .param(member)
                .param(Date.valueOf(ends))
                .param(Date.valueOf(starts))
                .query(UUID.class)
                .optional()
                .ifPresent(clash -> {
                    throw new ConflictException(
                            "leave_overlaps",
                            "This member is already on leave on some of these days",
                            Map.of("leaveId", clash));
                });
        UUID admin = directory
                .currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
        jdbc.sql(INSERT)
                .param(id)
                .param(tenant)
                .param(member)
                .param(Date.valueOf(starts))
                .param(Date.valueOf(ends))
                .param(reason)
                .param(admin)
                .update();
        audit.record(CREATED, "staff_leave", id);
        return get(id);
    }

    private LeaveView cancelOnce(UUID leaveId) {
        LeaveView leave = get(leaveId);
        if (leave.cancelledAt() != null) return leave;
        if (LocalDate.parse(leave.endsOn()).isBefore(today())) {
            throw new ConflictException("leave_ended", "A leave that has ended cannot be cancelled");
        }
        UUID admin = directory
                .currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
        // Another admin may have cancelled it meanwhile: then this changes nothing and is not audited.
        if (jdbc.sql(CANCEL).param(admin).param(tenant()).param(leaveId).update() == 1) {
            audit.record(CANCELLED, "staff_leave", leaveId);
            log.info("leave.cancelled leave_id={} membership_id={}", leaveId, leave.membershipId());
        }
        return get(leaveId);
    }

    private List<LeaveView> list(UUID member, LocalDate from) {
        LocalDate first = from != null ? from : today();
        return jdbc.sql(LIST)
                .param(tenant())
                .param(Date.valueOf(first))
                .param(member)
                .param(member)
                .query((rs, row) -> view(rs))
                .list();
    }

    private LeaveView get(UUID id) {
        return jdbc.sql(ONE)
                .param(tenant())
                .param(id)
                .query((rs, row) -> view(rs))
                .optional()
                .orElseThrow(() -> new NotFoundException("leave", id));
    }

    private static LeaveView view(ResultSet rs) throws SQLException {
        OffsetDateTime cancelledAt = rs.getObject("cancelled_at", OffsetDateTime.class);
        return new LeaveView(
                rs.getObject("id", UUID.class),
                rs.getObject("membership_id", UUID.class),
                rs.getObject("starts_on", LocalDate.class).toString(),
                rs.getObject("ends_on", LocalDate.class).toString(),
                rs.getString("reason"),
                rs.getObject("created_by", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                cancelledAt == null ? null : cancelledAt.toInstant(),
                rs.getObject("cancelled_by", UUID.class));
    }

    /** Today in the business's timezone (P22). */
    private LocalDate today() {
        return LocalDate.now(settings.timezone());
    }

    /** A yyyy-MM-dd date, or null when absent; anything else is a 400 {@code validation_failed}. */
    private static LocalDate date(String value, String name) {
        if (value == null) return null;
        if (!DATE.matcher(value).matches()) throw invalid(name + " is a date as yyyy-MM-dd");
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid(name + " is not a date that exists");
        }
    }

    private static UnprocessableException reused() {
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException("validation_failed", message);
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }
}
