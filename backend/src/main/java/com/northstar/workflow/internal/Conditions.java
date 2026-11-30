package com.northstar.workflow.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * How a {@link Condition} is evaluated (step 3.4b, workflow-spec.md section 7; decided 29 Nov 2026), as a plain function
 * of the facts it reads, with no database: three values, a missing field false for every operator but {@code exists},
 * texts compared ignoring case and leading and trailing white space (the values will come from AI extraction), and
 * orderings only between numbers, dates and times.
 */
final class Conditions {

    /** Dates as conditions write them. */
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private Conditions() {}

    /**
     * A condition's value: unknown is a value that cannot be known (format v2, step 3.4c: the amount due until Phase 5,
     * and an event field in a member's move, which has no event).
     */
    enum Truth {
        TRUE,
        FALSE,
        UNKNOWN;

        static Truth of(boolean value) {
            return value ? TRUE : FALSE;
        }

        Truth not() {
            return switch (this) {
                case TRUE -> FALSE;
                case FALSE -> TRUE;
                case UNKNOWN -> UNKNOWN;
            };
        }
    }

    /** A value a field holds, or a condition compares it with (a text, a number or a boolean). */
    sealed interface Value {}

    /** A text, as stored; comparisons fold its case and ignore its leading and trailing white space. */
    record Text(String text) implements Value {

        Text {
            Objects.requireNonNull(text, "text");
        }
    }

    record Numeric(BigDecimal number) implements Value {

        Numeric {
            Objects.requireNonNull(number, "number");
        }
    }

    record Bool(boolean value) implements Value {}

    record Day(LocalDate date) implements Value {

        Day {
            Objects.requireNonNull(date, "date");
        }
    }

    record Clock(LocalTime time) implements Value {

        Clock {
            Objects.requireNonNull(time, "time");
        }
    }

    /** A JSON array (a requirement): {@code contains} looks for an element. */
    record Items(List<Value> items) implements Value {

        Items {
            items = List.copyOf(items);
        }
    }

    /** A JSON object or null inside a list: it compares with nothing. */
    record Other() implements Value {}

    /** A field as a condition reads it: a value, or none. */
    sealed interface Reading {}

    record Present(Value value) implements Reading {

        Present {
            Objects.requireNonNull(value, "value");
        }
    }

    /** No value: missing (false for every operator but exists), or unknown (a value that cannot be known). */
    enum Absent implements Reading {
        MISSING,
        UNKNOWN
    }

    /** What a condition reads of one lead, by field name (workflow-spec.md section 7). */
    @FunctionalInterface
    interface Facts {
        Reading read(String field);
    }

    // Readings of stored values.

    /** A text field: missing when null or empty once its leading and trailing white space is ignored. */
    static Reading text(String text) {
        return text == null || strip(text).isEmpty() ? Absent.MISSING : new Present(new Text(text));
    }

    static Reading number(Long number) {
        return number == null ? Absent.MISSING : new Present(new Numeric(BigDecimal.valueOf(number)));
    }

    static Reading number(Integer number) {
        return number == null ? Absent.MISSING : new Present(new Numeric(BigDecimal.valueOf(number)));
    }

    static Reading bool(Boolean value) {
        return value == null ? Absent.MISSING : new Present(new Bool(value));
    }

    static Reading date(LocalDate date) {
        return date == null ? Absent.MISSING : new Present(new Day(date));
    }

    static Reading time(LocalTime time) {
        return time == null ? Absent.MISSING : new Present(new Clock(time));
    }

    /**
     * A requirement's JSON value, by its type: a string is a text (missing when blank), a number a number, a boolean a
     * boolean, an array a list; null or none is missing, and an object compares with nothing.
     */
    static Reading json(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return Absent.MISSING;
        if (node.isString()) return text(node.stringValue());
        return new Present(element(node));
    }

    private static Value element(JsonNode node) {
        if (node.isString()) return new Text(node.stringValue());
        if (node.isNumber()) return new Numeric(node.decimalValue());
        if (node.isBoolean()) return new Bool(node.booleanValue());
        if (node.isArray()) {
            List<Value> items = new ArrayList<>();
            for (JsonNode item : node) items.add(element(item));
            return new Items(items);
        }
        return new Other();
    }

    // Evaluation.

    /** The condition's value for these facts. Each part reads its field only when it is evaluated. */
    static Truth evaluate(Condition condition, Facts facts) {
        return switch (condition) {
            case Condition.All all -> {
                Truth result = Truth.TRUE;
                for (Condition part : all.parts()) {
                    Truth truth = evaluate(part, facts);
                    if (truth == Truth.FALSE) yield Truth.FALSE;
                    if (truth == Truth.UNKNOWN) result = Truth.UNKNOWN;
                }
                yield result;
            }
            case Condition.Any any -> {
                Truth result = Truth.FALSE;
                for (Condition part : any.parts()) {
                    Truth truth = evaluate(part, facts);
                    if (truth == Truth.TRUE) yield Truth.TRUE;
                    if (truth == Truth.UNKNOWN) result = Truth.UNKNOWN;
                }
                yield result;
            }
            case Condition.Not not -> evaluate(not.part(), facts).not();
            case Condition.Exists exists -> leaf(facts.read(exists.field()), value -> true);
            case Condition.AllRequiredFields required -> {
                Truth result = Truth.TRUE;
                for (String field : required.fields()) {
                    Truth truth = leaf(facts.read(field), value -> true);
                    if (truth == Truth.FALSE) yield Truth.FALSE;
                    if (truth == Truth.UNKNOWN) result = Truth.UNKNOWN;
                }
                yield result;
            }
            case Condition.Compare compare ->
                leaf(facts.read(compare.field()), value -> compare(compare.comparison(), value, compare.value()));
            case Condition.In in ->
                leaf(
                        facts.read(in.field()),
                        value -> in.values().stream().anyMatch(listed -> equal(value, listed)) != in.negated());
        };
    }

    private static Truth leaf(Reading reading, Predicate<Value> test) {
        return switch (reading) {
            case Present present -> Truth.of(test.test(present.value()));
            case Absent absent -> absent == Absent.UNKNOWN ? Truth.UNKNOWN : Truth.FALSE;
        };
    }

    private static boolean compare(Condition.Comparison comparison, Value field, Value value) {
        return switch (comparison) {
            case EQ -> equal(field, value);
            case NEQ -> !equal(field, value);
            case GT -> ordered(field, value, order -> order > 0);
            case GTE -> ordered(field, value, order -> order >= 0);
            case LT -> ordered(field, value, order -> order < 0);
            case LTE -> ordered(field, value, order -> order <= 0);
            case CONTAINS -> contains(field, value);
        };
    }

    /** Two values of the same kind that are equal: texts folded, numbers by value, a date or time with its text. */
    static boolean equal(Value field, Value value) {
        if (field instanceof Text a && value instanceof Text b)
            return fold(a.text()).equals(fold(b.text()));
        if (field instanceof Numeric a && value instanceof Numeric b)
            return a.number().compareTo(b.number()) == 0;
        if (field instanceof Bool a && value instanceof Bool b) return a.value() == b.value();
        Integer order = order(field, value);
        return order != null && order == 0;
    }

    private static boolean ordered(Value field, Value value, Predicate<Integer> test) {
        Integer order = order(field, value);
        return order != null && test.test(order);
    }

    /** The order of a number and a number, a date and a YYYY-MM-DD text, a time and an HH:MM text; else null. */
    private static Integer order(Value field, Value value) {
        if (field instanceof Numeric a && value instanceof Numeric b)
            return a.number().compareTo(b.number());
        if (field instanceof Day a && value instanceof Text b) {
            LocalDate date = parseDate(b.text());
            return date == null ? null : a.date().compareTo(date);
        }
        if (field instanceof Clock a && value instanceof Text b) {
            LocalTime time = parseTime(b.text());
            return time == null ? null : a.time().compareTo(time);
        }
        return null;
    }

    /** A text holding the value's text (folded), or a list holding an element equal to the value. */
    private static boolean contains(Value field, Value value) {
        if (field instanceof Text a && value instanceof Text b)
            return fold(a.text()).contains(fold(b.text()));
        if (field instanceof Items list) return list.items().stream().anyMatch(item -> equal(item, value));
        return false;
    }

    private static LocalDate parseDate(String text) {
        String date = strip(text);
        if (!DATE.matcher(date).matches()) return null;
        try {
            return LocalDate.parse(date, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException notADate) {
            return null;
        }
    }

    private static LocalTime parseTime(String text) {
        String time = strip(text);
        if (!ConfigFormatV1.CLOCK.matcher(time).matches()) return null;
        return LocalTime.of(Integer.parseInt(time.substring(0, 2)), Integer.parseInt(time.substring(3, 5)));
    }

    /** A text without its leading and trailing white space, its case folded (upper, then lower, so ß matches SS). */
    static String fold(String text) {
        return strip(text).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    /** A text without leading and trailing white space: every Unicode space and control white space. */
    static String strip(String text) {
        int start = 0;
        int end = text.length();
        while (start < end) {
            int cp = text.codePointAt(start);
            if (!isSpace(cp)) break;
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = text.codePointBefore(end);
            if (!isSpace(cp)) break;
            end -= Character.charCount(cp);
        }
        return text.substring(start, end);
    }

    private static boolean isSpace(int codePoint) {
        return Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint);
    }
}
