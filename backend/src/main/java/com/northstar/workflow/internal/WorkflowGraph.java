package com.northstar.workflow.internal;

import com.northstar.workflow.ClientMessages;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the state machine reads of a published version's config (step 3.3, workflow-spec.md sections 3 and 15): its
 * stages in order, each stage's name, step types and exits with their conditions (step 3.4b), and its filter rules, in
 * list order, with their conditions (step 4.6a).
 * A version is run only when its {@code schema_version} names a format the engine knows ({@link ConfigFormat}: v1, and
 * v2 since step 3.4c, read by its own rules); one with none (the 2.11 dev seed's version 1, from before step 3.1) or
 * another one is unsupported, and so is one whose shape cannot be read (versions from before step 3.1 were never
 * validated).
 */
final class WorkflowGraph {

    /**
     * An exit of a stage: where it leads, the event it waits for, its condition ({@code if}; null: none), and the action
     * it waits for on {@code action.succeeded} (step 3.5a; null: none).
     */
    record Exit(String to, String on, Condition condition, String action) {

        Exit(String to, String on, Condition condition) {
            this(to, on, condition, null);
        }

        /** Whether the exit has an {@code if}. */
        boolean conditional() {
            return condition != null;
        }
    }

    /**
     * A step of a stage (step 3.5a): its type, its parameters as JSON text ({@code {}} when it has none), a payment
     * step's kind (null for any other step, or one with no kind), its {@code message} (step 3.5b, format v2; null
     * when it has none), and a delivery step's {@code requires_approval} (step 3.7a, workflow-spec.md section 9: true
     * when absent, and for every other type).
     */
    record Step(
            String type,
            String paramsJson,
            String paymentKind,
            ClientMessages.Message message,
            boolean requiresApproval) {

        Step(String type, String paramsJson, String paymentKind, ClientMessages.Message message) {
            this(type, paramsJson, paymentKind, message, true);
        }

        Step(String type, String paramsJson, String paymentKind) {
            this(type, paramsJson, paymentKind, null);
        }
    }

    /**
     * A task the engine opens (step 3.9c, workflow-spec.md sections 5, 8 and 15): the business's title, and the hours
     * after its start it is due (null: no due time).
     */
    record TaskDefinition(String title, Integer dueAfterHours) {

        TaskDefinition {
            Objects.requireNonNull(title, "title");
        }

        /** The task read from its config, as publishing checked it; null when it cannot be read. */
        static TaskDefinition read(JsonNode node) {
            if (node == null || !node.isObject()) return null;
            JsonNode title = node.get(ConfigFormatV2.TASK_TITLE);
            JsonNode due = node.get(ConfigFormatV2.DUE_AFTER_HOURS);
            if (title == null || !title.isString() || title.stringValue().isBlank()) return null;
            if (due != null && (!due.isInt() || due.intValue() < 0)) return null;
            return new TaskDefinition(title.stringValue(), due == null ? null : due.intValue());
        }
    }

    /**
     * A step condition (workflow-spec.md section 7): the step it applies to (a type, or {@code payment.<kind>}), its
     * condition, and whether it is a {@code skip_if} (else an {@code enabled_if}).
     */
    record StepCondition(String step, Condition condition, boolean skip) {}

    /**
     * A filter rule whose {@code then} is Junk (workflow-spec.md section 7, step 4.6a): its ID, its condition, and its
     * reason, the business's own text, which the leads API shows and nothing logs (toString leaves it out).
     */
    record FilterRule(String id, Condition condition, String reason) {

        @Override
        public String toString() {
            return "FilterRule[id=" + id + "]";
        }
    }

    /**
     * A stage's follow-up timer (workflow-spec.md sections 8 and 15, step 3.6a): the hours of each attempt, counted from
     * its start, and how many attempts it makes (at most as many as there are hours). Since step 3.6b (format v2): the
     * message each attempt sends (null: none), and what follows the last attempt: {@code none}, {@code lost},
     * {@code needs_human} or (step 3.9c) {@code task}, at {@code afterLastHours} from the start (null with none), and
     * with {@code task} the task it opens (null otherwise).
     */
    record FollowUp(
            List<Integer> afterHours,
            int maxAttempts,
            ClientMessages.Message message,
            String afterLast,
            Integer afterLastHours,
            TaskDefinition afterLastTask) {

        static final String NONE = "none";

        FollowUp {
            afterHours = List.copyOf(afterHours);
            if (maxAttempts < 1 || maxAttempts > afterHours.size()) {
                throw new IllegalArgumentException("A follow-up makes 1 to as many attempts as it has hours");
            }
            if (afterLast == null) afterLast = NONE;
            if (NONE.equals(afterLast) != (afterLastHours == null)) {
                throw new IllegalArgumentException("A follow-up's final firing has its hours, and only then");
            }
            if (ConfigFormatV2.TASK.equals(afterLast) != (afterLastTask != null)) {
                throw new IllegalArgumentException(
                        "A follow-up's final firing names its task with task, and only then");
            }
        }

        FollowUp(
                List<Integer> afterHours,
                int maxAttempts,
                ClientMessages.Message message,
                String afterLast,
                Integer afterLastHours) {
            this(afterHours, maxAttempts, message, afterLast, afterLastHours, null);
        }

        /** Whether a final firing follows the last attempt (step 3.6b). */
        boolean hasFinalFiring() {
            return !NONE.equals(afterLast);
        }

        /** The hours of this attempt (1-based) after the start. */
        int hoursOf(int attempt) {
            return afterHours.get(attempt - 1);
        }
    }

    /**
     * A stage: its name, its steps in run order (format v1: its step, if any), its exits, and its
     * follow-up (null: none).
     */
    private record Stage(String name, List<Step> steps, List<Exit> exits, FollowUp followUp) {}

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

    /** A delivery step's parameter (workflow-spec.md section 9's "configurable to auto", step 3.7a). */
    static final String REQUIRES_APPROVAL = "requires_approval";

    private final Map<String, Stage> stages;
    private final List<FilterRule> filterRules;
    private final List<StepCondition> stepConditions;

    private WorkflowGraph(Map<String, Stage> stages, List<FilterRule> filterRules, List<StepCondition> stepConditions) {
        this.stages = stages;
        this.filterRules = filterRules;
        this.stepConditions = stepConditions;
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
                    JsonNode actionNode = exit.get("action");
                    if (actionNode != null && !actionNode.isString()) return unsupported(CONFIG_UNREADABLE);
                    JsonNode ifNode = exit.get("if");
                    Condition condition = null;
                    if (ifNode != null) {
                        Optional<Condition> read = Condition.read(ifNode, requiredFields, format, on);
                        if (read.isEmpty()) return unsupported(CONFIG_UNREADABLE);
                        condition = read.get();
                    }
                    exits.add(new Exit(to, on, condition, actionNode == null ? null : actionNode.stringValue()));
                }
            }
            // Ignored at run time since step 3.7a (the business's own mode decides), but still a published shape.
            JsonNode approval = stage.get("approval");
            if (approval != null && !approval.isBoolean()) return unsupported(CONFIG_UNREADABLE);
            Optional<FollowUp> followUp = followUp(stage.get("timers"));
            if (followUp == null) return unsupported(CONFIG_UNREADABLE);
            List<Step> runnable = steps.stream().map(WorkflowGraph::step).toList();
            stages.put(key, new Stage(name, runnable, List.copyOf(exits), followUp.orElse(null)));
        }
        List<FilterRule> filterRules = new ArrayList<>();
        JsonNode rules = config.get("filter_rules");
        if (rules != null) {
            if (!rules.isArray()) return unsupported(CONFIG_UNREADABLE);
            for (JsonNode rule : rules) {
                String id = text(rule, "id");
                if (id == null) return unsupported(CONFIG_UNREADABLE);
                // Only Junk is a filter rule's then (section 15); a rule with another is never run.
                if (!ConfigFormatV1.JUNK.equals(text(rule, "then"))) continue;
                JsonNode ifNode = rule.get("if");
                if (ifNode == null) return unsupported(CONFIG_UNREADABLE);
                Optional<Condition> condition = Condition.read(ifNode, List.of(), format, null);
                if (condition.isEmpty()) return unsupported(CONFIG_UNREADABLE);
                filterRules.add(new FilterRule(id, condition.get(), text(rule, "reason")));
            }
        }
        // Ignored at run time since step 3.7a, like each stage's approval.
        JsonNode approvalMode = config.get("approval_mode");
        if (approvalMode != null && !approvalMode.isBoolean()) return unsupported(CONFIG_UNREADABLE);
        List<StepCondition> stepConditions = stepConditions(config.get("step_conditions"), format);
        if (stepConditions == null) return unsupported(CONFIG_UNREADABLE);
        return new Parsed(new WorkflowGraph(stages, List.copyOf(filterRules), stepConditions), null);
    }

    /** A stage's follow-up (step 3.6a); empty for a stage with none, or an undeclared one. */
    Optional<FollowUp> followUp(String stage) {
        Stage found = stages.get(stage);
        return found == null ? Optional.empty() : Optional.ofNullable(found.followUp());
    }

    /**
     * A stage's {@code timers} read: its {@code follow_up}, if it has one; null when they cannot be read. Both formats
     * have only that type (section 15), which publishing has checked.
     */
    private static Optional<FollowUp> followUp(JsonNode timers) {
        if (timers == null) return Optional.empty();
        if (!timers.isArray()) return null;
        FollowUp found = null;
        for (JsonNode timer : timers) {
            if (!ConfigFormatV1.FOLLOW_UP.equals(text(timer, "type")) || found != null) return null;
            JsonNode hours = timer.get("after_hours");
            JsonNode attempts = timer.get("max_attempts");
            if (hours == null || !hours.isArray() || hours.isEmpty() || attempts == null || !attempts.isInt()) {
                return null;
            }
            List<Integer> afterHours = new ArrayList<>();
            int previous = 0;
            for (JsonNode each : hours) {
                if (!each.isInt() || each.intValue() <= previous) return null;
                previous = each.intValue();
                afterHours.add(previous);
            }
            if (attempts.intValue() < 1 || attempts.intValue() > afterHours.size()) return null;
            JsonNode afterLast = timer.get("after_last");
            JsonNode afterLastHours = timer.get("after_last_hours");
            if (afterLast != null && !afterLast.isString()) return null;
            if (afterLastHours != null && !afterLastHours.isInt()) return null;
            String then = afterLast == null ? FollowUp.NONE : afterLast.stringValue();
            if (!ConfigFormatV2.AFTER_LAST_VALUES.contains(then)
                    || FollowUp.NONE.equals(then) != (afterLastHours == null)
                    || (afterLastHours != null
                            && afterLastHours.intValue() <= afterHours.get(attempts.intValue() - 1))) {
                return null;
            }
            JsonNode task = timer.get(ConfigFormatV2.AFTER_LAST_TASK);
            TaskDefinition afterLastTask = TaskDefinition.read(task);
            if (ConfigFormatV2.TASK.equals(then) != (task != null) || (task != null && afterLastTask == null)) {
                return null;
            }
            found = new FollowUp(
                    afterHours,
                    attempts.intValue(),
                    message(timer),
                    then,
                    afterLastHours == null ? null : afterLastHours.intValue(),
                    afterLastTask);
        }
        return Optional.ofNullable(found);
    }

    /** A stage's steps in run order (step 3.5a); none for an undeclared stage. */
    List<Step> steps(String stage) {
        Stage found = stages.get(stage);
        return found == null ? List.of() : found.steps();
    }

    /**
     * The {@code qualify} step whose settings apply in this stage (step 4.3b, workflow-spec.md section 11): its own or,
     * when it has none, the version's first one in stage order, as the AI asks the configured questions in New too.
     */
    Optional<Step> qualifyStep(String stage) {
        return Stream.concat(steps(stage).stream(), stages.values().stream().flatMap(each -> each.steps().stream()))
                .filter(step -> ConfigFormatV1.QUALIFY.equals(step.type()))
                .findFirst();
    }

    /** The config's step conditions, in list order. */
    List<StepCondition> stepConditions() {
        return stepConditions;
    }

    private static Step step(StoredStep stored) {
        JsonNode params = stored.params();
        boolean object = params != null && params.isObject();
        String kind = null;
        if (object && ConfigFormatV1.PAYMENT.equals(stored.type())) kind = text(params, "kind");
        // A delivery step's requires_approval (step 3.7a): true unless it is false; publishing checked it is a boolean.
        boolean requiresApproval = !object
                || !ConfigFormatV1.DELIVERY.equals(stored.type())
                || !params.has(REQUIRES_APPROVAL)
                || !params.get(REQUIRES_APPROVAL).isBoolean()
                || params.get(REQUIRES_APPROVAL).booleanValue();
        return new Step(
                stored.type(),
                object ? params.toString() : "{}",
                kind,
                object ? message(params) : null,
                requiresApproval);
    }

    /**
     * A step's {@code message} parameter (step 3.5b, workflow-spec.md section 15): its text and its template with the
     * template's values. Published versions were validated; anything else reads as no message, and a step that sends
     * one then stops as {@code message_missing}.
     */
    static ClientMessages.Message message(JsonNode params) {
        JsonNode message = params.get(ConfigFormatV2.MESSAGE);
        if (message == null || !message.isObject()) return null;
        String text = text(message, "text");
        ClientMessages.Template template = null;
        JsonNode stored = message.get("template");
        if (stored != null && stored.isObject()) {
            String name = text(stored, "name");
            String language = text(stored, "language");
            if (name == null || language == null) return null;
            List<String> values = null;
            Map<String, String> named = null;
            JsonNode positional = stored.get("values");
            if (positional != null) {
                if (!positional.isArray()) return null;
                values = new ArrayList<>();
                for (JsonNode value : positional) {
                    if (!value.isString()) return null;
                    values.add(value.stringValue());
                }
            }
            JsonNode byName = stored.get("named_values");
            if (byName != null) {
                if (!byName.isObject() || values != null) return null;
                named = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> value : byName.properties()) {
                    if (!value.getValue().isString()) return null;
                    named.put(value.getKey(), value.getValue().stringValue());
                }
            }
            template = new ClientMessages.Template(name, language, values, named);
        }
        return text == null && template == null ? null : new ClientMessages.Message(text, template);
    }

    /** The step conditions as stored, or null when they cannot be read. None without any. */
    private static List<StepCondition> stepConditions(JsonNode list, ConfigFormat format) {
        if (list == null) return List.of();
        if (!list.isArray()) return null;
        List<StepCondition> conditions = new ArrayList<>();
        for (JsonNode item : list) {
            String step = text(item, "step");
            JsonNode enabled = item.get("enabled_if");
            JsonNode skip = item.get("skip_if");
            if (step == null || (enabled == null) == (skip == null)) return null;
            Optional<Condition> read = Condition.read(enabled != null ? enabled : skip, List.of(), format, null);
            if (read.isEmpty()) return null;
            conditions.add(new StepCondition(step, read.get(), skip != null));
        }
        return List.copyOf(conditions);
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
        return found != null && found.steps().stream().anyMatch(step -> ConfigFormatV1.SCORE.equals(step.type()));
    }

    /** Whether the version has a filter rule with this ID whose {@code then} is Junk. */
    boolean isJunkRule(String ruleId) {
        return filterRule(ruleId).isPresent();
    }

    /** The version's filter rules whose {@code then} is Junk, in list order (step 4.6a). */
    List<FilterRule> filterRules() {
        return filterRules;
    }

    /** The filter rule with this ID whose {@code then} is Junk, if the version has one (its reason, for the leads API). */
    Optional<FilterRule> filterRule(String ruleId) {
        if (ruleId == null) return Optional.empty();
        return filterRules.stream().filter(rule -> rule.id().equals(ruleId)).findFirst();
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
