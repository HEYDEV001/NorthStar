package com.northstar.tenancy.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.TenantDirectory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The Google connect sweep's tenant scan (step 6.2a): northstar.tenants_with_google_connect_attempts_to_sweep() returns
 * tenant IDs only, for a state or code past its 10 minutes, an exchange running past 15 minutes, or an attempt older
 * than 30 days, on the database's clock, and is locked down; the guard's scan mode allows that one statement and nothing
 * else (P10).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class GoogleConnectSweepScanTests {

    private final TenantDirectory directory;
    private final DataSource dataSource;
    private final TestData data;
    private final JdbcClient admin;

    GoogleConnectSweepScanTests(
            @Autowired TenantDirectory directory, @Autowired DataSource dataSource, @Autowired PostgresAdmin postgres) {
        this.directory = directory;
        this.dataSource = dataSource;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void listsOnlyTenantsWithAttemptsToTidy() {
        UUID stateExpired = data.tenant();
        UUID codeExpired = data.tenant();
        UUID exchangeStuck = data.tenant();
        UUID old = data.tenant();
        UUID fresh = data.tenant();
        UUID running = data.tenant();
        age(attempt(stateExpired, "started"), "state_expires_at", "10 minutes 1 second");
        age(attempt(codeExpired, "code_received"), "code_expires_at", "10 minutes 1 second");
        age(attempt(exchangeStuck, "exchanging"), "updated_at", "15 minutes 1 second");
        age(attempt(old, "started"), "created_at", "30 days 1 second");
        attempt(fresh, "started");
        attempt(fresh, "code_received");
        age(attempt(running, "exchanging"), "updated_at", "14 minutes");

        assertThat(directory.tenantsWithGoogleConnectAttemptsToSweep())
                .contains(stateExpired, codeExpired, exchangeStuck, old)
                .doesNotContain(fresh, running)
                .doesNotHaveDuplicates();
    }

    @Test
    void theFunctionIsLockedDown() {
        assertThat(admin.sql("""
                        select pg_get_userbyid(p.proowner) || ',' || p.prosecdef || ',' || array_to_string(p.proconfig, ';')
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'tenants_with_google_connect_attempts_to_sweep'""").query(String.class).single())
                .isEqualTo("migrator,true,search_path=pg_catalog, pg_temp");
        assertThat(admin.sql("""
                        select string_agg(r, ',' order by r)
                        from unnest(array['app_user', 'app_admin', 'jobrunr_user', 'secrets_user', 'public', 'anon',
                                          'authenticated']) r
                        where has_function_privilege(
                          r, 'northstar.tenants_with_google_connect_attempts_to_sweep()', 'EXECUTE')""").query(String.class).single()).isEqualTo("app_user");
        assertThat(admin.sql("""
                        select pg_get_function_result(p.oid)
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'tenants_with_google_connect_attempts_to_sweep'""").query(String.class).single())
                .as("tenant IDs and nothing else")
                .isEqualTo("TABLE(tenant_id uuid)");
    }

    @Test
    void P10_theGoogleConnectSweepScanModeAllowsOnlyItsOneStatement() throws SQLException {
        UUID tenant = data.tenant();
        age(attempt(tenant, "started"), "state_expires_at", "11 minutes");
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            connection.unwrap(TenantGuardedConnection.class).beginGoogleConnectSweepScan();

            assertThatThrownBy(() -> connection.prepareStatement("select * from northstar.google_connect_attempts"))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.DUE_ACTION_TENANTS))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.MEMBERSHIP_LOOKUP))
                    .isInstanceOf(MissingTenantContextException.class);
            assertThatThrownBy(connection::createStatement).isInstanceOf(MissingTenantContextException.class);

            try (PreparedStatement scan =
                    connection.prepareStatement(TenantGuardDataSource.GOOGLE_CONNECT_SWEEP_TENANTS)) {
                boolean found = false;
                try (ResultSet rows = scan.executeQuery()) {
                    assertThat(rows.getMetaData().getColumnCount()).isEqualTo(1);
                    while (rows.next()) found |= tenant.equals(rows.getObject(1, UUID.class));
                }
                assertThat(found).isTrue();
            }
            connection.rollback();

            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.GOOGLE_CONNECT_SWEEP_TENANTS))
                    .as("the mode ends with its transaction")
                    .isInstanceOf(MissingTenantContextException.class);
            connection.setAutoCommit(true);
        }

        // The due-action scan's mode does not allow this scan either: each mode has exactly one statement.
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            connection.unwrap(TenantGuardedConnection.class).beginDueActionScan();
            assertThatThrownBy(() -> connection.prepareStatement(TenantGuardDataSource.GOOGLE_CONNECT_SWEEP_TENANTS))
                    .isInstanceOf(MissingTenantContextException.class);
            connection.rollback();
            connection.setAutoCommit(true);
        }
    }

    /** A new member's attempt at their own calendar, as postgres, moved to code_received or exchanging if asked. */
    private UUID attempt(UUID tenant, String status) {
        UUID membership = data.membership(tenant, data.user(), "staff", "active");
        UUID id = admin.sql("""
                        insert into northstar.google_connect_attempts
                          (tenant_id, membership_id, target_membership_id, state_hash, code_verifier, status)
                        values (:t, :m, :m, :hash, :verifier, 'started') returning id""")
                .param("t", tenant)
                .param("m", membership)
                .param("hash", sha256Hex(UUID.randomUUID().toString()))
                .param("verifier", "v" + UUID.randomUUID().toString().replace("-", "") + "0123456789")
                .query(UUID.class)
                .single();
        if (!status.equals("started")) {
            admin.sql("""
                            update northstar.google_connect_attempts
                            set status = 'code_received', authorization_code = '4/0A-scan-test-code' where id = :id""").param("id", id).update();
        }
        if (status.equals("exchanging")) {
            admin.sql("""
                            update northstar.google_connect_attempts
                            set status = 'exchanging', authorization_code = null, code_verifier = null where id = :id""").param("id", id).update();
        }
        return id;
    }

    private void age(UUID id, String column, String interval) {
        admin.sql("do $$ begin set local session_replication_role = replica; update northstar.google_connect_attempts"
                        + " set " + column + " = " + column + " - interval '" + interval + "' where id = '" + id
                        + "'; end $$")
                .update();
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
