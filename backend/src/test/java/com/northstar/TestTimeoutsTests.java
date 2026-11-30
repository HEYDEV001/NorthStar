package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A hang fails fast instead of running into the CI job's timeout: JUnit ends every test and lifecycle method after three
 * minutes and prints every thread's stack first (junit-platform.properties), and every login to the test database gives
 * up on a lock after a minute (TestcontainersConfiguration), which JUnit's interrupt cannot do for a JDBC call.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TestTimeoutsTests {

    private final PostgreSQLContainer postgres;
    private final TestcontainersConfiguration.TestLogins logins;

    private String timeout;
    private String threadDump;

    // The settings as JUnit reads them for this run, wherever they come from.
    @RegisterExtension
    final BeforeEachCallback settings = context -> {
        timeout = context.getConfigurationParameter("junit.jupiter.execution.timeout.default")
                .orElse(null);
        threadDump = context.getConfigurationParameter("junit.jupiter.execution.timeout.threaddump.enabled")
                .orElse(null);
    };

    TestTimeoutsTests(
            @Autowired PostgreSQLContainer postgres, @Autowired TestcontainersConfiguration.TestLogins logins) {
        this.postgres = postgres;
        this.logins = logins;
    }

    @Test
    void everyTestRunsOutAfterThreeMinutesAndDumpsTheThreadsFirst() {
        assertThat(timeout).isEqualTo("3 m");
        assertThat(threadDump).isEqualTo("true");
    }

    @Test
    void everyLoginToTheTestDatabaseGivesUpOnALockAfterAMinute() throws SQLException {
        Map<String, String> passwords = Map.of(
                postgres.getUsername(),
                postgres.getPassword(),
                "migrator",
                logins.migratorPassword(),
                "app_user",
                logins.appUserPassword(),
                "jobrunr_user",
                logins.jobRunrPassword(),
                "secrets_user",
                logins.secretsUserPassword());

        for (Map.Entry<String, String> login : passwords.entrySet()) {
            try (Connection connection =
                            DriverManager.getConnection(postgres.getJdbcUrl(), login.getKey(), login.getValue());
                    Statement statement = connection.createStatement();
                    ResultSet rows = statement.executeQuery("show lock_timeout")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).as(login.getKey()).isEqualTo(TestcontainersConfiguration.LOCK_TIMEOUT);
            }
        }
    }
}
