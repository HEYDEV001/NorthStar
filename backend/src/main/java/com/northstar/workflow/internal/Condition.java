package com.northstar.workflow.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * A condition of format v1 (workflow-spec.md section 7) as the engine evaluates it (step 3.4b, {@link Conditions}), read
 * from a published version's config. {@link ConditionRules} checked it at publish; {@link #read} reads the shapes those
 * rules accept and nothing else, so a stored condition it cannot read makes the version unreadable. {@code within_zone}
 * is refused by format v1 (no service zone exists, step 4.6), so it is never read.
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
     * Reads a stored condition, or empty when it is not one format v1 accepts there. {@code requiredFields} is the stage
     * step's required_fields, empty when it has none (and {@code all_required_fields} is then not allowed).
     */
    static Optional<Condition> read(JsonNode node, List<String> requiredFields) {
        try {
            return Optional.of(Reader.condition(node, requiredFields, 1));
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

        static Condition condition(JsonNode node, List<String> requiredFields, int depth) {
            if (depth > ConfigFormatV1.MAX_CONDITION_DEPTH || node == null || !node.isObject() || node.size() != 1) {
                throw new Unreadable();
            }
            Map.Entry<String, JsonNode> only = node.properties().iterator().next();
            JsonNode operands = only.getValue();
            return switch (only.getKey()) {
                case "all" -> new All(parts(operands, requiredFields, depth));
                case "any" -> new Any(parts(operands, requiredFields, depth));
                case "not" -> new Not(condition(operands, requiredFields, depth + 1));
                case "eq" -> compare(Comparison.EQ, operands);
                case "neq" -> compare(Comparison.NEQ, operands);
                case "gt" -> compare(Comparison.GT, operands);
                case "gte" -> compare(Comparison.GTE, operands);
                case "lt" -> compare(Comparison.LT, operands);
                case "lte" -> compare(Comparison.LTE, operands);
                case "contains" -> compare(Comparison.CONTAINS, operands);
                case "in" -> in(operands, false);
                case "not_in" -> in(operands, true);
                case "exists" -> {
                    if (!operands.isArray() || operands.size() != 1) throw new Unreadable();
                    yield new Exists(field(operands.get(0)));
                }
                case "all_required_fields" -> {
                    if (requiredFields.isEmpty() || !operands.isBoolean() || !operands.booleanValue()) {
                        throw new Unreadable();
                    }
                    yield new AllRequiredFields(requiredFields);
                }
                default -> throw new Unreadable();
            };
        }

        private static List<Condition> parts(JsonNode operands, List<String> requiredFields, int depth) {
            if (!operands.isArray() || operands.isEmpty()) throw new Unreadable();
            List<Condition> parts = new ArrayList<>();
            for (JsonNode part : operands) parts.add(condition(part, requiredFields, depth + 1));
            return parts;
        }

        private static Condition compare(Comparison comparison, JsonNode operands) {
            if (!operands.isArray() || operands.size() != 2) throw new Unreadable();
            return new Compare(comparison, field(operands.get(0)), value(operands.get(1)));
        }

        private static Condition in(JsonNode operands, boolean negated) {
            if (!operands.isArray() || operands.size() != 2) throw new Unreadable();
            JsonNode listed = operands.get(1);
            if (!listed.isArray() || listed.isEmpty()) throw new Unreadable();
            List<Conditions.Value> values = new ArrayList<>();
            for (JsonNode value : listed) values.add(value(value));
            return new In(field(operands.get(0)), values, negated);
        }

        private static String field(JsonNode node) {
            if (!node.isString() || !ConfigFormatV1.isConditionField(node.stringValue())) throw new Unreadable();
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
