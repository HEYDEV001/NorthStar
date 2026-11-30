package com.northstar.workflow.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * A condition (workflow-spec.md section 7) as the engine evaluates it (step 3.4b, {@link Conditions}), read from a
 * published version's config in the version's own format. {@link ConditionRules} checked it at publish; {@link #read}
 * reads the shapes those rules accept and the fields they allow there (format v2's amount_due and its exit's event
 * fields, step 3.4c) and nothing else, so a stored condition it cannot read makes the version unreadable.
 * {@code within_zone} is refused by both formats (no service zone exists, step 4.6), so it is never read.
 */
sealed interface Condition {

    record All(List<Condition> parts) implements Condition {

        public All {
            parts = List.copyOf(parts);
        }
    }

    record Any(List<Condition> parts) implements Condition {

        public Any {
            parts = List.copyOf(parts);
        }
    }

    record Not(Condition part) implements Condition {

        public Not {
            Objects.requireNonNull(part, "part");
        }
    }

    /** {@code eq}, {@code neq}, {@code gt}, {@code gte}, {@code lt}, {@code lte} or {@code contains}: a field and a value. */
    record Compare(Comparison comparison, String field, Conditions.Value value) implements Condition {

        public Compare {
            Objects.requireNonNull(comparison, "comparison");
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(value, "value");
        }
    }

    /** {@code in}, or with {@code negated} {@code not_in}: a field and its values. */
    record In(String field, List<Conditions.Value> values, boolean negated) implements Condition {

        public In {
            Objects.requireNonNull(field, "field");
            values = List.copyOf(values);
        }
    }

    record Exists(String field) implements Condition {

        public Exists {
            Objects.requireNonNull(field, "field");
        }
    }

    /** {@code {"all_required_fields": true}}: every field of the stage step's required_fields has a value. */
    record AllRequiredFields(List<String> fields) implements Condition {

        public AllRequiredFields {
            fields = List.copyOf(fields);
        }
    }

    enum Comparison {
        EQ,
        NEQ,
        GT,
        GTE,
        LT,
        LTE,
        CONTAINS
    }

    /**
     * Reads a stored condition, or empty when it is not one its format accepts there. {@code requiredFields} is the
     * stage's qualify step's required_fields, empty when it has none (and {@code all_required_fields} is then not
     * allowed); {@code exitEvent} the event of the exit it sits in (null outside an exit), whose fields format v2 lets it
     * read.
     */
    static Optional<Condition> read(JsonNode node, List<String> requiredFields, ConfigFormat format, String exitEvent) {
        try {
            return Optional.of(Reader.condition(node, new Reader.Scope(requiredFields, format, exitEvent), 1));
        } catch (Reader.Unreadable unreadable) {
            return Optional.empty();
        }
    }

    /** The reader, mirroring ConditionRules' shapes. */
    final class Reader {

        private Reader() {}

        /** Not a condition format v1 accepts here. No stack trace: it is an answer, not a failure. */
        static final class Unreadable extends RuntimeException {

            Unreadable() {
                super(null, null, false, false);
            }
        }

        /** Where the condition sits: its stage's required fields, its config's format and its exit's event. */
        record Scope(List<String> requiredFields, ConfigFormat format, String exitEvent) {

            Scope {
                requiredFields = List.copyOf(requiredFields);
                Objects.requireNonNull(format, "format");
            }
        }

        static Condition condition(JsonNode node, Scope scope, int depth) {
            if (depth > ConfigFormatV1.MAX_CONDITION_DEPTH || node == null || !node.isObject() || node.size() != 1) {
                throw new Unreadable();
            }
            Map.Entry<String, JsonNode> only = node.properties().iterator().next();
            JsonNode operands = only.getValue();
            return switch (only.getKey()) {
                case "all" -> new All(parts(operands, scope, depth));
                case "any" -> new Any(parts(operands, scope, depth));
                case "not" -> new Not(condition(operands, scope, depth + 1));
                case "eq" -> compare(Comparison.EQ, operands, scope);
                case "neq" -> compare(Comparison.NEQ, operands, scope);
                case "gt" -> compare(Comparison.GT, operands, scope);
                case "gte" -> compare(Comparison.GTE, operands, scope);
                case "lt" -> compare(Comparison.LT, operands, scope);
                case "lte" -> compare(Comparison.LTE, operands, scope);
                case "contains" -> compare(Comparison.CONTAINS, operands, scope);
                case "in" -> in(operands, false, scope);
                case "not_in" -> in(operands, true, scope);
                case "exists" -> {
                    if (!operands.isArray() || operands.size() != 1) throw new Unreadable();
                    yield new Exists(field(operands.get(0), scope));
                }
                case "all_required_fields" -> {
                    if (scope.requiredFields().isEmpty() || !operands.isBoolean() || !operands.booleanValue()) {
                        throw new Unreadable();
                    }
                    yield new AllRequiredFields(scope.requiredFields());
                }
                default -> throw new Unreadable();
            };
        }

        private static List<Condition> parts(JsonNode operands, Scope scope, int depth) {
            if (!operands.isArray() || operands.isEmpty()) throw new Unreadable();
            List<Condition> parts = new ArrayList<>();
            for (JsonNode part : operands) parts.add(condition(part, scope, depth + 1));
            return parts;
        }

        private static Condition compare(Comparison comparison, JsonNode operands, Scope scope) {
            if (!operands.isArray() || operands.size() != 2) throw new Unreadable();
            return new Compare(comparison, field(operands.get(0), scope), value(operands.get(1)));
        }

        private static Condition in(JsonNode operands, boolean negated, Scope scope) {
            if (!operands.isArray() || operands.size() != 2) throw new Unreadable();
            JsonNode listed = operands.get(1);
            if (!listed.isArray() || listed.isEmpty()) throw new Unreadable();
            List<Conditions.Value> values = new ArrayList<>();
            for (JsonNode value : listed) values.add(value(value));
            return new In(field(operands.get(0), scope), values, negated);
        }

        private static String field(JsonNode node, Scope scope) {
            if (!node.isString() || !scope.format().isConditionField(node.stringValue(), scope.exitEvent())) {
                throw new Unreadable();
            }
            return node.stringValue();
        }

        /** A string, number or boolean. */
        private static Conditions.Value value(JsonNode node) {
            if (node.isString()) return new Conditions.Text(node.stringValue());
            if (node.isNumber()) return new Conditions.Numeric(node.decimalValue());
            if (node.isBoolean()) return new Conditions.Bool(node.booleanValue());
            throw new Unreadable();
        }
    }
}
