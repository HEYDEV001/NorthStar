package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * The CI workflow's rules (.github/workflows/ci.yml). Deploys (step 1.15): a staging deploy never runs without the
 * STAGING_DEPLOY_ENABLED switch, a push to main, and both required checks green; the required checks themselves run on
 * every pull request and push, whatever the switch says. Tests: both required checks load the test database image
 * before their tests, from the cache or by a bounded pull, and the tests never pull it (an ECR Public pull limit once
 * ran the cross-tenant job into its timeout). Both cache the Maven repository under their own key, keyed on the poms
 * they build and the wrapper's Maven version (Maven Central once answered 429 and failed the backend job). Every action is
 * pinned to a commit.
 */
class DeployWorkflowTests {

    private static final Path WORKFLOW = Path.of("../.github/workflows/ci.yml");

    private static final List<String> REQUIRED_CHECKS = List.of("backend", "cross-tenant");

    /** The steps that put the test database image into the runner's Docker, in order, just before the tests. */
    private static final List<String> IMAGE_STEPS = List.of(
            "Read the test database image",
            "Restore the test database image",
            "Load or pull the test database image",
            "Cache the test database image");

    private static final String MAVEN_RESTORE = "Restore the Maven repository";

    private static final String MAVEN_SAVE = "Cache the Maven repository";

    /** The files each required check's Maven cache key hashes: the poms it builds and the wrapper's Maven version. */
    private static final Map<String, List<String>> MAVEN_KEY_FILES = Map.of(
            "backend",
            List.of("backend/pom.xml", "backend/.mvn/wrapper/maven-wrapper.properties", "db/migrate/pom.xml"),
            "cross-tenant",
            List.of("backend/pom.xml", "backend/.mvn/wrapper/maven-wrapper.properties"));

    /** Every condition the deploy job's if must AND together. */
    private static final List<String> DEPLOY_CONDITIONS = List.of(
            "github.event_name == 'push'", "github.ref == 'refs/heads/main'", "vars.STAGING_DEPLOY_ENABLED == 'true'");

    private final Map<String, Object> workflow = load();

    @Test
    void aDeployNeedsTheSwitchAPushToMainAndBothRequiredChecks() {
        Map<String, Object> deploy = job("deploy-staging");

        assertThat(list(deploy.get("needs"))).containsAll(REQUIRED_CHECKS);
        String condition = String.valueOf(deploy.get("if"))
                .replace("${{", "")
                .replace("}}", "")
                .trim()
                .replaceAll("\\s+", " ");
        assertThat(condition)
                .as("conditions are only ever narrowed: no OR, no negation, no status function that skips `needs`")
                .doesNotContain("||")
                .doesNotContainPattern("!(?!=)")
                .doesNotContain("always()")
                .doesNotContain("failure()")
                .doesNotContain("cancelled()");
        assertThat(Arrays.stream(condition.split("&&")).map(String::trim).toList())
                .containsAll(DEPLOY_CONDITIONS);
        assertThat(deploy).containsEntry("environment", "staging");
    }

    @Test
    void noDeployStepRunsAfterAFailedStep() {
        for (Object step : list(job("deploy-staging").get("steps"))) {
            assertThat(map(step))
                    .as(
                            "step %s: a step condition could run it after a failure",
                            map(step).get("name"))
                    .doesNotContainKey("if");
        }
    }

    @Test
    void theRequiredChecksRunOnEveryPullRequestAndPushToMain() {
        // SnakeYAML reads YAML 1.1, where the key `on` is the boolean true.
        Map<String, Object> triggers = map(workflow.containsKey("on") ? workflow.get("on") : workflow.get(true));
        assertThat(list(map(triggers.get("pull_request")).get("branches"))).containsExactly("main");
        assertThat(list(map(triggers.get("push")).get("branches"))).containsExactly("main");

        for (String check : REQUIRED_CHECKS) {
            assertThat(job(check)).as(check).doesNotContainKey("if").containsEntry("name", check);
        }
    }

    @Test
    void onlyTheDeployJobTouchesTheDeployToken() throws IOException {
        String text = Files.readString(WORKFLOW);
        int deployStart = text.indexOf("\n  deploy-staging:");
        assertThat(deployStart).isPositive();
        assertThat(text.substring(0, deployStart)).doesNotContain("secrets.");
        assertThat(text.substring(deployStart)).contains("secrets.DIGITALOCEAN_ACCESS_TOKEN");
    }

    @Test
    void bothRequiredChecksLoadTheTestDatabaseImageJustBeforeTheirTestsWhichNeverPullIt() {
        for (String check : REQUIRED_CHECKS) {
            List<Object> steps = list(job(check).get("steps"));
            List<String> names = steps.stream()
                    .map(step -> String.valueOf(map(step).get("name")))
                    .toList();
            int first = names.indexOf(IMAGE_STEPS.getFirst());
            assertThat(first).as(check).isPositive();
            assertThat(names.subList(first, first + IMAGE_STEPS.size()))
                    .as(check)
                    .containsExactlyElementsOf(IMAGE_STEPS);
            assertThat(steps.subList(0, first))
                    .as(check + ": no tests before the image is in place")
                    .noneMatch(step -> String.valueOf(map(step).get("run")).contains("mvnw"));

            Map<String, Object> tests = map(steps.get(first + IMAGE_STEPS.size()));
            assertThat(String.valueOf(tests.get("run")))
                    .as(check + ": the tests come next")
                    .contains("./mvnw");
            assertThat(map(tests.get("env"))).as(check).containsEntry(TestcontainersConfiguration.PULL_SWITCH, "never");

            assertThat(imageSteps(check))
                    .as(check + ": the same steps as the backend job")
                    .isEqualTo(imageSteps("backend"));
        }

        Map<String, Object> restore = imageSteps("backend").get(1);
        Map<String, Object> load = imageSteps("backend").get(2);
        Map<String, Object> save = imageSteps("backend").get(3);
        String restoreAction = String.valueOf(restore.get("uses"));
        String saveAction = String.valueOf(save.get("uses"));
        assertThat(restoreAction).startsWith("actions/cache/restore@");
        assertThat(saveAction).startsWith("actions/cache/save@");
        assertThat(saveAction.substring(saveAction.indexOf('@')))
                .as("restore and save from one commit of actions/cache")
                .isEqualTo(restoreAction.substring(restoreAction.indexOf('@')));
        assertThat(map(restore.get("with")))
                .as("saved and restored under one key and path")
                .isEqualTo(map(save.get("with")));
        assertThat(String.valueOf(map(restore.get("with")).get("key")))
                .as("keyed on the exact image reference")
                .contains("${{ env.TEST_DATABASE_IMAGE }}");
        assertThat(String.valueOf(save.get("if")))
                .as("saved only when the cache did not have it")
                .isEqualTo("steps." + restore.get("id") + ".outputs.cache-hit != 'true'");

        assertThat(load.get("timeout-minutes"))
                .as("a registry problem fails within minutes, in this step")
                .isInstanceOfSatisfying(
                        Integer.class, minutes -> assertThat(minutes).isBetween(1, 10));
        assertThat(load).as("a failed pull fails the job").doesNotContainKey("continue-on-error");
        assertThat(String.valueOf(load.get("run"))).contains("../.github/scripts/test-database-image.sh");
        for (Map<String, Object> cacheStep : List.of(restore, save)) {
            assertThat(cacheStep)
                    .as("a cache problem never fails the job: the image is pulled instead, or not saved")
                    .containsEntry("continue-on-error", true)
                    .containsKey("timeout-minutes");
        }
    }

    @Test
    void theCacheIsKeyedOnTheImageTheTestsRun(@TempDir Path work) throws Exception {
        for (String check : REQUIRED_CHECKS) {
            Path environment = work.resolve(check + ".env");
            Path output = work.resolve(check + ".log");
            String directory = String.valueOf(
                    map(map(job(check).get("defaults")).get("run")).get("working-directory"));
            // The step exactly as the runner runs it: bash -e, in the job's directory, appending to GITHUB_ENV.
            ProcessBuilder builder = new ProcessBuilder(
                            "bash",
                            "-e",
                            "-c",
                            String.valueOf(imageSteps(check).getFirst().get("run")))
                    .directory(Path.of("..").resolve(directory).toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile());
            builder.environment().put("GITHUB_ENV", environment.toString());
            Process process = builder.start();
            try {
                assertThat(process.waitFor(30, TimeUnit.SECONDS))
                        .as(check + ": finished in time")
                        .isTrue();
            } finally {
                process.destroyForcibly();
            }

            assertThat(process.exitValue()).as(Files.readString(output)).isZero();
            assertThat(Files.readAllLines(environment))
                    .as(check)
                    .containsExactly("TEST_DATABASE_IMAGE="
                            + TestcontainersConfiguration.SUPABASE_POSTGRES.asCanonicalNameString());
        }
    }

    @Test
    void bothRequiredChecksRestoreTheMavenRepositoryBeforeMavenRunsAndSaveItAfterAGreenBuild() {
        String cacheCommit = commit(String.valueOf(imageSteps("backend").get(1).get("uses")));
        for (String check : REQUIRED_CHECKS) {
            List<Map<String, Object>> steps = list(job(check).get("steps")).stream()
                    .map(DeployWorkflowTests::map)
                    .toList();
            List<String> names =
                    steps.stream().map(step -> String.valueOf(step.get("name"))).toList();
            List<Integer> maven = new ArrayList<>();
            for (int i = 0; i < steps.size(); i++) {
                if (String.valueOf(steps.get(i).get("run")).contains("mvnw")) {
                    maven.add(i);
                }
            }
            assertThat(maven).as(check).isNotEmpty();
            assertThat(names).as(check).containsOnlyOnce(MAVEN_RESTORE, MAVEN_SAVE);
            int restoreAt = names.indexOf(MAVEN_RESTORE);
            int saveAt = names.indexOf(MAVEN_SAVE);
            assertThat(restoreAt)
                    .as(check + ": restored before Maven first runs")
                    .isLessThan(maven.getFirst());
            assertThat(saveAt).as(check + ": saved after Maven last runs").isGreaterThan(maven.getLast());

            Map<String, Object> restore = steps.get(restoreAt);
            Map<String, Object> save = steps.get(saveAt);
            assertThat(String.valueOf(restore.get("uses"))).startsWith("actions/cache/restore@");
            assertThat(String.valueOf(save.get("uses"))).startsWith("actions/cache/save@");
            assertThat(List.of(commit(String.valueOf(restore.get("uses"))), commit(String.valueOf(save.get("uses")))))
                    .as(check + ": the same actions/cache commit as the image cache")
                    .containsOnly(cacheCommit);

            Map<String, Object> with = map(restore.get("with"));
            String prefix = "maven-" + check + "-${{ runner.os }}-";
            String hashed = MAVEN_KEY_FILES.get(check).stream()
                    .map(file -> "'" + file + "'")
                    .collect(Collectors.joining(", "));
            assertThat(with)
                    .as(check)
                    .containsEntry("path", "~/.m2/repository")
                    .containsEntry("key", prefix + "${{ hashFiles(" + hashed + ") }}")
                    .containsEntry("restore-keys", prefix);
            assertThat(map(save.get("with")))
                    .as(check + ": saved under the key and path it is restored from")
                    .isEqualTo(Map.of("path", with.get("path"), "key", with.get("key")));

            assertThat(String.valueOf(save.get("if")))
                    .as(check + ": saved only after a green build, and only when the key had nothing")
                    .isEqualTo("steps." + restore.get("id") + ".outputs.cache-hit != 'true'");
            for (Map<String, Object> cacheStep : List.of(restore, save)) {
                assertThat(cacheStep)
                        .as(check + ": a cache problem never fails the job")
                        .containsEntry("continue-on-error", true)
                        .containsKey("timeout-minutes");
            }

            assertThat(steps)
                    .as(check + ": one cache of the Maven repository, not setup-java's as well")
                    .filteredOn(step -> String.valueOf(step.get("uses")).startsWith("actions/setup-java@"))
                    .singleElement()
                    .satisfies(setup -> assertThat(map(setup.get("with"))).doesNotContainKey("cache"));
        }
    }

    @Test
    void theMavenCacheKeysHashFilesThatExist() {
        // hashFiles of a path that matches nothing is an empty string, which would key every pom on one cache.
        for (List<String> files : MAVEN_KEY_FILES.values()) {
            assertThat(files)
                    .allSatisfy(file -> assertThat(Path.of("..").resolve(file)).isRegularFile());
        }
    }

    @Test
    void everyActionIsPinnedToACommitWithItsVersionAlongside() throws IOException {
        List<String> uses = Files.readAllLines(WORKFLOW).stream()
                .map(String::trim)
                .filter(line -> line.matches("(- )?uses:.*"))
                .toList();

        assertThat(uses)
                .isNotEmpty()
                .allSatisfy(line -> assertThat(line)
                        .matches("(- )?uses: (\\./\\S+|[\\w.-]+/[\\w./-]+@[0-9a-f]{40} # v\\d+(\\.\\d+)*)"));
    }

    // Helpers.

    private static String commit(String uses) {
        return uses.substring(uses.indexOf('@') + 1);
    }

    private List<Map<String, Object>> imageSteps(String check) {
        return list(job(check).get("steps")).stream()
                .map(DeployWorkflowTests::map)
                .filter(step -> IMAGE_STEPS.contains(String.valueOf(step.get("name"))))
                .toList();
    }

    private Map<String, Object> job(String name) {
        Map<String, Object> job = map(map(workflow.get("jobs")).get(name));
        assertThat(job).as("job " + name).isNotEmpty();
        return job;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value == null ? List.of() : (List<Object>) value;
    }

    private static Map<String, Object> load() {
        try {
            return new Yaml().load(Files.readString(WORKFLOW));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + WORKFLOW, e);
        }
    }
}
