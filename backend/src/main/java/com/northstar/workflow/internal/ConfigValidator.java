package com.northstar.workflow.internal;

import static com.northstar.workflow.internal.ConfigFormatV1.ADVANCE;
import static com.northstar.workflow.internal.ConfigFormatV1.JUNK;
import static com.northstar.workflow.internal.ConfigFormatV1.NEEDS_HUMAN;
import static com.northstar.workflow.internal.ConfigFormatV1.NEW;
import static com.northstar.workflow.internal.ConfigFormatV1.PAYMENT;
import static com.northstar.workflow.internal.ConfigFormatV1.QUALIFY;
import static com.northstar.workflow.internal.ConfigFormatV1.SCORE;
import static com.northstar.workflow.internal.ProblemCode.ACTION_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.CONFIG_NOT_OBJECT;
import static com.northstar.workflow.internal.ProblemCode.EVENT_NOT_ALLOWED;
import static com.northstar.workflow.internal.ProblemCode.EVENT_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.FIELD_REQUIRED;
import static com.northstar.workflow.internal.ProblemCode.FIELD_SERVER_SET;
import static com.northstar.workflow.internal.ProblemCode.FIELD_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.FILTER_RULE_ID_DUPLICATE;
import static com.northstar.workflow.internal.ProblemCode.MESSAGE_TEMPLATE_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.SCHEMA_VERSION_UNSUPPORTED;
import static com.northstar.workflow.internal.ProblemCode.STAGE_KEY_DUPLICATE;
import static com.northstar.workflow.internal.ProblemCode.STAGE_NEEDS_HUMAN_MISSING;
import static com.northstar.workflow.internal.ProblemCode.STAGE_NEW_MISSING;
import static com.northstar.workflow.internal.ProblemCode.STAGE_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.STAGE_UNREACHABLE;
import static com.northstar.workflow.internal.ProblemCode.STEP_DUPLICATE;
import static com.northstar.workflow.internal.ProblemCode.STEP_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.TEMPLATE_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.TIMER_DUPLICATE;
import static com.northstar.workflow.internal.ProblemCode.TIMER_TYPE_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.TYPE_INVALID;
import static com.northstar.workflow.internal.ProblemCode.VALUE_INVALID;

import com.northstar.workflow.ConfigNotice;
import com.northstar.workflow.ConfigProblem;
import com.northstar.workflow.internal.ConfigFormatV1.Param;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Checks a workflow config against the format its own {@code schema_version} names (workflow-spec.md section 15:
 * {@link ConfigFormatV1}, and {@link ConfigFormatV2} since step 3.4c; format v1 when it names none Northstar knows) and
 * reports every problem at once, in document order, each with its path and fixed code. Pure: no database, no clock, no
 * logging; the business's WhatsApp templates, which a step's message names (step 3.5b), come in as a
 * {@link TemplateLookup}. The same rules run on a draft save (as warnings) and on publish (any problem refuses it).
 *
 * <p>A first pass collects the stages (the first with each valid key counts; a later one is a duplicate), their step
 * types, whether a stage scores and whether filter rules lead to Junk, and which stages {@code new} can reach. The
 * second walks the document member by member and reports.
 */
final class ConfigValidator {

    /**
     * A stage as the first pass sees it: key is null when missing or not a valid key; steps are its step types (v1: its
     * step), paymentKinds the kinds of its payment steps, and requiredFields whether its qualify step has any.
     */
    private record Stage(
            int index,
            String key,
            Set<String> steps,
            Set<String> paymentKinds,
            boolean requiredFields,
            JsonNode exits) {}

    /**
     * Whether the business has a WhatsApp template of this name and language that Meta has not deleted (step 3.5b,
     * {@code message_template_unknown}).
     */
    @FunctionalInterface
    interface TemplateLookup {
        boolean has(String name, String language);
    }

    /** Meta's rule for a named template parameter (integration-specs.md section 2): lowercase letters and underscores. */
    private static final Pattern NAMED_VALUE = Pattern.compile("[a-z_]{1,64}");

    /** A control character, a line break included: never in a task's title (step 3.9c). */
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");

    private final Problems problems = new Problems();
    private final ConfigFormat format;
    private final ConditionRules conditions;
    private final String workflowTemplate;
    private final TemplateLookup templates;
    private final List<Stage> stageList = new ArrayList<>();
    private final Map<String, Stage> stages = new LinkedHashMap<>();
    private boolean scoreStage;
    private boolean rulesToJunk;
    /** The stages new can reach; null when there is no stage new (then reachability is not checked). */
    private Set<String> reachable;

    private ConfigValidator(ConfigFormat format, String workflowTemplate, TemplateLookup templates) {
        this.format = format;
        this.conditions = new ConditionRules(problems, format);
        this.workflowTemplate = workflowTemplate;
        this.templates = templates;
    }

    /**
     * {@link #validate(JsonNode, String, TemplateLookup)} without looking templates up: for Northstar's default
     * templates (section 14), which name no business's template; a business's copy is checked when it is saved.
     */
    static List<ConfigProblem> validate(JsonNode document, String workflowTemplate) {
        return validate(document, workflowTemplate, null);
    }

    /**
     * Every problem the document has, by the format its {@code schema_version} names (format v1 when that is missing or
     * names none Northstar knows, which is itself reported). {@code workflowTemplate} is the workflow's own template
     * (null if none), which a config's {@code template} must equal; {@code templates} answers whether the business has
     * a step message's template (null: not checked).
     */
    static List<ConfigProblem> validate(JsonNode document, String workflowTemplate, TemplateLookup templates) {
        ConfigFormat format = document != null && document.isObject()
                ? ConfigFormat.of(document.get("schema_version")).orElse(ConfigFormat.V1)
                : ConfigFormat.V1;
        ConfigValidator validator = new ConfigValidator(format, workflowTemplate, templates);
        validator.document(document);
        return validator.problems.list();
    }

    /**
     * The document's notices (step 3.6b, workflow-spec.md section 15): what publishing accepts but the admin should know
     * about, in document order. In format v2, {@code quiet_hours} is ignored at run time
     * ({@value ConfigNotice#QUIET_HOURS_IGNORED}), and so are {@code approval_mode} and each stage's {@code approval}
     * ({@value ConfigNotice#APPROVAL_IGNORED}, step 3.7a), as the business's own settings apply. Format v1 reports none.
     */
    static List<ConfigNotice> notices(JsonNode document) {
        if (document == null || !document.isObject()) return List.of();
        ConfigFormat format = ConfigFormat.of(document.get("schema_version")).orElse(ConfigFormat.V1);
        if (!format.stepLists()) return List.of();
        List<ConfigNotice> notices = new ArrayList<>();
        JsonPath root = JsonPath.ROOT;
        for (Map.Entry<String, JsonNode> member : document.properties()) {
            switch (member.getKey()) {
                case "quiet_hours" ->
                    notices.add(
                            new ConfigNotice(root.member("quiet_hours").toString(), ConfigNotice.QUIET_HOURS_IGNORED));
                case "approval_mode" ->
                    notices.add(
                            new ConfigNotice(root.member("approval_mode").toString(), ConfigNotice.APPROVAL_IGNORED));
                case "stages" -> {
                    JsonNode stages = member.getValue();
                    if (!stages.isArray()) continue;
                    for (int index = 0; index < stages.size(); index++) {
                        JsonNode stage = stages.get(index);
                        if (stage.isObject() && stage.has("approval")) {
                            notices.add(new ConfigNotice(
                                    root.member("stages")
                                            .index(index)
                                            .member("approval")
                                            .toString(),
                                    ConfigNotice.APPROVAL_IGNORED));
                        }
                    }
                }
                default -> {}
            }
        }
        return List.copyOf(notices);
    }

    private void document(JsonNode node) {
        JsonPath root = JsonPath.ROOT;
        if (node == null || !node.isObject()) {
            problems.add(root, CONFIG_NOT_OBJECT);
            return;
        }
        survey(node);
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonPath at = root.member(member.getKey());
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "schema_version" -> schemaVersion(at, value);
                case "workflow_id", "version" -> problems.add(at, FIELD_SERVER_SET);
                case "template" -> template(at, value);
                case "approval_mode" -> bool(at, value);
                case "meta_conversion_stage" -> stageReference(at, value);
                case "quiet_hours" -> quietHours(at, value);
                case "stages" -> stages(at, value);
                case "filter_rules" -> filterRules(at, value);
                case "step_conditions" -> stepConditions(at, value);
                default -> problems.add(at, FIELD_UNKNOWN);
            }
        }
        required(root, node, "schema_version", "stages");
    }

    // The first pass.

    private void survey(JsonNode document) {
        JsonNode list = document.get("stages");
        if (list != null && list.isArray()) {
            for (int i = 0; i < list.size(); i++) {
                JsonNode item = list.get(i);
                if (!item.isObject()) {
                    stageList.add(null);
                    continue;
                }
                String key = string(item.get("key"));
                if (key != null && !ConfigFormatV1.KEY.matcher(key).matches()) key = null;
                Set<String> steps = new HashSet<>();
                Set<String> kinds = new HashSet<>();
                boolean requiredFields = false;
                if (format.stepLists()) {
                    JsonNode stepList = item.get("steps");
                    if (stepList != null && stepList.isArray()) {
                        for (JsonNode step : stepList) {
                            if (step.isObject()) {
                                requiredFields |= survey(string(step.get("type")), step.get("params"), steps, kinds);
                            }
                        }
                    }
                } else {
                    requiredFields = survey(string(item.get("step")), item.get("params"), steps, kinds);
                }
                Stage stage =
                        new Stage(i, key, Set.copyOf(steps), Set.copyOf(kinds), requiredFields, item.get("exits"));
                stageList.add(stage);
                if (key != null) stages.putIfAbsent(key, stage);
                if (steps.contains(SCORE)) scoreStage = true;
            }
        }
        JsonNode rules = document.get("filter_rules");
        if (rules != null && rules.isArray()) {
            for (int i = 0; i < rules.size(); i++) {
                JsonNode rule = rules.get(i);
                if (rule.isObject() && JUNK.equals(string(rule.get("then")))) rulesToJunk = true;
            }
        }
        if (stages.containsKey(NEW)) reachable = reach();
    }

    /**
     * Notes one step of a stage: its type, a payment's kind, and returns whether it is a qualify step with
     * required_fields.
     */
    private static boolean survey(String type, JsonNode params, Set<String> steps, Set<String> kinds) {
        if (type == null) return false;
        steps.add(type);
        if (params == null || !params.isObject()) return false;
        if (PAYMENT.equals(type)) {
            String kind = string(params.get("kind"));
            if (kind != null) kinds.add(kind);
        }
        JsonNode fields = params.get("required_fields");
        return QUALIFY.equals(type) && fields != null && fields.isArray() && !fields.isEmpty();
    }

    /**
     * From new, along exits, along filter rules from a scoring stage to Junk, and to the stages the engine moves any open
     * lead to (workflow-spec.md section 3).
     */
    private Set<String> reach() {
        Set<String> seen = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        List<String> starts = new ArrayList<>();
        starts.add(NEW);
        starts.addAll(ConfigFormatV1.ENGINE_TARGETS);
        for (String start : starts) {
            if (stages.containsKey(start) && seen.add(start)) queue.add(start);
        }
        while (!queue.isEmpty()) {
            Stage stage = stages.get(queue.poll());
            List<String> next = new ArrayList<>();
            JsonNode exits = stage.exits();
            if (exits != null && exits.isArray()) {
                for (int i = 0; i < exits.size(); i++) {
                    JsonNode exit = exits.get(i);
                    String to = exit.isObject() ? string(exit.get("to")) : null;
                    if (to != null) next.add(to);
                }
            }
            if (stage.steps().contains(SCORE) && rulesToJunk) next.add(JUNK);
            for (String key : next) {
                if (stages.containsKey(key) && seen.add(key)) queue.add(key);
            }
        }
        return seen;
    }

    // The document.

    private void schemaVersion(JsonPath at, JsonNode value) {
        if (!value.isIntegralNumber()) {
            problems.add(at, TYPE_INVALID);
        } else if (ConfigFormat.of(value).isEmpty()) {
            problems.add(at, SCHEMA_VERSION_UNSUPPORTED);
        }
    }

    private void template(JsonPath at, JsonNode value) {
        if (!value.isString()) {
            problems.add(at, TYPE_INVALID);
        } else if (!ConfigFormatV1.TEMPLATES.contains(value.stringValue())) {
            problems.add(at, TEMPLATE_UNKNOWN);
        } else if (!value.stringValue().equals(workflowTemplate)) {
            problems.add(at, VALUE_INVALID);
        }
    }

    private void stageReference(JsonPath at, JsonNode value) {
        if (!value.isString()) {
            problems.add(at, TYPE_INVALID);
        } else if (!stages.containsKey(value.stringValue())) {
            problems.add(at, STAGE_UNKNOWN);
        }
    }

    private void quietHours(JsonPath at, JsonNode value) {
        if (!value.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            switch (member.getKey()) {
                case "start", "end" -> clock(memberAt, member.getValue());
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, value, "start", "end");
        String start = string(value.get("start"));
        String end = string(value.get("end"));
        if (isClock(start) && isClock(end) && start.equals(end)) problems.add(at.member("end"), VALUE_INVALID);
    }

    private void clock(JsonPath at, JsonNode value) {
        if (!value.isString()) {
            problems.add(at, TYPE_INVALID);
        } else if (!isClock(value.stringValue())) {
            problems.add(at, VALUE_INVALID);
        }
    }

    private static boolean isClock(String value) {
        return value != null && ConfigFormatV1.CLOCK.matcher(value).matches();
    }

    // Stages.

    private void stages(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        if (value.isEmpty()) {
            problems.add(at, VALUE_INVALID);
            return;
        }
        if (!stages.containsKey(NEW)) problems.add(at, STAGE_NEW_MISSING);
        if (!stages.containsKey(NEEDS_HUMAN)) problems.add(at, STAGE_NEEDS_HUMAN_MISSING);
        for (int i = 0; i < value.size(); i++) stage(at.index(i), value.get(i), stageList.get(i));
    }

    private void stage(JsonPath at, JsonNode node, Stage stage) {
        if (stage == null) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        boolean first = stage.key() != null && stages.get(stage.key()).index() == stage.index();
        if (first && reachable != null && !reachable.contains(stage.key())) problems.add(at, STAGE_UNREACHABLE);
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "key" -> stageKey(memberAt, value, first);
                case "name" -> text(memberAt, value, 1, ConfigFormatV1.MAX_STAGE_NAME);
                // Format v1: one step and its parameters; format v2: a list of steps instead.
                case "step" -> {
                    if (format.stepLists()) problems.add(memberAt, FIELD_UNKNOWN);
                    else step(memberAt, value);
                }
                case "params" -> {
                    if (format.stepLists()) problems.add(memberAt, FIELD_UNKNOWN);
                    else stageParams(memberAt, value, node.get("step"));
                }
                case "steps" -> {
                    if (format.stepLists()) steps(memberAt, value);
                    else problems.add(memberAt, FIELD_UNKNOWN);
                }
                case "timers" -> timers(memberAt, value);
                case "exits" -> exits(memberAt, value, stage);
                case "approval" -> bool(memberAt, value);
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, node, "key");
        boolean reserved = stage.key() != null && ConfigFormatV1.RESERVED_STAGES.containsKey(stage.key());
        if (node.get("name") == null && !reserved) problems.add(at.member("name"), FIELD_REQUIRED);
        if (!format.stepLists()) requiredParams(at, string(node.get("step")), node.get("params"));
    }

    private void stageKey(JsonPath at, JsonNode value, boolean first) {
        if (!value.isString()) {
            problems.add(at, TYPE_INVALID);
        } else if (!ConfigFormatV1.KEY.matcher(value.stringValue()).matches()) {
            problems.add(at, VALUE_INVALID);
        } else if (!first) {
            problems.add(at, STAGE_KEY_DUPLICATE);
        }
    }

    private void step(JsonPath at, JsonNode value) {
        if (!value.isString()) {
            problems.add(at, TYPE_INVALID);
        } else if (!ConfigFormatV1.STEPS.containsKey(value.stringValue())) {
            problems.add(at, STEP_UNKNOWN);
        }
    }

    /** Format v2's steps: at most 10, in run order, each type at most once in the stage. */
    private void steps(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        if (value.size() > ConfigFormatV2.MAX_STEPS) problems.add(at, VALUE_INVALID);
        Set<String> types = new HashSet<>();
        for (int i = 0; i < value.size(); i++) stepItem(at.index(i), value.get(i), types);
    }

    private void stepItem(JsonPath at, JsonNode node, Set<String> types) {
        if (!node.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "type" -> {
                    step(memberAt, value);
                    if (value.isString()
                            && ConfigFormatV1.STEPS.containsKey(value.stringValue())
                            && !types.add(value.stringValue())) {
                        problems.add(memberAt, STEP_DUPLICATE);
                    }
                }
                case "params" -> params(memberAt, value, string(node.get("type")));
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, node, "type");
        requiredParams(at, string(node.get("type")), node.get("params"));
    }

    // Step parameters.

    /** Format v1's stage parameters, which belong to its step. */
    private void stageParams(JsonPath at, JsonNode value, JsonNode stepNode) {
        if (stepNode == null) {
            problems.add(at, FIELD_UNKNOWN); // parameters belong to a step
            return;
        }
        params(at, value, string(stepNode));
    }

    /** A step's parameters, for a step type; nothing for a missing or unknown one, which is reported itself. */
    private void params(JsonPath at, JsonNode value, String step) {
        if (step == null || !ConfigFormatV1.STEPS.containsKey(step)) return;
        if (!value.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        Map<String, Param> spec = ConfigFormatV1.STEPS.get(step);
        String kind = PAYMENT.equals(step) ? string(value.get("kind")) : null;
        boolean otherKind = kind != null && spec.get("kind").values().contains(kind) && !ADVANCE.equals(kind);
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            Param param = spec.get(member.getKey());
            if (param == null
                    && format.stepLists()
                    && ConfigFormatV2.MESSAGE.equals(member.getKey())
                    && ConfigFormatV2.MESSAGE_STEPS.contains(step)) {
                message(memberAt, member.getValue());
            } else if (param == null
                    && format.stepLists()
                    && ConfigFormatV2.TASKS.equals(member.getKey())
                    && ConfigFormatV2.TASK_STEPS.contains(step)) {
                tasks(memberAt, member.getValue());
            } else if (param == null) {
                problems.add(memberAt, FIELD_UNKNOWN);
            } else if (otherKind && "advance_pct".equals(member.getKey())) {
                problems.add(memberAt, VALUE_INVALID); // an advance percentage belongs to an advance payment only
            } else {
                param(memberAt, member.getValue(), param);
            }
        }
    }

    /** A job step's tasks (format v2, step 3.9c): 1 to 20, each checked whatever the list's size. */
    private void tasks(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        if (value.isEmpty() || value.size() > ConfigFormatV2.MAX_TASKS) problems.add(at, VALUE_INVALID);
        for (int i = 0; i < value.size(); i++) task(at.index(i), value.get(i));
    }

    /**
     * A task the engine opens (format v2, step 3.9c): {@code title} 1 to 200 characters with no control characters,
     * and an optional {@code due_after_hours} from 0 to 8,760.
     */
    private void task(JsonPath at, JsonNode value) {
        if (!value.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode item = member.getValue();
            switch (member.getKey()) {
                case ConfigFormatV2.TASK_TITLE -> {
                    if (item.isString() && CONTROL.matcher(item.stringValue()).find()) {
                        problems.add(memberAt, VALUE_INVALID); // one line, as a member's task title (section 3)
                    } else {
                        text(memberAt, item, 1, ConfigFormatV2.MAX_TASK_TITLE);
                    }
                }
                case ConfigFormatV2.DUE_AFTER_HOURS -> integer(memberAt, item, 0, ConfigFormatV2.MAX_DUE_AFTER_HOURS);
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, value, ConfigFormatV2.TASK_TITLE);
    }

    /**
     * A step's message (format v2, step 3.5b): text, a template, or both. Its template must be one of the business's,
     * looked up by name and language when both are valid.
     */
    private void message(JsonPath at, JsonNode value) {
        if (!value.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            switch (member.getKey()) {
                case "text" -> text(memberAt, member.getValue(), 1, ConfigFormatV2.MAX_MESSAGE_TEXT);
                case "template" -> messageTemplate(memberAt, member.getValue());
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        if (value.get("text") == null && value.get("template") == null) {
            problems.add(at.member("text"), FIELD_REQUIRED);
        }
    }

    private void messageTemplate(JsonPath at, JsonNode value) {
        if (!value.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode item = member.getValue();
            switch (member.getKey()) {
                case "name" -> text(memberAt, item, 1, ConfigFormatV2.MAX_TEMPLATE_NAME);
                case "language" -> text(memberAt, item, 1, ConfigFormatV2.MAX_TEMPLATE_LANGUAGE);
                case "values" -> templateValues(memberAt, item);
                case "named_values" -> namedValues(memberAt, item);
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, value, "name", "language");
        if (value.get("values") != null && value.get("named_values") != null) problems.add(at, VALUE_INVALID);
        String name = string(value.get("name"));
        String language = string(value.get("language"));
        if (templates != null
                && isText(name, ConfigFormatV2.MAX_TEMPLATE_NAME)
                && isText(language, ConfigFormatV2.MAX_TEMPLATE_LANGUAGE)
                && !templates.has(name, language)) {
            problems.add(at, MESSAGE_TEMPLATE_UNKNOWN);
        }
    }

    /** Positional values: at most 100 texts. */
    private void templateValues(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        if (value.size() > ConfigFormatV2.MAX_TEMPLATE_VALUES) problems.add(at, VALUE_INVALID);
        for (int i = 0; i < value.size(); i++) {
            text(at.index(i), value.get(i), 1, ConfigFormatV2.MAX_MESSAGE_TEXT);
        }
    }

    /** Named values: at most 100, each under a name Meta allows. */
    private void namedValues(JsonPath at, JsonNode value) {
        if (!value.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        if (value.size() > ConfigFormatV2.MAX_TEMPLATE_VALUES) problems.add(at, VALUE_INVALID);
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            if (!NAMED_VALUE.matcher(member.getKey()).matches()) {
                problems.add(memberAt, VALUE_INVALID);
            } else {
                text(memberAt, member.getValue(), 1, ConfigFormatV2.MAX_MESSAGE_TEXT);
            }
        }
    }

    private static boolean isText(String text, int max) {
        return text != null && !text.isBlank() && text.codePointCount(0, text.length()) <= max;
    }

    /** A payment step's kind, and an advance payment's percentage; {@code at} holds the step's params. */
    private void requiredParams(JsonPath at, String step, JsonNode params) {
        if (!PAYMENT.equals(step)) return;
        if (params != null && !params.isObject()) return; // reported as the wrong type
        JsonPath paramsAt = at.member("params");
        JsonNode kind = params == null ? null : params.get("kind");
        if (kind == null) {
            problems.add(paramsAt.member("kind"), FIELD_REQUIRED);
        } else if (ADVANCE.equals(string(kind)) && params.get("advance_pct") == null) {
            problems.add(paramsAt.member("advance_pct"), FIELD_REQUIRED);
        }
    }

    private void param(JsonPath at, JsonNode value, Param param) {
        switch (param.kind()) {
            case INTEGER -> integer(at, value, param.min(), param.max());
            case BOOLEAN -> bool(at, value);
            case TEXT -> text(at, value, param.min(), param.max());
            case CHOICE -> {
                if (!value.isString()) {
                    problems.add(at, TYPE_INVALID);
                } else if (!param.values().contains(value.stringValue())) {
                    problems.add(at, VALUE_INVALID);
                }
            }
            case TEXTS -> {
                if (!value.isArray()) {
                    problems.add(at, TYPE_INVALID);
                    return;
                }
                for (int i = 0; i < value.size(); i++) text(at.index(i), value.get(i), param.min(), param.max());
            }
            case LEAD_FIELDS -> leadFields(at, value);
            case BAND_THRESHOLDS -> bandThresholds(at, value);
        }
    }

    private void leadFields(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < value.size(); i++) {
            JsonNode field = value.get(i);
            if (!field.isString()) {
                problems.add(at.index(i), TYPE_INVALID);
            } else if (!ConfigFormatV1.isLeadField(field.stringValue()) || !seen.add(field.stringValue())) {
                problems.add(at.index(i), VALUE_INVALID);
            }
        }
    }

    private void bandThresholds(JsonPath at, JsonNode value) {
        if (!value.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            switch (member.getKey()) {
                case "hot", "warm" -> integer(memberAt, member.getValue(), 0, 100);
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, value, "hot", "warm");
        JsonNode hot = value.get("hot");
        JsonNode warm = value.get("warm");
        if (isInt(hot, 0, 100) && isInt(warm, 0, 100) && hot.intValue() <= warm.intValue()) {
            problems.add(at.member("hot"), VALUE_INVALID);
        }
    }

    // Timers.

    private void timers(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        Set<String> types = new HashSet<>();
        for (int i = 0; i < value.size(); i++) timer(at.index(i), value.get(i), types);
    }

    private void timer(JsonPath at, JsonNode node, Set<String> types) {
        if (!node.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        int waits = validWaits(node.get("after_hours"));
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "type" -> {
                    if (!value.isString()) {
                        problems.add(memberAt, TYPE_INVALID);
                    } else if (!ConfigFormatV1.TIMER_TYPES.contains(value.stringValue())) {
                        problems.add(memberAt, TIMER_TYPE_UNKNOWN);
                    } else if (!types.add(value.stringValue())) {
                        problems.add(memberAt, TIMER_DUPLICATE);
                    }
                }
                case "after_hours" -> afterHours(memberAt, value);
                case "max_attempts" -> integer(memberAt, value, 1, waits > 0 ? waits : Integer.MAX_VALUE);
                case ConfigFormatV2.MESSAGE -> {
                    if (format.stepLists()) {
                        message(memberAt, value);
                    } else {
                        problems.add(memberAt, FIELD_UNKNOWN);
                    }
                }
                case ConfigFormatV2.AFTER_LAST -> {
                    if (!format.stepLists()) {
                        problems.add(memberAt, FIELD_UNKNOWN);
                    } else if (!value.isString()) {
                        problems.add(memberAt, TYPE_INVALID);
                    } else if (!ConfigFormatV2.AFTER_LAST_VALUES.contains(value.stringValue())) {
                        problems.add(memberAt, VALUE_INVALID);
                    }
                }
                case ConfigFormatV2.AFTER_LAST_HOURS -> {
                    if (format.stepLists()) {
                        integer(memberAt, value, 1, Integer.MAX_VALUE);
                    } else {
                        problems.add(memberAt, FIELD_UNKNOWN);
                    }
                }
                case ConfigFormatV2.AFTER_LAST_TASK -> {
                    if (format.stepLists()) {
                        task(memberAt, value);
                    } else {
                        problems.add(memberAt, FIELD_UNKNOWN);
                    }
                }
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, node, "type", "after_hours", "max_attempts");
        if (format.stepLists()) afterLast(at, node, waits);
    }

    /**
     * What follows a follow-up's last attempt (format v2, step 3.6b): {@code after_last_hours} required with
     * {@code lost}, {@code needs_human} and {@code task}, allowed only with them, and later than the last attempt's
     * hours; {@code lost} needs the config's lost stage. {@code after_last_task} (step 3.9c) required with {@code task},
     * and allowed only with it.
     */
    private void afterLast(JsonPath at, JsonNode node, int waits) {
        JsonNode afterLast = node.get(ConfigFormatV2.AFTER_LAST);
        JsonNode hours = node.get(ConfigFormatV2.AFTER_LAST_HOURS);
        String then = afterLast == null ? "none" : string(afterLast);
        if (then == null || !ConfigFormatV2.AFTER_LAST_VALUES.contains(then)) return;
        JsonNode task = node.get(ConfigFormatV2.AFTER_LAST_TASK);
        if (ConfigFormatV2.TASK.equals(then) && task == null) {
            problems.add(at.member(ConfigFormatV2.AFTER_LAST_TASK), FIELD_REQUIRED);
        } else if (!ConfigFormatV2.TASK.equals(then) && task != null) {
            problems.add(at.member(ConfigFormatV2.AFTER_LAST_TASK), VALUE_INVALID);
        }
        if ("none".equals(then)) {
            if (hours != null) problems.add(at.member(ConfigFormatV2.AFTER_LAST_HOURS), VALUE_INVALID);
            return;
        }
        if (hours == null) {
            problems.add(at.member(ConfigFormatV2.AFTER_LAST_HOURS), FIELD_REQUIRED);
        } else if (waits > 0 && isInt(hours, 1, Integer.MAX_VALUE)) {
            JsonNode attempts = node.get("max_attempts");
            if (isInt(attempts, 1, waits)
                    && hours.intValue()
                            <= node.get("after_hours")
                                    .get(attempts.intValue() - 1)
                                    .intValue()) {
                problems.add(at.member(ConfigFormatV2.AFTER_LAST_HOURS), VALUE_INVALID);
            }
        }
        if (ConfigFormatV1.LOST.equals(then) && !stages.containsKey(ConfigFormatV1.LOST)) {
            problems.add(at.member(ConfigFormatV2.AFTER_LAST), STAGE_UNKNOWN);
        }
    }

    private void afterHours(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        if (value.isEmpty()) {
            problems.add(at, VALUE_INVALID);
            return;
        }
        Integer previous = null;
        for (int i = 0; i < value.size(); i++) {
            JsonNode hours = value.get(i);
            if (!hours.isIntegralNumber()) {
                problems.add(at.index(i), TYPE_INVALID);
                previous = null;
            } else if (!isInt(hours, 1, Integer.MAX_VALUE) || (previous != null && hours.intValue() <= previous)) {
                problems.add(at.index(i), VALUE_INVALID);
                previous = isInt(hours, 1, Integer.MAX_VALUE) ? hours.intValue() : null;
            } else {
                previous = hours.intValue();
            }
        }
    }

    /** How many waits a valid after_hours list holds, else 0. */
    private static int validWaits(JsonNode value) {
        if (value == null || !value.isArray() || value.isEmpty()) return 0;
        int previous = 0;
        for (int i = 0; i < value.size(); i++) {
            JsonNode hours = value.get(i);
            if (!isInt(hours, 1, Integer.MAX_VALUE) || hours.intValue() <= previous) return 0;
            previous = hours.intValue();
        }
        return value.size();
    }

    // Exits.

    private void exits(JsonPath at, JsonNode value, Stage stage) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (int i = 0; i < value.size(); i++) exit(at.index(i), value.get(i), stage);
    }

    private void exit(JsonPath at, JsonNode node, Stage stage) {
        if (!node.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        // The event whose fields the exit's condition may read (format v2), whichever member comes first.
        String on = string(node.get("on"));
        String exitEvent = on != null && format.exitEvents().contains(on) ? on : null;
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "to" -> {
                    if (!value.isString()) {
                        problems.add(memberAt, TYPE_INVALID);
                    } else if (!stages.containsKey(value.stringValue())) {
                        problems.add(memberAt, STAGE_UNKNOWN);
                    } else if (value.stringValue().equals(stage.key())) {
                        problems.add(memberAt, VALUE_INVALID); // an exit leaves its stage
                    }
                }
                case "on" -> {
                    if (!value.isString()) {
                        problems.add(memberAt, TYPE_INVALID);
                    } else if (ConfigFormatV1.OPT_OUT_EVENT.equals(value.stringValue())
                            || (format.stepLists() && ConfigFormatV2.ACTION_FAILED.equals(value.stringValue()))) {
                        problems.add(memberAt, EVENT_NOT_ALLOWED);
                    } else if (!format.exitEvents().contains(value.stringValue())) {
                        problems.add(memberAt, EVENT_UNKNOWN);
                    }
                }
                case "if" -> conditions.check(memberAt, value, stage.requiredFields(), exitEvent);
                case "action" -> action(memberAt, value, on, stage);
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, node, "to", "on");
        if (format.stepLists() && ConfigFormatV2.ACTION_SUCCEEDED.equals(on)) required(at, node, "action");
    }

    /**
     * An exit's {@code action}: none exist in v1. In v2 (step 3.5a) it names an action of a step in the exit's own stage
     * (the action runs in the stage it moves the lead out of, workflow-spec.md section 4), and only on action.succeeded.
     */
    private void action(JsonPath at, JsonNode value, String on, Stage stage) {
        if (!value.isString()) {
            problems.add(at, TYPE_INVALID);
        } else if (!format.stepLists()) {
            problems.add(at, ACTION_UNKNOWN);
        } else if (!ConfigFormatV2.ACTION_SUCCEEDED.equals(on)) {
            problems.add(at, VALUE_INVALID);
        } else if (stage.steps().stream()
                .noneMatch(step ->
                        ConfigFormatV2.STEP_ACTIONS.getOrDefault(step, Set.of()).contains(value.stringValue()))) {
            problems.add(at, ACTION_UNKNOWN);
        }
    }

    // Filter rules and step conditions (workflow-spec.md section 7).

    private void filterRules(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        if (!value.isEmpty() && !scoreStage) problems.add(at, VALUE_INVALID); // filter rules run in the score step
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < value.size(); i++) filterRule(at.index(i), value.get(i), ids);
    }

    private void filterRule(JsonPath at, JsonNode node, Set<String> ids) {
        if (!node.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "id" -> {
                    if (!value.isString()) {
                        problems.add(memberAt, TYPE_INVALID);
                    } else if (!ConfigFormatV1.KEY.matcher(value.stringValue()).matches()) {
                        problems.add(memberAt, VALUE_INVALID);
                    } else if (!ids.add(value.stringValue())) {
                        problems.add(memberAt, FILTER_RULE_ID_DUPLICATE);
                    }
                }
                case "if" -> conditions.check(memberAt, value, false, null);
                case "then" -> {
                    if (!value.isString()) {
                        problems.add(memberAt, TYPE_INVALID);
                    } else if (!JUNK.equals(value.stringValue())) {
                        problems.add(memberAt, VALUE_INVALID);
                    } else if (!stages.containsKey(JUNK)) {
                        problems.add(memberAt, STAGE_UNKNOWN);
                    }
                }
                case "reason" -> text(memberAt, value, 1, ConfigFormatV1.MAX_REASON);
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, node, "id", "if", "then", "reason");
    }

    private void stepConditions(JsonPath at, JsonNode value) {
        if (!value.isArray()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (int i = 0; i < value.size(); i++) stepCondition(at.index(i), value.get(i));
    }

    private void stepCondition(JsonPath at, JsonNode node) {
        if (!node.isObject()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonPath memberAt = at.member(member.getKey());
            JsonNode value = member.getValue();
            switch (member.getKey()) {
                case "step" -> {
                    if (!value.isString()) {
                        problems.add(memberAt, TYPE_INVALID);
                    } else if (!usedStep(value.stringValue())) {
                        problems.add(memberAt, STEP_UNKNOWN);
                    }
                }
                case "enabled_if", "skip_if" -> conditions.check(memberAt, value, false, null);
                default -> problems.add(memberAt, FIELD_UNKNOWN);
            }
        }
        required(at, node, "step");
        boolean enabled = node.get("enabled_if") != null;
        boolean skipped = node.get("skip_if") != null;
        if (!enabled && !skipped) problems.add(at.member("enabled_if"), FIELD_REQUIRED);
        if (enabled && skipped) problems.add(at, VALUE_INVALID);
    }

    /** A step type some stage uses, or payment.<kind> for a payment step of that kind. */
    private boolean usedStep(String name) {
        int dot = name.indexOf('.');
        if (dot < 0) {
            return ConfigFormatV1.STEPS.containsKey(name)
                    && stageList.stream()
                            .anyMatch(stage -> stage != null && stage.steps().contains(name));
        }
        String type = name.substring(0, dot);
        String kind = name.substring(dot + 1);
        return PAYMENT.equals(type)
                && stageList.stream()
                        .anyMatch(stage -> stage != null && stage.paymentKinds().contains(kind));
    }

    // Values.

    private void required(JsonPath at, JsonNode node, String... names) {
        for (String name : names) {
            if (node.get(name) == null) problems.add(at.member(name), FIELD_REQUIRED);
        }
    }

    private void bool(JsonPath at, JsonNode value) {
        if (!value.isBoolean()) problems.add(at, TYPE_INVALID);
    }

    private void integer(JsonPath at, JsonNode value, int min, int max) {
        if (!value.isIntegralNumber()) {
            problems.add(at, TYPE_INVALID);
        } else if (!isInt(value, min, max)) {
            problems.add(at, VALUE_INVALID);
        }
    }

    private static boolean isInt(JsonNode value, int min, int max) {
        return value != null
                && value.isIntegralNumber()
                && value.canConvertToInt()
                && value.intValue() >= min
                && value.intValue() <= max;
    }

    /** min to max characters (code points), not blank. */
    private void text(JsonPath at, JsonNode value, int min, int max) {
        if (!value.isString()) {
            problems.add(at, TYPE_INVALID);
            return;
        }
        String text = value.stringValue();
        int length = text.codePointCount(0, text.length());
        if (text.isBlank() || length < min || length > max) problems.add(at, VALUE_INVALID);
    }

    private static String string(JsonNode node) {
        return node != null && node.isString() ? node.stringValue() : null;
    }
}
