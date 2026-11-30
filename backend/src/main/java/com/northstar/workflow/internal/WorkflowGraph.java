package com.northstar.workflow.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the state machine reads of a published version's config (step 3.3, workflow-spec.md sections 3 and 15): its
 * stages in order, each stage's name, step types and exits with their conditions (step 3.4b), and its filter rules' IDs.
 * A version is run only when its {@code schema_version} names a format the engine knows ({@link ConfigFormat}: v1, and
 * v2 since step 3.4c, read by its own rules); one with none (the 2.11 dev seed's version 1, from before step 3.1) or
 * another one is unsupported, and so is one whose shape cannot be read (versions from before step 3.1 were never
 * validated).
 */
final class WorkflowGraph {

    /** An exit of a stage: where it leads, the event it waits for, and its condition ({@code if}; null: none). */
    record Exit(String to, String on, Condition condition) {

        /** Whether the exit has an {@code if}. */
        boolean conditional() {
            return condition != null;
        }
    }

    /** A stage: its name, its step types in run order (format v1: its step, if any), and its exits. */
    private record Stage(String name, List<String> steps, List<Exit> exits) {}

    /** A step as stored: its type and its parameters (null: none). */
    private record StoredStep(String type, JsonNode params) {}

    /** A stored config: its graph, or why it cannot be run (exactly one of the two). */
    record Parsed(WorkflowGraph graph, String unsupported) {

        Parsed {
            if ((graph == null) == (unsupported == null)) throw new IllegalArgumentException("A graph or a reason");
        }
    }

    static final String SCHEMA_VERSION_MISSING = "schema_version_missing";
    static final String SCHEMA_VERSION_UNKNOWN = "schema_version_unknown";
    static final String CONFIG_UNREADABLE = "config_unreadable";

    private final Map<String, Stage> stages;
    private final Set<String> junkRules;

    private WorkflowGraph(Map<String, Stage> stages, Set<String> junkRules) {
        this.stages = stages;
        this.junkRules = junkRules;
    }

    /** Reads a config as the database stores it (jsonb text). */
    static Parsed parse(String storedConfig) {
        ObjectNode config;
        try {
            config = ConfigJson.stored(storedConfig);
        } catch (RuntimeException unreadable) {
            return unsupported(CONFIG_UNREADABLE);
        }
        JsonNode schemaVersion = config.get("schema_version");
        if (schemaVersion == null) return unsupported(SCHEMA_VERSION_MISSING);
        Optional<ConfigFormat> known = ConfigFormat.of(schemaVersion);
        if (known.isEmpty()) return unsupported(SCHEMA_VERSION_UNKNOWN);
        ConfigFormat format = known.get();
        JsonNode stageList = config.get("stages");
        if (stageList == null || !stageList.isArray()) return unsupported(CONFIG_UNREADABLE);
        Map<String, Stage> stages = new LinkedHashMap<>();
        for (JsonNode stage : stageList) {
            String key = text(stage, "key");
            if (key == null || stages.containsKey(key)) return unsupported(CONFIG_UNREADABLE);
            List<StoredStep> steps = steps(stage, format);
            if (steps == null) return unsupported(CONFIG_UNREADABLE);
            // A reserved stage may leave its name out (its default then); both formats name every other stage.
            String name = text(stage, "name");
            if (name == null) name = ConfigFormatV1.RESERVED_STAGES.getOrDefault(key, key);
            List<String> requiredFields = requiredFields(steps);
            if (requiredFields == null) return unsupported(CONFIG_UNREADABLE);
            List<Exit> exits = new ArrayList<>();
            JsonNode exitList = stage.get("exits");
            if (exitList != null) {
                if (!exitList.isArray()) return unsupported(CONFIG_UNREADABLE);
                for (JsonNode exit : exitList) {
                    String to = text(exit, "to");
                    String on = text(exit, "on");
                    if (to == null || on == null) return unsupported(CONFIG_UNREADABLE);
                    JsonNode ifNode = exit.get("if");
                    Condition condition = null;
                    if (ifNode != null) {
                        Optional<Condition> read = Condition.read(ifNode, requiredFields, format, on);
                        if (read.isEmpty()) return unsupported(CONFIG_UNREADABLE);
                        condition = read.get();
                    }
                    exits.add(new Exit(to, on, condition));
                }
            }
            List<String> types = steps.stream().map(StoredStep::type).toList();
            stages.put(key, new Stage(name, types, List.copyOf(exits)));
        }
        Set<String> junkRules = new TreeSet<>();
        JsonNode rules = config.get("filter_rules");
        if (rules != null) {
            if (!rules.isArray()) return unsupported(CONFIG_UNREADABLE);
            for (JsonNode rule : rules) {
                String id = text(rule, "id");
                if (id == null) return unsupported(CONFIG_UNREADABLE);
                if (ConfigFormatV1.JUNK.equals(text(rule, "then"))) junkRules.add(id);
            }
        }
        return new Parsed(new WorkflowGraph(stages, Set.copyOf(junkRules)), null);
    }

    /**
     * Every stage's name, key to name in the version's order (step 3.3b): a reserved stage without a {@code name} has
     * its default (workflow-spec.md section 15).
     */
    Map<String, String> names() {
        Map<String, String> names = new LinkedHashMap<>();
        stages.forEach((key, stage) -> names.put(key, stage.name()));
        return Collections.unmodifiableMap(names);
    }

    /** A declared stage's name, or null for a stage the version does not declare. */
    String name(String stage) {
        Stage found = stage == null ? null : stages.get(stage);
        return found == null ? null : found.name();
    }

    /** Whether the version declares this stage. */
    boolean declares(String stage) {
        return stage != null && stages.containsKey(stage);
    }

    /** The exits of a declared stage, in list order (none for an undeclared one). */
    List<Exit> exits(String stage) {
        Stage found = stages.get(stage);
        return found == null ? List.of() : found.exits();
    }

    /** Whether this declared stage has a {@code score} step, the stage filter rules send to Junk from. */
    boolean isScoreStage(String stage) {
        Stage found = stages.get(stage);
        return found != null && found.steps().contains(ConfigFormatV1.SCORE);
    }

    /** Whether the version has a filter rule with this ID whose {@code then} is Junk. */
    boolean isJunkRule(String ruleId) {
        return ruleId != null && junkRules.contains(ruleId);
    }

    /** Whether a stage closes a lead (reserved keys only, so the same in every config). */
    static boolean isClosing(String stage) {
        return ConfigFormatV1.CLOSING_STAGES.contains(stage);
    }

    /**
     * A stage's steps in run order: format v1's one {@code step} with the stage's {@code params}, or format v2's
     * {@code steps}, each a type and its parameters. Empty for none; null when they cannot be read.
     */
    private static List<StoredStep> steps(JsonNode stage, ConfigFormat format) {
        if (!format.stepLists()) {
            JsonNode step = stage.get("step");
            if (step == null) return List.of();
            if (!step.isString()) return null;
            return List.of(new StoredStep(step.stringValue(), stage.get("params")));
        }
        JsonNode list = stage.get("steps");
        if (list == null) return List.of();
        if (!list.isArray()) return null;
        List<StoredStep> steps = new ArrayList<>();
        for (JsonNode step : list) {
            String type = text(step, "type");
            if (type == null) return null;
            steps.add(new StoredStep(type, step.get("params")));
        }
        return List.copyOf(steps);
    }

    /**
     * The required_fields of the stage's {@code qualify} step, which {@code all_required_fields} reads: empty when it has
     * no such step or none, null when the list cannot be read.
     */
    private static List<String> requiredFields(List<StoredStep> steps) {
        StoredStep qualify = steps.stream()
                .filter(step -> ConfigFormatV1.QUALIFY.equals(step.type()))
                .findFirst()
                .orElse(null);
        if (qualify == null) return List.of();
        JsonNode params = qualify.params();
        JsonNode fields = params == null || !params.isObject() ? null : params.get("required_fields");
        if (fields == null) return List.of();
        if (!fields.isArray()) return null;
        List<String> names = new ArrayList<>();
        for (JsonNode field : fields) {
            if (!field.isString() || !ConfigFormatV1.isLeadField(field.stringValue())) return null;
            names.add(field.stringValue());
        }
        return List.copyOf(names);
    }

    private static Parsed unsupported(String reason) {
        return new Parsed(null, reason);
    }

    private static String text(JsonNode node, String member) {
        if (node == null || !node.isObject()) return null;
        JsonNode value = node.get(member);
        return value != null && value.isString() ? Objects.requireNonNull(value.stringValue()) : null;
    }
}
