package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A phase is done only when every case with its phase number passes (edge-cases.md section 3). Since step 3.12 this
 * fails, naming the case, when a case of a finished phase has no test method named with its ID first ({@code P5_...}),
 * so a later change cannot drop a phase's last test for a case unnoticed. Each phase's closing step adds its phase to
 * {@link #FINISHED} (a set, as Phase 6 is built before Phase 5, decision D1).
 */
class EdgeCaseCoverageTests {

    /** The phases whose cases all have named tests: 1–3 since step 3.12 (Phase 0 has none). */
    static final Set<Integer> FINISHED = Set.of(1, 2, 3);

    private static final Path CASES = Path.of("../docs/edge-cases.md");
    private static final Path TESTS = Path.of("src/test/java");

    /** A row of the cases tables: | P5 | situation | expected behaviour | 3 |. */
    private static final Pattern CASE_ROW = Pattern.compile("^\\| ([PW][0-9]+) \\|.*\\| ([0-9]+) \\|\\s*$");

    private static final Pattern CASE_METHOD = Pattern.compile("\\bvoid ([PW][0-9]+)_\\w+\\(");

    @Test
    void everyCaseOfAFinishedPhaseHasANamedTest() {
        Map<String, Integer> cases = cases();
        Set<String> tested = testedCases();

        List<String> missing = new ArrayList<>();
        cases.forEach((id, phase) -> {
            if (FINISHED.contains(phase) && !tested.contains(id)) missing.add(id + " (phase " + phase + ")");
        });
        assertThat(missing)
                .as("cases of a finished phase with no test named <ID>_..., edge-cases.md section 3")
                .isEmpty();
    }

    @Test
    void theCasesTablesAreReadWhole() {
        // P1–P24 and W1–W36, each once with its phase: a table whose format changed would otherwise pass unread.
        List<String> expected = Stream.concat(
                        IntStream.rangeClosed(1, 24).mapToObj(n -> "P" + n),
                        IntStream.rangeClosed(1, 36).mapToObj(n -> "W" + n))
                .toList();
        assertThat(cases().keySet()).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(cases().values()).as("every finished phase has cases").containsAll(FINISHED);
    }

    private static Map<String, Integer> cases() {
        Map<String, Integer> cases = new LinkedHashMap<>();
        try {
            for (String line : Files.readAllLines(CASES)) {
                Matcher row = CASE_ROW.matcher(line);
                if (!row.matches()) continue;
                Integer before = cases.put(row.group(1), Integer.valueOf(row.group(2)));
                assertThat(before).as("case %s is listed once", row.group(1)).isNull();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return cases;
    }

    private static Set<String> testedCases() {
        Set<String> tested = new TreeSet<>();
        try (Stream<Path> files = Files.walk(TESTS)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith("Tests.java"))
                    .toList()) {
                Matcher method = CASE_METHOD.matcher(Files.readString(file));
                while (method.find()) tested.add(method.group(1));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return tested;
    }
}
