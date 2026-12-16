package com.northstar.ai.internal;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * A strict subset of JSON Schema (step 4.2, workflow-spec.md section 11): the one document a tool's arguments (or an
 * extracted field's value) are sent to the model as and checked against, so the two cannot disagree. Reading a schema
 * refuses any keyword this class does not check, so nothing in a schema is silently ignored, and every object schema
 * must say {@code "additionalProperties": false}: a member the schema does not name is refused.
 *
 * <p>Keywords: {@code type} ({@code object}, {@code string}, {@code integer} or {@code boolean}) and
 * {@code description} everywhere; {@code properties}, {@code required} and {@code additionalProperties} on objects;
 * {@code minLength}, {@code maxLength} (Unicode code points), {@code pattern} (found anywhere in the text, as JSON
 * Schema's), {@code enum} and {@code format} ({@code date}: {@code yyyy-MM-dd}, a real date; {@code time}: 24-hour
 * {@code HH:mm}) on strings; {@code minimum} and {@code maximum} on integers. An integer is a JSON integer that fits in
 * a {@code long} (a fraction such as {@code 1.0} is not one). A string holding U+0000, which Postgres cannot store, never
 * matches, whatever the schema says (step 4.4b). Values are never logged or put in an exception.
 */
final class ArgumentSchema {

    private static final Set<String> ANY = Set.of("type", "description");
    private static final Set<String> OBJECT = Set.of("properties", "required", "additionalProperties");
    private static final Set<String> STRING = Set.of("minLength", "maxLength", "pattern", "enum", "format");
    private static final Set<String> INTEGER = Set.of("minimum", "maximum");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern TIME = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");

    private final JsonNode document;
    private final Node root;

    private ArgumentSchema(JsonNode document, Node root) {
        this.document = document;
        this.root = root;
    }

    /**
     * Reads a schema.
     *
     * @throws IllegalArgumentException if it uses a keyword or a value this subset does not have
     */
    static ArgumentSchema of(JsonNode document) {
        Objects.requireNonNull(document, "document");
        return new ArgumentSchema(document.deepCopy(), read(document, "$"));
    }

    /** The schema as written, for the model. A copy. */
    JsonNode document() {
        return document.deepCopy();
    }

    /** Whether the root is an object schema, as a tool's arguments must be. */
    boolean isObject() {
        return root instanceof ObjectNode;
    }

    /** Whether the value matches the schema. */
    boolean accepts(JsonNode value) {
        return value != null && root.accepts(value);
    }

    /** Whether the text holds U+0000, which Postgres stores in neither text nor jsonb (step 4.4b). */
    static boolean hasNull(String text) {
        return text.indexOf('\u0000') >= 0;
    }

    private sealed interface Node {
        boolean accepts(JsonNode value);
    }

    private record ObjectNode(Map<String, Node> properties, Set<String> required) implements Node {
        @Override
        public boolean accepts(JsonNode value) {
            if (!value.isObject()) return false;
            for (String name : required) {
                if (!value.has(name)) return false;
            }
            for (Map.Entry<String, JsonNode> member : value.properties()) {
                Node schema = properties.get(member.getKey());
                if (schema == null || !schema.accepts(member.getValue())) return false;
            }
            return true;
        }
    }

    private record StringNode(Integer minLength, Integer maxLength, Pattern pattern, Set<String> allowed, String format)
            implements Node {
        @Override
        public boolean accepts(JsonNode value) {
            if (!value.isString()) return false;
            String text = value.stringValue();
            if (hasNull(text)) return false;
            int length = text.codePointCount(0, text.length());
            if (minLength != null && length < minLength) return false;
            if (maxLength != null && length > maxLength) return false;
            if (pattern != null && !pattern.matcher(text).find()) return false;
            if (allowed != null && !allowed.contains(text)) return false;
            if ("date".equals(format)) return isDate(text);
            if ("time".equals(format)) return TIME.matcher(text).matches();
            return true;
        }
    }

    private record IntegerNode(Long minimum, Long maximum) implements Node {
        @Override
        public boolean accepts(JsonNode value) {
            if (!value.isIntegralNumber() || !value.canConvertToLong()) return false;
            long number = value.longValue();
            return (minimum == null || number >= minimum) && (maximum == null || number <= maximum);
        }
    }

    private record BooleanNode() implements Node {
        @Override
        public boolean accepts(JsonNode value) {
            return value.isBoolean();
        }
    }

    private static boolean isDate(String text) {
        if (!DATE.matcher(text).matches()) return false;
        try {
            LocalDate.parse(text);
            return true;
        } catch (DateTimeException e) {
            return false;
        }
    }

    private static Node read(JsonNode schema, String path) {
        if (schema == null || !schema.isObject()) throw invalid(path, "is not a schema object");
        JsonNode type = schema.get("type");
        if (type == null || !type.isString()) throw invalid(path, "has no type");
        JsonNode description = schema.get("description");
        if (description != null && !description.isString()) throw invalid(path, "has a description that is not text");
        return switch (type.stringValue()) {
            case "object" -> object(schema, path);
            case "string" -> string(schema, path);
            case "integer" -> integer(schema, path);
            case "boolean" -> {
                onlyKeywords(schema, Set.of(), path);
                yield new BooleanNode();
            }
            default -> throw invalid(path, "has a type this subset does not check");
        };
    }

    private static Node object(JsonNode schema, String path) {
        onlyKeywords(schema, OBJECT, path);
        JsonNode additional = schema.get("additionalProperties");
        if (additional == null || !additional.isBoolean() || additional.booleanValue()) {
            throw invalid(path, "must say additionalProperties false");
        }
        Map<String, Node> properties = new LinkedHashMap<>();
        JsonNode declared = schema.get("properties");
        if (declared != null) {
            if (!declared.isObject()) throw invalid(path, "has properties that are not an object");
            for (Map.Entry<String, JsonNode> property : declared.properties()) {
                properties.put(property.getKey(), read(property.getValue(), path + "." + property.getKey()));
            }
        }
        Set<String> required = new LinkedHashSet<>();
        JsonNode names = schema.get("required");
        if (names != null) {
            if (!names.isArray()) throw invalid(path, "has required that is not a list");
            for (JsonNode name : names) {
                if (!name.isString()
                        || !properties.containsKey(name.stringValue())
                        || !required.add(name.stringValue())) {
                    throw invalid(path, "requires a property it does not declare, or one twice");
                }
            }
        }
        return new ObjectNode(Map.copyOf(properties), Set.copyOf(required));
    }

    private static Node string(JsonNode schema, String path) {
        onlyKeywords(schema, STRING, path);
        Integer minLength = count(schema, "minLength", path);
        Integer maxLength = count(schema, "maxLength", path);
        if (minLength != null && maxLength != null && minLength > maxLength) {
            throw invalid(path, "has minLength above maxLength");
        }
        Pattern pattern = null;
        JsonNode written = schema.get("pattern");
        if (written != null) {
            if (!written.isString()) throw invalid(path, "has a pattern that is not text");
            pattern = Pattern.compile(written.stringValue());
        }
        Set<String> allowed = null;
        JsonNode values = schema.get("enum");
        if (values != null) {
            if (!values.isArray() || values.isEmpty()) throw invalid(path, "has an enum that is not a list of texts");
            List<String> texts = new ArrayList<>();
            for (JsonNode value : values) {
                if (!value.isString()) throw invalid(path, "has an enum that is not a list of texts");
                texts.add(value.stringValue());
            }
            allowed = Set.copyOf(texts);
        }
        String format = null;
        JsonNode named = schema.get("format");
        if (named != null) {
            if (!named.isString() || !Set.of("date", "time").contains(named.stringValue())) {
                throw invalid(path, "has a format this subset does not check");
            }
            format = named.stringValue();
        }
        return new StringNode(minLength, maxLength, pattern, allowed, format);
    }

    private static Node integer(JsonNode schema, String path) {
        onlyKeywords(schema, INTEGER, path);
        Long minimum = bound(schema, "minimum", path);
        Long maximum = bound(schema, "maximum", path);
        if (minimum != null && maximum != null && minimum > maximum) throw invalid(path, "has minimum above maximum");
        return new IntegerNode(minimum, maximum);
    }

    private static void onlyKeywords(JsonNode schema, Set<String> allowed, String path) {
        for (Map.Entry<String, JsonNode> keyword : schema.properties()) {
            if (!ANY.contains(keyword.getKey()) && !allowed.contains(keyword.getKey())) {
                throw invalid(path, "uses a keyword this subset does not check: " + keyword.getKey());
            }
        }
    }

    private static Integer count(JsonNode schema, String keyword, String path) {
        JsonNode value = schema.get(keyword);
        if (value == null) return null;
        if (!value.isInt() || value.intValue() < 0) throw invalid(path, "has a " + keyword + " that is not a count");
        return value.intValue();
    }

    private static Long bound(JsonNode schema, String keyword, String path) {
        JsonNode value = schema.get(keyword);
        if (value == null) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalid(path, "has a " + keyword + " that is not an integer");
        }
        return value.longValue();
    }

    private static IllegalArgumentException invalid(String path, String problem) {
        return new IllegalArgumentException("Schema " + path + " " + problem);
    }
}
