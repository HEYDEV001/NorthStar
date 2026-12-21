package com.northstar.scheduling.internal;

import com.northstar.integrations.CalendarConnections;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link CalendarConnections} over {@code calendar_connections} (step 6.2a; data-model.md section 8). Native SQL with
 * bind parameters and an explicit tenant filter on top of RLS (D7), in the caller's transaction (MANDATORY). The
 * credential ID is written, never read back out of here.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class CalendarConnectionRecords implements CalendarConnections {

    private static final String FIND = """
            select id, membership_id, status, last_synced_at, last_error_code, last_error_at
            from northstar.calendar_connections
            where tenant_id = ? and membership_id is not distinct from cast(? as uuid)""";

    // One per member and one for the business (calendar_connections_one_per_owner): a second is refused, not raised.
    private static final String CONNECT = """
            insert into northstar.calendar_connections (tenant_id, membership_id, credential_id, status)
            values (?, cast(? as uuid), ?, 'connected')
            on conflict on constraint calendar_connections_one_per_owner do nothing
            returning id""";

    private final JdbcClient jdbc;

    CalendarConnectionRecords(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Connection> find(UUID membershipId) {
        return jdbc.sql(FIND)
                .param(TenantScope.require().tenantId())
                .param(membershipId)
                .query((rs, row) -> connection(rs))
                .optional();
    }

    @Override
    public Optional<UUID> connect(UUID membershipId, UUID credentialId) {
        Objects.requireNonNull(credentialId, "credentialId");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the worker creates a calendar connection");
        return jdbc.sql(CONNECT)
                .param(context.tenantId())
                .param(membershipId)
                .param(credentialId)
                .query(UUID.class)
                .optional();
    }

    private static Connection connection(ResultSet rs) throws SQLException {
        return new Connection(
                rs.getObject("id", UUID.class),
                rs.getObject("membership_id", UUID.class),
                rs.getString("status"),
                instant(rs.getObject("last_synced_at", OffsetDateTime.class)),
                rs.getString("last_error_code"),
                instant(rs.getObject("last_error_at", OffsetDateTime.class)));
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }
}
