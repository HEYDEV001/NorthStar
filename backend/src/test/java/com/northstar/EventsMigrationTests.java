package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Step 3.4a's migration on a database that already holds events (decided 28 Nov 2026, step 3.3): a scratch database is
 * migrated to the version before the engine, given events no engine processed, and migrated the rest of the way. Every
 * one of them is closed as {@code recorded_before_engine}, so the engine never replays it, and the sweep lists nothing.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EventsMigrationTests {

    /** The last migration before step 3.4a. */
    private static final String BEFORE_THE_ENGINE = "202611281100";

    private final PostgreSQLContainer postgres;
    private final TestcontainersConfiguration.TestLogins logins;
    private final Flyway flyway;

    EventsMigrationTests(
            @Autowired PostgreSQLContainer postgres,
            @Autowired TestcontainersConfiguration.TestLogins logins,
            @Autowired Flyway flyway) {
        this.postgres = postgres;
        this.logins = logins;
        this.flyway = flyway;
    }

    @Test
    void eventsStoredBeforeTheEngineAreClosedAsRecordedBeforeEngineAndNeverReplayed() throws SQLException {
        String database = "events_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection server = connect("postgres");
                Statement statement = server.createStatement()) {
            statement.execute("create database " + database);
        }
        try {
            try (Connection fresh = connect(database)) {
                DatabaseBootstrap.applyRoles(fresh);
            }
            migrate(database, BEFORE_THE_ENGINE);
            UUID tenant = UUID.randomUUID();
            try (Connection db = connect(database);
                    Statement statement = db.createStatement()) {
                statement.execute("insert into northstar.tenants (id, name, slug) values ('" + tenant
                        + "', 'Test business', 'slug-" + tenant + "')");
                statement.execute("""
                        insert into northstar.events (tenant_id, type, dedupe_key, received_at)
                        values ('%s', 'message.received', 'message.received:wamid.OLD1', now() - interval '3 days'),
                               ('%s', 'message.status', 'message.status:wamid.OLD2:sent', now() - interval '1 day')""".formatted(tenant, tenant));
            }

            migrate(database, null);

            try (Connection db = connect(database)) {
                assertThat(lines(db, """
                                select outcome || '|' || (processed_at is not null) || '|' || attempts || '|'
                                       || coalesce(error_code, '') || '|' || (next_attempt_at is null)
                                from northstar.events order by dedupe_key"""))
                        .containsExactly("recorded_before_engine|true|0||true", "recorded_before_engine|true|0||true");
                assertThat(lines(
                                db,
                                "select tenant_id::text from northstar.tenants_with_unprocessed_events(interval '0')"))
                        .as("nothing is left for the engine to process")
                        .isEmpty();
            }
        } finally {
            try (Connection server = connect("postgres");
                    Statement statement = server.createStatement()) {
                statement.execute("drop database if exists " + database + " with (force)");
            }
        }
    }

    /** Migrates the database as migrator, the tests' own Flyway settings, up to the target (null: every migration). */
    private void migrate(String database, String target) {
        var configuration = Flyway.configure()
                .configuration(flyway.getConfiguration())
                .dataSource(urlOf(database), "migrator", logins.migratorPassword());
        if (target != null) configuration = configuration.target(target);
        configuration.load().migrate();
    }

    private String urlOf(String database) {
        return "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/" + database;
    }

    private Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(urlOf(database), postgres.getUsername(), postgres.getPassword());
    }

    private static List<String> lines(Connection db, String sql) throws SQLException {
        List<String> lines = new ArrayList<>();
        try (Statement statement = db.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) lines.add(rows.getString(1));
        }
        return lines;
    }
}
