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
 * The engine's event sweep's tenant scan (step 3.4a): northstar.tenants_with_unprocessed_events() returns tenant IDs
 * only, for tenants where a lead's oldest unprocessed event is due on the database's clock, and is locked down; the
 * guard's scan mode allows that one statement and nothing else (P10).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class UnprocessedEventScanTests {

    private static final Duration GRACE = Duration.ofMinutes(2);

    private final TenantDirectory directory;
    private final DataSource dataSource;
    private final TestData data;
    private final JdbcClient admin;

    UnprocessedEventScanTests(
            @Autowired TenantDirectory directory, @Autowired DataSource dataSource, @Autowired PostgresAdmin postgres) {
        this.directory = directory;
        this.dataSource = dataSource;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void listsOnlyTenantsWhereALeadsOldestUnprocessedEventIsDue() {
        UUID stranded = data.tenant();
        UUID retryDue = data.tenant();
        UUID fresh = data.tenant();
        UUID processed = data.tenant();
        UUID waiting = data.tenant();
        event(stranded, "3 minutes", false, 0, null);
        event(stranded, "4 minutes", false, 0, null);
        event(retryDue, "1 hour", false, 1, "-3 minutes");
        event(fresh, "10 seconds", false, 0, null);
        event(processed, "1 hour", true, 0, null);
        // The lead-less queue's oldest waits for a retry 10 minutes ahead, so the older-looking one behind it waits
        // too.
        event(waiting, "1 hour", false, 1, "10 minutes");
        event(waiting, "30 minutes", false, 0, null);

        assertThat(directory.tenantsWithUnprocessedEvents(GRACE))
                .contains(stranded, retryDue)
                .doesNotContain(fresh, processed, waiting)
                .doesNotHaveDuplicates();
    }

    @Test
    void theGracePeriodIsMeasuredOnTheDatabasesClock() {
        UUID tenant = data.tenant();
        event(tenant, "90 seconds", false, 0, null);

        assertThat(directory.tenantsWithUnprocessedEvents(GRACE)).doesNotContain(tenant);
        assertThat(directory.tenantsWithUnprocessedEvents(Duration.ofMinutes(1)))
                .containsOnlyOnce(tenant);
        assertThatThrownBy(() -> directory.tenantsWithUnprocessedEvents(Duration.ofMinutes(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theFunctionIsLockedDown() {
        assertThat(admin.sql("""
                        select pg_get_userbyid(p.proowner) || ',' || p.prosecdef || ',' || array_to_string(p.proconfig, ';')
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'tenants_with_unprocessed_events'""").query(String.class).single())
                .isEqualTo("migrator,true,search_path=pg_catalog, pg_temp");
        assertThat(admin.sql("""
                        select string_agg(r, ',' order by r)
                        from unnest(array['app_user', 'app_admin', 'jobrunr_user', 'secrets_user', 'public', 'anon',
                                          'authenticated']) r
                        where has_function_privilege(
                          r, 'northstar.tenants_with_unprocessed_events(interval)', 'EXECUTE')""").query(String.class).single()).isEqualTo("app_user");
        assertThat(admin.sql("""
                        select pg_get_function_result(p.oid)
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'tenants_with_unprocessed_events'""").query(String.class).single())
                .as("tenant IDs and nothing else")
                .isEqualTo("TABLE(tenant_id uuid)");
    }

    @Test
    void P10_theUnprocessedEventScanModeAllowsOnlyItsOneStatement() throws SQLException {
        UUID tenant = data.tenant();
        event(tenant, "5 minutes", false, 0, null);
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            connection.unwrap(TenantGuardedConnection.class).beginUnprocessedEventScan();

            assertThatThrownBy(() -> connection.prepareStatement("select * from northstar.events"))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.UNPROCESSED_WEBHOOK_TENANTS))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.DUE_ACTION_TENANTS))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(connection::createStatement).isInstanceOf(MissingTenantContextException.class);

            try (PreparedStatement scan =
                    connection.prepareStatement(TenantGuardDataSource.UNPROCESSED_EVENT_TENANTS)) {
                scan.setString(1, GRACE.toString());
                boolean found = false;
                try (ResultSet rows = scan.executeQuery()) {
                    assertThat(rows.getMetaData().getColumnCount()).isEqualTo(1);
                    while (rows.next()) found |= tenant.equals(rows.getObject(1, UUID.class));
                }
                assertThat(found).isTrue();
            }
            connection.rollback();

            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.UNPROCESSED_EVENT_TENANTS))
                    .as("the mode ends with its transaction")
                    .isInstanceOf(MissingTenantContextException.class);
            connection.setAutoCommit(true);
        }

        // The webhook scan's mode does not allow this scan either: each mode has exactly one statement.
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            connection.unwrap(TenantGuardedConnection.class).beginUnprocessedWebhookScan();
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.UNPROCESSED_EVENT_TENANTS))
                    .isInstanceOf(MissingTenantContextException.class);
            connection.rollback();
            connection.setAutoCommit(true);
        }
    }

    /**
     * A lead-less engine event received that long ago (a Postgres interval), processed or not, with this many failed
     * attempts and, when one failed, its retry due that far ahead (negative for the past).
     */
    private void event(UUID tenant, String age, boolean processed, int attempts, String retryIn) {
        admin.sql("""
                        insert into northstar.events
                          (tenant_id, type, dedupe_key, received_at, processed_at, outcome, attempts, error_code,
                           next_attempt_at)
                        values (:t, 'message.status', :key, now() - cast(:age as interval),
                                case when :processed then now() end, case when :processed then 'no_lead' end,
                                :attempts, case when :attempts > 0 then 'processing_failed' end,
                                now() + cast(:retry as interval))""")
                .param("t", tenant)
                .param("key", "message.status:" + UUID.randomUUID())
                .param("age", age)
                .param("processed", processed)
                .param("attempts", attempts)
                .param("retry", retryIn)
                .update();
    }
}
