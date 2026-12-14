package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The strict JSON Schema subset a tool's arguments and an extracted field's value are checked against (step 4.2,
 * workflow-spec.md section 11): every keyword it reads is checked, an unknown one is refused when the schema is read,
 * and an object names every member it allows.
 */
class ArgumentSchemaTests {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    private static ArgumentSchema schema(String text) {
        return ArgumentSchema.of(json(text));
    }

    private static final String SLOT = """
            {"type": "object", "additionalProperties": false, "description": "A slot",
             "properties": {"date": {"type": "string", "format": "date"},
                            "time": {"type": "string", "format": "time"},
                            "hours": {"type": "integer", "minimum": 1, "maximum": 12},
                            "kind": {"type": "string", "enum": ["shoot", "edit"]},
                            "flexible": {"type": "boolean"}},
             "required": ["date", "kind"]}""";

    @Test
    void anObjectTakesOnlyTheMembersItNamesWithTheirTypes() {
        ArgumentSchema slot = schema(SLOT);
        assertThat(slot.isObject()).isTrue();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31", "kind": "shoot", "time": "23:59", "hours": 12, "flexible": true}"""))).isTrue();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31", "kind": "shoot", "tenant_id": "x"}""")))
                .as("a member the schema does not name")
                .isFalse();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31"}"""))).as("a required member missing").isFalse();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31", "kind": "drone"}"""))).as("not in the enum").isFalse();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31", "kind": "shoot", "hours": "3"}"""))).as("text for an integer").isFalse();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31", "kind": "shoot", "hours": 13}"""))).as("above the maximum").isFalse();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31", "kind": "shoot", "flexible": "yes"}"""))).as("text for a boolean").isFalse();
        assertThat(slot.accepts(json("""
                {"date": "2027-01-31", "kind": "shoot", "kind2": null}"""))).isFalse();
        assertThat(slot.accepts(json("[]"))).as("not an object").isFalse();
        assertThat(slot.accepts(null)).isFalse();
    }

    @Test
    void datesAndTimesAreRealAndExact() {
        ArgumentSchema date = schema("""
                {"type": "string", "format": "date"}""");
        assertThat(date.accepts(json("\"2028-02-29\""))).isTrue();
        for (String bad : new String[] {"2027-02-29", "2027-13-01", "27-01-01", "2027-1-1", "+2027-01-01", "today"}) {
            assertThat(date.accepts(json("\"" + bad + "\""))).as(bad).isFalse();
        }
        ArgumentSchema time = schema("""
                {"type": "string", "format": "time"}""");
        assertThat(time.accepts(json("\"00:00\""))).isTrue();
        for (String bad : new String[] {"24:00", "9:30", "09:60", "09:30:00", "9pm"}) {
            assertThat(time.accepts(json("\"" + bad + "\""))).as(bad).isFalse();
        }
    }

    @Test
    void integersAreWholeAndFitALong() {
        ArgumentSchema budget = schema("""
                {"type": "integer", "minimum": 0}""");
        assertThat(budget.accepts(json("0"))).isTrue();
        assertThat(budget.accepts(json("9223372036854775807")))
                .as("the largest long")
                .isTrue();
        assertThat(budget.accepts(json("9223372036854775808")))
                .as("beyond a long")
                .isFalse();
        assertThat(budget.accepts(json("-1"))).isFalse();
        assertThat(budget.accepts(json("1.0")))
                .as("a fraction, even a whole one")
                .isFalse();
        assertThat(budget.accepts(json("1e3"))).isFalse();
        assertThat(budget.accepts(json("\"100\""))).isFalse();
    }

    @Test
    void textLengthsCountCodePointsAndPatternsAreFound() {
        ArgumentSchema text = schema("""
                {"type": "string", "minLength": 1, "maxLength": 3, "pattern": "\\\\S"}""");
        assertThat(text.accepts(json("\"📸📸📸\""))).as("three emoji").isTrue();
        assertThat(text.accepts(json("\"abcd\""))).isFalse();
        assertThat(text.accepts(json("\"\""))).isFalse();
        assertThat(text.accepts(json("\"   \""))).as("blank").isFalse();
        assertThat(text.accepts(json("\" a \""))).as("found anywhere").isTrue();
    }

    @Test
    void aSchemaUsingAnythingThisSubsetDoesNotCheckIsRefused() {
        for (String refused :
                new String[] {"""
            {"type": "object", "properties": {}}""", """
            {"type": "object", "additionalProperties": true}""", """
            {"type": "object", "additionalProperties": false, "required": ["missing"]}""", """
            {"type": "object", "additionalProperties": false, "properties": {"a": {"type": "string"}},
             "required": ["a", "a"]}""", """
            {"type": "string", "format": "email"}""", """
            {"type": "string", "minLength": 3, "maxLength": 2}""", """
            {"type": "string", "enum": []}""", """
            {"type": "string", "enum": [1]}""", """
            {"type": "number"}""", """
            {"type": "array", "items": {"type": "string"}}""", """
            {"type": "integer", "minimum": 0.5}""", """
            {"type": "integer", "exclusiveMinimum": 0}""", """
            {"type": "string", "oneOf": []}""", """
            {"properties": {}}""", """
            {"type": "object", "additionalProperties": false, "properties": {"a": {"type": "string", "x": 1}}}""", "[]"}) {
            assertThatThrownBy(() -> schema(refused)).as(refused).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void theDocumentIsSentAsWrittenAndCannotBeChangedThroughIt() {
        ArgumentSchema slot = schema(SLOT);
        JsonNode sent = slot.document();
        assertThat(sent).isEqualTo(json(SLOT));
        ((tools.jackson.databind.node.ObjectNode) sent).put("additionalProperties", true);
        assertThat(slot.document()).isEqualTo(json(SLOT));
        assertThat(schema("""
                        {"type": "string"}""").isObject()).isFalse();
    }
}
