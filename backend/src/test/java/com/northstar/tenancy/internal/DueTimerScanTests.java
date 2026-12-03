package com.northstar.tenancy.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.TenantDirectory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The timer sweep's tenant scan (step 3.6a): northstar.tenants_with_due_timers() returns tenant IDs only, for tenants
 * with a timer still scheduled past its fire time and the grace period on the database's clock, and is locked down; the
 * guard's scan mode allows that one statement and nothing else (P10).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DueTimerScanTests {

    private static final Duration GRACE = Duration.ofMinutes(2);

    private final TenantDirectory directory;
    private final DataSource dataSource;
    private final TestData data;
    private final JdbcClient admin;

    DueTimerScanTests(
            @Autowired TenantDirectory directory, @Autowired DataSource dataSource, @Autowired PostgresAdmin postgres) {
        this.directory = directory;
        this.dataSource = dataSource;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void listsOnlyTenantsWithAScheduledTimerPastItsTimeAndTheGracePeriod() {
        UUID lost = data.tenant();
        UUID fresh = data.tenant();
        UUID ahead = data.tenant();
        UUID fired = data.tenant();
        timer(lost, "5 minutes", "scheduled");
        timer(fresh, "90 seconds", "scheduled");
        timer(ahead, "-1 hour", "scheduled");
        timer(fired, "1 hour", "fired");

        assertThat(directory.tenantsWithDueTimers(GRACE)).contains(lost).doesNotContain(fresh, ahead, fired);
        assertThatThrownBy(() -> directory.tenantsWithDueTimers(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theFunctionIsLockedDown() {
        assertThat(admin.sql("""
                        select pg_get_userbyid(p.proowner) || ',' || p.prosecdef || ',' || array_to_string(p.proconfig, ';')
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'tenants_with_due_timers'""").query(String.class).single())
                .isEqualTo("migrator,true,search_path=pg_catalog, pg_temp");
        assertThat(admin.sql("""
                        select string_agg(r, ',' order by r)
                        from unnest(array['app_user', 'app_admin', 'jobrunr_user', 'secrets_user', 'public', 'anon',
                                          'authenticated']) r
                        where has_function_privilege(r, 'northstar.tenants_with_due_timers(interval)', 'EXECUTE')""").query(String.class).single()).isEqualTo("app_user");
        assertThat(admin.sql("""
                        select pg_get_function_result(p.oid)
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'tenants_with_due_timers'""").query(String.class).single())
                .as("tenant IDs and nothing else")
                .isEqualTo("TABLE(tenant_id uuid)");
    }

    @Test
    void P10_theDueTimerScanModeAllowsOnlyItsOneStatement() throws SQLException {
        UUID tenant = data.tenant();
        timer(tenant, "5 minutes", "scheduled");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            connection.unwrap(TenantGuardedConnection.class).beginDueTimerScan();

            assertThatThrownBy(() -> connection.prepareStatement("select * from northstar.timers"))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.UNPROCESSED_EVENT_TENANTS))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(connection::createStatement).isInstanceOf(MissingTenantContextException.class);

            try (PreparedStatement scan = connection.prepareStatement(TenantGuardDataSource.DUE_TIMER_TENANTS)) {
                scan.setString(1, GRACE.toString());
                boolean found = false;
                try (ResultSet rows = scan.executeQuery()) {
                    assertThat(rows.getMetaData().getColumnCount()).isEqualTo(1);
                    while (rows.next()) found |= tenant.equals(rows.getObject(1, UUID.class));
                }
                assertThat(found).isTrue();
            }
            connection.rollback();

            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.DUE_TIMER_TENANTS))
                    .as("the mode ends with its transaction")
                    .isInstanceOf(MissingTenantContextException.class);
            connection.setAutoCommit(true);
        }

        // The event scan's mode does not allow this scan either: each mode has exactly one statement.
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            connection.unwrap(TenantGuardedConnection.class).beginUnprocessedEventScan();
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.DUE_TIMER_TENANTS))
                    .isInstanceOf(MissingTenantContextException.class);
            connection.rollback();
            connection.setAutoCommit(true);
        }
    }

    /** A timer of a new lead, its fire time that long ago (a Postgres interval, negative for ahead), in this status. */
    private void timer(UUID tenant, String age, String status) {
        UUID lead = data.lead(tenant, data.workflowVersion(tenant), data.contact(tenant), null, null);
        admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at,
                           job_id, status, fired_at)
                        values (:t, :lead, gen_random_uuid(), 'follow_up', :key, 1,
                                now() - cast(:age as interval) - interval '1 hour', now() - cast(:age as interval),
                                now() - cast(:age as interval), gen_random_uuid(), :status,
                                case when :status = 'scheduled' then null else now() end)""")
                .param("t", tenant)
                .param("lead", lead)
                .param("key", "test:" + UUID.randomUUID())
                .param("age", age)
                .param("status", status)
                .update();
    }
}
