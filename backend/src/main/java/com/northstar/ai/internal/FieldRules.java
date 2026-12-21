package com.northstar.ai.internal;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The lead fields the AI may write (step 4.2, workflow-spec.md section 11, decided 15 Dec 2026) and the shape of each
 * value, as {@link ArgumentSchema}s: {@code service} and {@code location} text of 1 to 500 characters, not blank;
 * {@code date} as {@code yyyy-MM-dd}, a real date; {@code time} as 24-hour {@code HH:mm}; {@code budget} in whole
 * paise, 0 or more with no upper limit; {@code requirements.<key>} (the key in stage-key form) text of 1 to 500
 * characters, not blank. Since step 4.5c a text has no letters but Latin ones (W5). Never {@code source}, {@code score}
 * or {@code band}, and no other field.
 */
final class FieldRules {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    // Something that is not white space, and no letter but Latin ones (or a sign Unicode counts as a letter of no
    // script, such as a micro sign), so a filter rule matches whatever language the client writes in (step 4.5c, W5).
    private static final String TEXT = """
            {"type": "string", "minLength": 1, "maxLength": 500,
             "pattern": "^(?=[\\\\s\\\\S]*\\\\S)[\\\\p{Script=Latin}\\\\p{Script=Common}\\\\P{L}]*$"}""";

    private static final Pattern REQUIREMENT = Pattern.compile("requirements\\.[a-z][a-z0-9_]{0,49}");

    private static final ArgumentSchema TEXT_VALUE = schema(TEXT);

    private static final Map<String, ArgumentSchema> FIELDS = Map.of(
            "service", TEXT_VALUE,
            "location", TEXT_VALUE,
            "date", schema("""
                    {"type": "string", "format": "date"}"""),
            "time", schema("""
                    {"type": "string", "format": "time"}"""),
            "budget", schema("""
                    {"type": "integer", "minimum": 0}"""));

    /** The fields every lead has, in the order the model is told of them (step 4.3b). */
    static final List<String> STANDARD = List.of("service", "date", "time", "location", "budget");

    private FieldRules() {}

    /** Whether the field is a {@code requirements.<key>}. */
    static boolean isRequirement(String field) {
        return REQUIREMENT.matcher(field).matches();
    }

    /** The schema of a field the AI may write, or empty for any other field. */
    static Optional<ArgumentSchema> rule(String field) {
        if (isRequirement(field)) return Optional.of(TEXT_VALUE);
        return Optional.ofNullable(FIELDS.get(field));
    }

    private static ArgumentSchema schema(String json) {
        return ArgumentSchema.of(JSON.readTree(json));
    }
}
