package com.northstar.integrations.internal;

import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code google_connect_attempts} (step 6.2a; data-model.md section 9): native SQL with bind parameters and an explicit
 * tenant filter on top of RLS (D7), in the caller's transaction (MANDATORY). The database sets both lifetimes and keeps
 * the status moving forward (the table's trigger); this class only asks.
 *
 * <p>The code and the verifier pass through here as bind parameters only: never into a log, an exception or a record's
 * {@code toString()}.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class GoogleConnectAttempts {

    static final String STARTED = "started";
    static final String CODE_RECEIVED = "code_received";
    static final String EXCHANGING = "exchanging";
    static final String CONNECTED = "connected";
    static final String FAILED = "failed";
    static final String REPLACED = "replaced";
    static final String EXPIRED = "expired";

    /** A code past its 10 minutes, found by the worker or the sweep. */
    static final String CODE_EXPIRED = "authorization_code_expired";

    /** An exchange still running after {@link #INTERRUPTED_AFTER}: the worker stopped mid-exchange. */
    static final String EXCHANGE_INTERRUPTED = "exchange_interrupted";

    static final String INTERRUPTED_AFTER = "15 minutes";
    static final String KEPT_FOR = "30 days";

    // One member's starts, one at a time, so replacing the open attempt and inserting the next never race.
    private static final String LOCK_MEMBER = """
            select pg_catalog.pg_advisory_xact_lock(
              pg_catalog.hashtext('northstar.google_connect_attempts'), pg_catalog.hashtext(cast(? as text)))""";

    private static final String REPLACE_OPEN = """
            update northstar.google_connect_attempts
            set status = 'replaced', code_verifier = null, authorization_code = null
            where tenant_id = ? and membership_id = ? and target_membership_id is not distinct from cast(? as uuid)
              and status in ('started', 'code_received')""";

    private static final String INSERT = """
            insert into northstar.google_connect_attempts
              (tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status)
            values (?, ?, cast(? as uuid), ?, ?, 'started')
            returning id, state_expires_at""";

    private static final String LOCK_OPEN_STATE = """
            select id, membership_id, target_membership_id from northstar.google_connect_attempts
            where tenant_id = ? and state_hash = ? and status = 'started' and state_expires_at > now()
            for update""";

    private static final String RECEIVE_CODE = """
            update northstar.google_connect_attempts
            set status = 'code_received', authorization_code = ?, action_id = ?
            where tenant_id = ? and id = ? and status = 'started'""";

    private static final String COLUMNS = """
            id, membership_id, target_membership_id, status, result_code, connection_id, created_at""";

    private static final String FIND =
            "select " + COLUMNS + " from northstar.google_connect_attempts where tenant_id = ? and id = ?";

    private static final String LOCK_FOR_CLAIM = """
            select id, membership_id, target_membership_id, status, authorization_code, code_verifier,
                   code_expires_at <= now() as code_expired
            from northstar.google_connect_attempts
            where tenant_id = ? and id = ?
            for update""";

    private static final String TO_EXCHANGING = """
            update northstar.google_connect_attempts
            set status = 'exchanging', authorization_code = null, code_verifier = null
            where tenant_id = ? and id = ? and status = 'code_received'""";

    private static final String FAIL = """
            update northstar.google_connect_attempts
            set status = 'failed', result_code = ?, authorization_code = null, code_verifier = null
            where tenant_id = ? and id = ? and status in ('code_received', 'exchanging')
            returning id""";

    private static final String CONNECT = """
            update northstar.google_connect_attempts
            set status = 'connected', connection_id = ?
            where tenant_id = ? and id = ? and status = 'exchanging'""";

    private static final String EXPIRE_STATES = """
            update northstar.google_connect_attempts
            set status = 'expired', code_verifier = null
            where tenant_id = ? and status = 'started' and state_expires_at <= now()""";

    private static final String EXPIRED_CODES = """
            update northstar.google_connect_attempts
            set status = 'failed', result_code = 'authorization_code_expired', authorization_code = null,
                code_verifier = null
            where tenant_id = ? and status = 'code_received' and code_expires_at <= now()
            returning id""";

    private static final String INTERRUPTED = """
            update northstar.google_connect_attempts
            set status = 'failed', result_code = 'exchange_interrupted'
            where tenant_id = ? and status = 'exchanging' and updated_at <= now() - cast(? as interval)
            returning id""";

    private static final String DELETE_OLD = """
            delete from northstar.google_connect_attempts
            where tenant_id = ? and created_at <= now() - cast(? as interval)
              and status not in ('started', 'code_received', 'exchanging')""";

    /** An attempt as the API reports it: never the state, verifier or code. */
    record Attempt(
            UUID id,
            UUID membershipId,
            UUID targetMembershipId,
            String status,
            String resultCode,
            UUID connectionId,
            Instant createdAt) {}

    /** A new attempt, when its state expires (the database's clock), and how many open attempts it replaced. */
    record Started(UUID id, Instant expiresAt, int replaced) {}

    /** An open, unexpired attempt found by its state, locked for this transaction. */
    record OpenState(UUID id, UUID membershipId, UUID targetMembershipId) {}

    /** What the worker found when it came to take an attempt's code. */
    sealed interface Claim {}

    /** No such attempt (deleted by the sweep, or never there). */
    record Missing() implements Claim {}

    /** The attempt is not waiting for the worker: it already ran, or was replaced, or failed. */
    record NotWaiting(String status) implements Claim {}

    /** The code was past its 10 minutes: the attempt is now failed. */
    record CodeExpired() implements Claim {}

    /** Taken: the attempt is now exchanging, and its code and verifier are cleared in the database. */
    record Claimed(UUID id, UUID membershipId, UUID targetMembershipId, String code, String verifier) implements Claim {

        @Override
        public String toString() {
            return "Claimed[id=" + id + "]";
        }
    }

    private final JdbcClient jdbc;

    GoogleConnectAttempts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Replaces the member's own open attempt for this calendar, if any, and starts a new one. */
    Started start(UUID membershipId, UUID targetMembershipId, String stateHash, String verifier) {
        UUID tenant = tenant();
        jdbc.sql(LOCK_MEMBER).param(membershipId).query((rs, row) -> true).single();
        int replaced = jdbc.sql(REPLACE_OPEN)
                .param(tenant)
                .param(membershipId)
                .param(targetMembershipId)
                .update();
        return jdbc.sql(INSERT)
                .param(tenant)
                .param(membershipId)
                .param(targetMembershipId)
                .param(stateHash)
                .param(verifier)
                .query((rs, row) -> new Started(
                        rs.getObject("id", UUID.class),
                        rs.getObject("state_expires_at", OffsetDateTime.class).toInstant(),
                        replaced))
                .single();
    }

    /** The open, unexpired attempt this state started, locked; empty for any other state. */
    Optional<OpenState> lockOpenState(String stateHash) {
        return jdbc.sql(LOCK_OPEN_STATE)
                .param(tenant())
                .param(stateHash)
                .query((rs, row) -> new OpenState(
                        rs.getObject("id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("target_membership_id", UUID.class)))
                .optional();
    }

    /** Stores the code on a started attempt with the action that will exchange it; the database sets its expiry. */
    void receiveCode(UUID attemptId, String code, UUID actionId) {
        int changed = jdbc.sql(RECEIVE_CODE)
                .param(code)
                .param(actionId)
                .param(tenant())
                .param(attemptId)
                .update();
        if (changed != 1) throw new IllegalStateException("The attempt was not waiting for its code");
    }

    Optional<Attempt> find(UUID attemptId) {
        return jdbc.sql(FIND)
                .param(tenant())
                .param(attemptId)
                .query((rs, row) -> attempt(rs))
                .optional();
    }

    /**
     * The worker's claim: locks the attempt and, when it waits with a live code, reads the code and the verifier and
     * clears both, moving it to exchanging, so a code is taken once. A code past its 10 minutes fails the attempt as
     * {@value #CODE_EXPIRED}.
     */
    Claim claim(UUID attemptId) {
        UUID tenant = systemTenant();
        Optional<Locked> locked = jdbc.sql(LOCK_FOR_CLAIM)
                .param(tenant)
                .param(attemptId)
                .query((rs, row) -> new Locked(
                        rs.getObject("id", UUID.class),
                        rs.getObject("membership_id", UUID.class),
                        rs.getObject("target_membership_id", UUID.class),
                        rs.getString("status"),
                        rs.getString("authorization_code"),
                        rs.getString("code_verifier"),
                        rs.getBoolean("code_expired")))
                .optional();
        if (locked.isEmpty()) return new Missing();
        Locked row = locked.get();
        if (!CODE_RECEIVED.equals(row.status())) return new NotWaiting(row.status());
        if (row.codeExpired()) {
            fail(attemptId, CODE_EXPIRED);
            return new CodeExpired();
        }
        jdbc.sql(TO_EXCHANGING).param(tenant).param(attemptId).update();
        return new Claimed(row.id(), row.membershipId(), row.targetMembershipId(), row.code(), row.verifier());
    }

    /** Fails an attempt waiting for or in its exchange, with a fixed reason; false when it was neither. */
    boolean fail(UUID attemptId, String reason) {
        return jdbc.sql(FAIL)
                .param(reason)
                .param(systemTenant())
                .param(attemptId)
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    /** Marks an exchanging attempt connected, with its connection. */
    void connected(UUID attemptId, UUID connectionId) {
        int changed = jdbc.sql(CONNECT)
                .param(connectionId)
                .param(systemTenant())
                .param(attemptId)
                .update();
        if (changed != 1) throw new IllegalStateException("The attempt was not exchanging");
    }

    /** The sweep: expires started attempts past their state's 10 minutes; returns how many. */
    int expireStates() {
        return jdbc.sql(EXPIRE_STATES).param(systemTenant()).update();
    }

    /** The sweep: fails attempts whose code passed its 10 minutes before the worker took it. */
    List<UUID> failExpiredCodes() {
        return jdbc.sql(EXPIRED_CODES).param(systemTenant()).query(UUID.class).list();
    }

    /** The sweep: fails exchanges still running after 15 minutes. */
    List<UUID> failInterruptedExchanges() {
        return jdbc.sql(INTERRUPTED)
                .param(systemTenant())
                .param(INTERRUPTED_AFTER)
                .query(UUID.class)
                .list();
    }

    /** The sweep: deletes finished attempts more than 30 days old; returns how many. */
    int deleteOld() {
        return jdbc.sql(DELETE_OLD).param(systemTenant()).param(KEPT_FOR).update();
    }

    private record Locked(
            UUID id,
            UUID membershipId,
            UUID targetMembershipId,
            String status,
            String code,
            String verifier,
            boolean codeExpired) {

        @Override
        public String toString() {
            return "Locked[id=" + id + ", status=" + status + "]";
        }
    }

    private static Attempt attempt(ResultSet rs) throws SQLException {
        return new Attempt(
                rs.getObject("id", UUID.class),
                rs.getObject("membership_id", UUID.class),
                rs.getObject("target_membership_id", UUID.class),
                rs.getString("status"),
                rs.getString("result_code"),
                rs.getObject("connection_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }

    /** The worker's and the sweep's writes: the system actor only. */
    private static UUID systemTenant() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the worker changes an attempt's outcome");
        return Objects.requireNonNull(context.tenantId());
    }
}
