package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * db/bootstrap/storage.sql, which an operator runs once per environment (step 4.5a): it creates the private bucket
 * {@code media}, puts its settings back when run again, and its checks say PASS only for a private bucket with the
 * download's limits. The test database's image has Storage's schema but not its tables (Storage's own service creates
 * them), and the schema belongs to Storage's own role, so each test makes a stand-in {@code buckets} table with the
 * columns the script uses in a probe schema, points the script's {@code storage.} at it, and rolls everything back.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class StorageBootstrapTests {

    private static final Path SCRIPT = Path.of("../db/bootstrap/storage.sql");
    private static final String STAND_IN = "storage_bootstrap_probe";

    private final PostgresAdmin postgres;

    StorageBootstrapTests(@Autowired PostgresAdmin postgres) {
        this.postgres = postgres;
    }

    /** One line of the script's output. */
    private record Line(String result, String description) {}

    @Test
    void theScriptCreatesAPrivateBucketAndEveryCheckPasses() {
        Function<JdbcClient, List<Line>> run = jdbc -> {
            standIn(jdbc);
            jdbc.sql(insert()).update();
            return checks(jdbc);
        };
        List<Line> lines = postgres.rolledBack(run);

        assertThat(lines)
                .containsExactly(
                        new Line("PASS", "bucket media exists"),
                        new Line("PASS", "bucket media is private"),
                        new Line("PASS", "bucket media takes files up to 16 MiB"),
                        new Line("PASS", "bucket media takes exactly the types the download allows"),
                        new Line("PASS", "all 4 checks (0 failed)"));
    }

    @Test
    void runningItAgainPutsBackSettingsChangedByHand() {
        Function<JdbcClient, Object[]> run = jdbc -> {
            standIn(jdbc);
            jdbc.sql(insert()).update();
            jdbc.sql("update " + STAND_IN
                            + ".buckets set public = true, file_size_limit = null, allowed_mime_types = null"
                            + " where id = 'media'")
                    .update();
            List<Line> changed = checks(jdbc);
            jdbc.sql(insert()).update();
            List<Line> again = checks(jdbc);
            long buckets = jdbc.sql("select count(*) from " + STAND_IN + ".buckets")
                    .query(Long.class)
                    .single();
            return new Object[] {changed, again, buckets};
        };
        Object[] result = postgres.rolledBack(run);

        @SuppressWarnings("unchecked")
        List<Line> changed = (List<Line>) result[0];
        @SuppressWarnings("unchecked")
        List<Line> again = (List<Line>) result[1];
        assertThat(changed)
                .contains(
                        new Line("FAIL", "bucket media is private"),
                        new Line("FAIL", "bucket media takes files up to 16 MiB"),
                        new Line("FAIL", "bucket media takes exactly the types the download allows"),
                        new Line("FAIL", "all 4 checks (3 failed)"));
        assertThat(again).allSatisfy(line -> assertThat(line.result()).isEqualTo("PASS"));
        assertThat(result[2]).isEqualTo(1L);
    }

    @Test
    void aMissingBucketOrAnExtraTypeFails() {
        Function<JdbcClient, List<List<Line>>> run = jdbc -> {
            standIn(jdbc);
            List<Line> missing = checks(jdbc);
            jdbc.sql(insert()).update();
            jdbc.sql("update " + STAND_IN
                            + ".buckets set allowed_mime_types = allowed_mime_types || 'application/pdf'::text"
                            + " where id = 'media'")
                    .update();
            return List.of(missing, checks(jdbc));
        };
        List<List<Line>> result = postgres.rolledBack(run);

        assertThat(result.get(0)).contains(new Line("FAIL", "bucket media exists"));
        assertThat(result.get(0).getLast().result()).isEqualTo("FAIL");
        assertThat(result.get(1))
                .contains(
                        new Line("FAIL", "bucket media takes exactly the types the download allows"),
                        new Line("FAIL", "all 4 checks (1 failed)"));
    }

    /** Storage's bucket table, as far as the script uses it. */
    private static void standIn(JdbcClient jdbc) {
        jdbc.sql("create schema " + STAND_IN).update();
        jdbc.sql("create table " + STAND_IN + ".buckets (id text primary key, name text not null unique,"
                        + " public boolean default false, file_size_limit bigint, allowed_mime_types text[])")
                .update();
    }

    /** The script's insert, between its first begin and commit. */
    static String insert() {
        String script = script();
        String insert = script.substring(script.indexOf("insert into " + STAND_IN), script.indexOf("commit;"))
                .trim();
        return insert.substring(0, insert.length() - 1);
    }

    /** The script's checks, run inside the caller's transaction (its own begin read only and rollback stripped). */
    private static List<Line> checks(JdbcClient jdbc) {
        String script = script();
        String query = script.substring(script.indexOf("with checks"), script.lastIndexOf("rollback;"))
                .trim();
        return jdbc.sql(query.substring(0, query.length() - 1))
                .query((row, n) -> new Line(row.getString("result"), row.getString("description")))
                .list();
    }

    /** The script, with Storage's schema swapped for the stand-in's. */
    static String script() {
        try {
            String script = Files.readString(SCRIPT);
            if (!script.contains("storage.buckets"))
                throw new IllegalStateException("The script names no bucket table");
            return script.replace("storage.buckets", STAND_IN + ".buckets");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
