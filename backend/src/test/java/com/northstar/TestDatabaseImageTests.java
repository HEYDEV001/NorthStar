package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.images.PullPolicy;

/**
 * How CI puts the test database image into the runner's Docker before the tests (.github/scripts/test-database-image.sh,
 * ci.yml): loaded from the cached copy when there is one; otherwise pulled, with a few tries each stopped after a time
 * limit, and saved for the cache; a registry that keeps refusing fails the step with a message naming the image. ECR
 * Public's anonymous pull limit once ran the cross-tenant job into its timeout from inside the tests. Runs the real script
 * against a fake docker first on the PATH, so nothing reaches Docker or a registry. Also how the tests themselves get
 * the image ({@link TestcontainersConfiguration#pullPolicy}).
 */
class TestDatabaseImageTests {

    private static final Path SCRIPT =
            Path.of("../.github/scripts/test-database-image.sh").toAbsolutePath();

    private static final String IMAGE = TestcontainersConfiguration.SUPABASE_POSTGRES.asCanonicalNameString();

    @TempDir
    Path work;

    private Path archive;

    @BeforeEach
    void setUp() {
        archive = work.resolve("test-database-image.tar");
    }

    @Test
    void aCachedCopyIsLoadedAndNothingIsPulled() throws Exception {
        Files.writeString(archive, "image");

        Result result = run(Map.of());

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(calls()).containsExactly("load --input " + archive, "image inspect " + IMAGE);
        assertThat(result.output()).contains("Loaded " + IMAGE + " from the cache.");
    }

    @Test
    void withoutACachedCopyTheImageIsPulledAndSavedForTheCache() throws Exception {
        Result result = run(Map.of());

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(calls()).containsExactly("pull " + IMAGE, "save --output " + archive + " " + IMAGE);
        assertThat(archive).exists();
        assertThat(result.output()).contains("Pulled " + IMAGE + " and saved it for the cache.");
    }

    @Test
    void aCachedCopyThatDoesNotLoadIsReplacedByAPull() throws Exception {
        Files.writeString(archive, "truncated");

        Result result = run(Map.of("FAKE_LOAD", "fail"));

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(calls())
                .containsExactly("load --input " + archive, "pull " + IMAGE, "save --output " + archive + " " + IMAGE);
        assertThat(result.output()).contains("::warning::The cached copy of " + IMAGE + " did not load");
    }

    @Test
    void aRefusedPullIsTriedAgainAndThenFailsNamingTheImage() throws Exception {
        Result result = run(Map.of("FAKE_PULL_FAILURES", "99"));

        assertThat(result.exitCode()).isNotZero();
        assertThat(calls()).containsExactly("pull " + IMAGE, "pull " + IMAGE, "pull " + IMAGE);
        assertThat(archive).doesNotExist();
        assertThat(result.output())
                .contains("Data limit exceeded")
                .contains("::warning::Pulling " + IMAGE + " failed (attempt 1 of 3); trying again in 0 s.")
                .contains("::error::Could not pull the test database image " + IMAGE + " in 3 attempts")
                .contains("The tests did not run.");
    }

    @Test
    void aPullThatSucceedsOnALaterTryIsSavedForTheCache() throws Exception {
        Result result = run(Map.of("FAKE_PULL_FAILURES", "1"));

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(calls()).containsExactly("pull " + IMAGE, "pull " + IMAGE, "save --output " + archive + " " + IMAGE);
        assertThat(result.output()).contains("::warning::Pulling " + IMAGE + " failed (attempt 1 of 3)");
    }

    @Test
    void aPullThatHangsIsStoppedAtItsLimitAndTriedAgain() throws Exception {
        long start = System.nanoTime();

        Result result = run(Map.of("FAKE_PULL", "hang", "PULL_SECONDS", "1", "ATTEMPTS", "2"));

        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .as("each try stopped after a second, not the fake's 30")
                .isLessThan(Duration.ofSeconds(20));
        assertThat(result.exitCode()).isNotZero();
        assertThat(calls()).containsExactly("pull " + IMAGE, "pull " + IMAGE);
        assertThat(result.output())
                .contains("::warning::Pulling " + IMAGE + " took longer than 1 s (attempt 1 of 2)")
                .contains("Pulling " + IMAGE + " took longer than 1 s (attempt 2 of 2).")
                .contains("::error::Could not pull the test database image " + IMAGE + " in 2 attempts of at most 1 s");
    }

    @Test
    void aSaveThatFailsLeavesNoArchiveAndTheTestsGoOn() throws Exception {
        Result result = run(Map.of("FAKE_SAVE", "fail"));

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(archive).doesNotExist();
        assertThat(result.output()).contains("::warning::Pulled " + IMAGE + " but could not save it for the cache");
    }

    @Test
    void aWrongCallTouchesNothing() throws Exception {
        Result result = run(List.of(IMAGE), Map.of());

        assertThat(result.exitCode()).isEqualTo(64);
        assertThat(calls()).isEmpty();
    }

    @Test
    void onCiTheTestsNeverPullTheImageAndElsewhereFollowTestcontainersDefault() {
        assertThat(TestcontainersConfiguration.pullPolicy("never")
                        .shouldPull(TestcontainersConfiguration.SUPABASE_POSTGRES))
                .isFalse();
        assertThat(TestcontainersConfiguration.pullPolicy(null)).isSameAs(PullPolicy.defaultPolicy());
        assertThatThrownBy(() -> TestcontainersConfiguration.pullPolicy("always"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(TestcontainersConfiguration.PULL_SWITCH);
    }

    // Helpers.

    private record Result(int exitCode, String output) {}

    private Result run(Map<String, String> settings) throws Exception {
        return run(List.of(IMAGE, archive.toString()), settings);
    }

    /**
     * Runs the script with a docker stand-in first on the PATH, which records every call. FAKE_LOAD and FAKE_SAVE (ok or
     * fail) choose how loading and saving go; a pull fails while there have been no more pulls than FAKE_PULL_FAILURES,
     * and FAKE_PULL=hang makes every pull hang for 30 seconds. Pauses between tries are 0 unless a test sets them.
     */
    private Result run(List<String> arguments, Map<String, String> settings) throws Exception {
        Path bin = Files.createDirectories(work.resolve("bin"));
        Path docker = bin.resolve("docker");
        Files.writeString(docker, """
                #!/usr/bin/env bash
                echo "$*" >> "$FAKE_CALLS"
                case "$1" in
                  load)
                    if [ "${FAKE_LOAD:-ok}" = ok ]; then echo "Loaded image: $FAKE_IMAGE"; else echo "unexpected EOF" >&2; exit 1; fi ;;
                  image)
                    [ "$2 $3" = "inspect $FAKE_IMAGE" ] ;;
                  pull)
                    if [ "${FAKE_PULL:-ok}" = hang ]; then exec sleep 30; fi
                    if [ "$(grep -c '^pull ' "$FAKE_CALLS")" -le "${FAKE_PULL_FAILURES:-0}" ]; then
                      echo "Error response from daemon: unknown: Status 500: error from registry: Data limit exceeded" >&2
                      exit 1
                    fi
                    echo "Status: Downloaded newer image for $2" ;;
                  save)
                    if [ "${FAKE_SAVE:-ok}" = ok ]; then echo image > "$3"; else echo "no space left on device" >&2; exit 1; fi ;;
                  *) echo "unexpected docker call: $*" >&2; exit 64 ;;
                esac
                """);
        Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));

        List<String> command = new ArrayList<>();
        command.add(SCRIPT.toString());
        command.addAll(arguments);
        Path output = work.resolve("output.log");
        ProcessBuilder builder =
                new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        Map<String, String> environment = new HashMap<>(Map.of("PAUSE_SECONDS", "0"));
        environment.putAll(settings);
        environment.put("PATH", bin + ":" + System.getenv("PATH"));
        environment.put("FAKE_CALLS", work.resolve("calls.log").toString());
        environment.put("FAKE_IMAGE", IMAGE);
        builder.environment().putAll(environment);
        Process process = builder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS))
                    .as("the script finished in time")
                    .isTrue();
        } finally {
            process.destroyForcibly();
        }
        return new Result(process.exitValue(), Files.readString(output).trim());
    }

    private List<String> calls() throws IOException {
        Path log = work.resolve("calls.log");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }
}
