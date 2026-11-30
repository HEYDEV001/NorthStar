package com.northstar.workflow.internal;

import static com.northstar.workflow.internal.ProblemCode.CONDITION_FIELD_UNKNOWN;
import static com.northstar.workflow.internal.ProblemCode.CONDITION_INVALID;
import static com.northstar.workflow.internal.ProblemCode.CONDITION_OPERATOR_UNKNOWN;

import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Conditions in a config's own format (workflow-spec.md section 7): one operator per object, over the fields section 7
 * names, and in format v2 also amount_due and, in an exit, its event's fields with their declared values (step 3.4c).
 * Only checked here; {@link Condition} reads them from a published version and {@link Conditions} evaluates them (step
 * 3.4b).
 */
final class ConditionRules {

    private final Problems problems;
    private final ConfigFormat format;

    ConditionRules(Problems problems, ConfigFormat format) {
        this.problems = problems;
        this.format = format;
    }

    /** Where a condition sits: whether all_required_fields is allowed, and the event of the exit it is in. */
    private record Place(boolean allRequiredFields, String exitEvent) {}

    /**
     * Checks one condition. {@code allRequiredFields} is whether it sits in an exit of a stage whose qualify step has
     * required_fields, the only place {@code {"all_required_fields": true}} is allowed; {@code exitEvent} is the event
     * of the exit it sits in (null outside an exit, or when the exit's on is not an event), whose fields format v2 lets
     * it read.
     */
    void check(JsonPath path, JsonNode condition, boolean allRequiredFields, String exitEvent) {
        condition(path, condition, 1, new Place(allRequiredFields, exitEvent));
    }

    private void condition(JsonPath path, JsonNode node, int depth, Place place) {
        if (depth > ConfigFormatV1.MAX_CONDITION_DEPTH || !node.isObject() || node.size() != 1) {
            problems.add(path, CONDITION_INVALID);
            return;
        }
        Map.Entry<String, JsonNode> only = node.properties().iterator().next();
        String operator = only.getKey();
        JsonNode operands = only.getValue();
        JsonPath at = path.member(operator);
        switch (operator) {
            case "all", "any" -> {
                if (!operands.isArray() || operands.isEmpty()) {
                    problems.add(at, CONDITION_INVALID);
                    return;
                }
                for (int i = 0; i < operands.size(); i++) {
                    condition(at.index(i), operands.get(i), depth + 1, place);
                }
            }
            case "not" -> condition(at, operands, depth + 1, place);
            case "eq", "neq", "gt", "gte", "lt", "lte", "contains" -> comparison(at, operands, false, place);
            case "in", "not_in" -> comparison(at, operands, true, place);
            case "exists" -> {
                if (!operands.isArray() || operands.size() != 1) {
                    problems.add(at, CONDITION_INVALID);
                    return;
                }
                field(at.index(0), operands.get(0), place);
            }
            case "within_zone" -> {
                if (!operands.isArray() || operands.size() != 2) {
                    problems.add(at, CONDITION_INVALID);
                    return;
                }
                field(at.index(0), operands.get(0), place);
                // A workspace setting: none exists yet (the service zone waits for step 4.6, decided 29 Nov 2026).
                problems.add(at.index(1), operands.get(1).isString() ? CONDITION_FIELD_UNKNOWN : CONDITION_INVALID);
            }
            case "all_required_fields" -> {
                if (!place.allRequiredFields() || !operands.isBoolean() || !operands.booleanValue()) {
                    problems.add(at, CONDITION_INVALID);
                }
            }
            default -> problems.add(at, CONDITION_OPERATOR_UNKNOWN);
        }
    }

    /** [field, value], or with {@code list} [field, [values]] with at least one value. */
    private void comparison(JsonPath at, JsonNode operands, boolean list, Place place) {
        if (!operands.isArray() || operands.size() != 2) {
            problems.add(at, CONDITION_INVALID);
            return;
        }
        String field = field(at.index(0), operands.get(0), place);
        JsonPath valueAt = at.index(1);
        JsonNode value = operands.get(1);
        if (!list) {
            value(valueAt, field, value, place);
            return;
        }
        if (!value.isArray() || value.isEmpty()) {
            problems.add(valueAt, CONDITION_INVALID);
            return;
        }
        for (int i = 0; i < value.size(); i++) value(valueAt.index(i), field, value.get(i), place);
    }

    /** The field's name if it is one this condition may read, else null (reported). */
    private String field(JsonPath at, JsonNode node, Place place) {
        if (!node.isString()) {
            problems.add(at, CONDITION_INVALID);
            return null;
        }
        if (!format.isConditionField(node.stringValue(), place.exitEvent())) {
            problems.add(at, CONDITION_FIELD_UNKNOWN);
            return null;
        }
        return node.stringValue();
    }

    /**
     * A string, number or boolean: an integer for budget, amount_due (paise) and score, a boolean for the contact
     * fields, and for an event field one of its declared values.
     */
    private void value(JsonPath at, String field, JsonNode node, Place place) {
        boolean scalar = node.isString() || node.isNumber() || node.isBoolean();
        boolean fits = true;
        if (field != null) {
            boolean integerOk = !ConfigFormat.isIntegerField(field) || node.isIntegralNumber();
            boolean booleanOk = !ConfigFormatV1.BOOLEAN_FIELDS.contains(field) || node.isBoolean();
            Set<String> declared = ConfigFormatV2.eventFieldValues(place.exitEvent(), field);
            boolean listed = declared == null || (node.isString() && declared.contains(node.stringValue()));
            fits = integerOk && booleanOk && listed;
        }
        if (!scalar || !fits) problems.add(at, CONDITION_INVALID);
    }
}
