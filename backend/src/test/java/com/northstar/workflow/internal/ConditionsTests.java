package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.workflow.internal.Conditions.Truth;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * How conditions evaluate (step 3.4b, workflow-spec.md section 7), with no database: every operator on every kind of
 * field, texts ignoring case and leading and trailing white space, a missing field false for all but exists, orderings
 * only between numbers, dates and times, requirements by their JSON type, and the three-valued logic of all, any and
 * not. Each condition is read from JSON as a published config stores it.
 */
class ConditionsTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A lead with these readings; any other field is missing. */
    private static Conditions.Facts lead(Map<String, Conditions.Reading> readings) {
        return field -> readings.getOrDefault(field, Conditions.Absent.MISSING);
    }

    private static final Conditions.Facts LEAD = lead(Map.ofEntries(
            Map.entry("service", Conditions.text("  Wedding Shoot ")),
            Map.entry("location", Conditions.text("Straße 5, Pune")),
            Map.entry("band", Conditions.text("hot")),
            Map.entry("source", Conditions.text("chat_link")),
            Map.entry("budget", Conditions.number(2_500_000L)),
            Map.entry("score", Conditions.number(80)),
            Map.entry("date", Conditions.date(LocalDate.of(2026, 12, 14))),
            Map.entry("time", Conditions.time(LocalTime.of(14, 30))),
            Map.entry("is_repeat_customer", Conditions.bool(true)),
            Map.entry("opt_out", Conditions.bool(false)),
            Map.entry("requirements.car", Conditions.json(JSON.readTree("\"Mustang\""))),
            Map.entry("requirements.guests", Conditions.json(JSON.readTree("120"))),
            Map.entry("requirements.drone", Conditions.json(JSON.readTree("true"))),
            Map.entry("requirements.deliverables", Conditions.json(JSON.readTree("[\"Reel \", \"photos\", 3]"))),
            Map.entry("requirements.venue", Conditions.json(JSON.readTree("{\"name\": \"Taj\"}")))));

    private static Truth on(Conditions.Facts facts, String condition, List<String> requiredFields) {
        Condition read = Condition.read(JSON.readTree(condition), requiredFields, ConfigFormat.V1, null)
                .orElseThrow(() -> new AssertionError("format v1 accepts " + condition));
        return Conditions.evaluate(read, facts);
    }

    private static Truth on(Conditions.Facts facts, String condition) {
        return on(facts, condition, List.of());
    }

    /** Every condition and its expected value, so a failure names the condition. */
    private static void expect(Conditions.Facts facts, Map<String, Truth> expected) {
        Map<String, Truth> actual = new LinkedHashMap<>();
        expected.keySet().forEach(condition -> actual.put(condition, on(facts, condition)));
        assertThat(actual).containsExactlyEntriesOf(expected);
    }

    @Test
    void textsIgnoreCaseAndLeadingAndTrailingWhiteSpaceInEveryTextOperator() {
        Map<String, Truth> expected = new LinkedHashMap<>();
        expected.put("{\"eq\": [\"service\", \"wedding shoot\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"service\", \"\\u00a0WEDDING SHOOT\\t\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"service\", \"wedding  shoot\"]}", Truth.FALSE);
        expected.put("{\"eq\": [\"service\", \"wedding\"]}", Truth.FALSE);
        expected.put("{\"neq\": [\"service\", \"WEDDING SHOOT\"]}", Truth.FALSE);
        expected.put("{\"neq\": [\"service\", \"birthday\"]}", Truth.TRUE);
        expected.put("{\"in\": [\"service\", [\"birthday\", \" wedding shoot\"]]}", Truth.TRUE);
        expected.put("{\"in\": [\"band\", [\"HOT\", \"warm\"]]}", Truth.TRUE);
        expected.put("{\"not_in\": [\"band\", [\"Hot \"]]}", Truth.FALSE);
        expected.put("{\"not_in\": [\"band\", [\"cold\", \"junk\"]]}", Truth.TRUE);
        expected.put("{\"contains\": [\"service\", \" SHOOT \"]}", Truth.TRUE);
        expected.put("{\"contains\": [\"service\", \"ding sh\"]}", Truth.TRUE);
        expected.put("{\"contains\": [\"service\", \"reel\"]}", Truth.FALSE);
        // Case folds through upper case, so ß matches SS.
        expected.put("{\"contains\": [\"location\", \"STRASSE\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"source\", \"Chat_Link\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"requirements.car\", \"mustang \"]}", Truth.TRUE);
        expected(expected);
    }

    @Test
    void aMissingFieldIsFalseForEveryOperatorButExistsAndNotOfThatIsTrue() {
        Map<String, Truth> expected = new LinkedHashMap<>();
        for (String operator : List.of("eq", "neq", "gt", "gte", "lt", "lte", "contains")) {
            expected.put("{\"" + operator + "\": [\"requirements.colour\", \"red\"]}", Truth.FALSE);
        }
        expected.put("{\"in\": [\"requirements.colour\", [\"red\"]]}", Truth.FALSE);
        expected.put("{\"not_in\": [\"requirements.colour\", [\"red\"]]}", Truth.FALSE);
        expected.put("{\"exists\": [\"requirements.colour\"]}", Truth.FALSE);
        expected.put("{\"not\": {\"exists\": [\"requirements.colour\"]}}", Truth.TRUE);
        expected.put("{\"not\": {\"eq\": [\"requirements.colour\", \"red\"]}}", Truth.TRUE);
        expected.put("{\"exists\": [\"service\"]}", Truth.TRUE);
        expected.put("{\"exists\": [\"requirements.venue\"]}", Truth.TRUE);
        expected(expected);

        Conditions.Facts blank = lead(Map.of(
                "service", Conditions.text(" \t "),
                "location", Conditions.text(""),
                "requirements.car", Conditions.json(JSON.readTree("\"  \"")),
                "requirements.colour", Conditions.json(JSON.readTree("null"))));
        for (String field : List.of("service", "location", "requirements.car", "requirements.colour")) {
            assertThat(on(blank, "{\"exists\": [\"" + field + "\"]}"))
                    .as("%s: a blank text or null counts as missing", field)
                    .isEqualTo(Truth.FALSE);
            assertThat(on(blank, "{\"neq\": [\"" + field + "\", \"x\"]}"))
                    .as(field)
                    .isEqualTo(Truth.FALSE);
        }
    }

    @Test
    void numbersDatesAndTimesCompareByValueAndNothingElseIsOrdered() {
        Map<String, Truth> expected = new LinkedHashMap<>();
        expected.put("{\"eq\": [\"budget\", 2500000]}", Truth.TRUE);
        expected.put("{\"lt\": [\"budget\", 1500000]}", Truth.FALSE);
        expected.put("{\"gte\": [\"budget\", 2500000]}", Truth.TRUE);
        expected.put("{\"gt\": [\"budget\", 2500000]}", Truth.FALSE);
        expected.put("{\"lte\": [\"score\", 80]}", Truth.TRUE);
        expected.put("{\"lt\": [\"score\", 80]}", Truth.FALSE);
        expected.put("{\"in\": [\"score\", [70, 80]]}", Truth.TRUE);
        expected.put("{\"eq\": [\"requirements.guests\", 120.0]}", Truth.TRUE);
        expected.put("{\"gt\": [\"requirements.guests\", 99.5]}", Truth.TRUE);
        expected.put("{\"eq\": [\"date\", \"2026-12-14\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"date\", \" 2026-12-14 \"]}", Truth.TRUE);
        expected.put("{\"gt\": [\"date\", \"2026-12-01\"]}", Truth.TRUE);
        expected.put("{\"lt\": [\"date\", \"2026-12-01\"]}", Truth.FALSE);
        expected.put("{\"gte\": [\"date\", \"2026-12-14\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"date\", \"14/12/2026\"]}", Truth.FALSE);
        expected.put("{\"gt\": [\"date\", \"2026-02-30\"]}", Truth.FALSE);
        expected.put("{\"eq\": [\"time\", \"14:30\"]}", Truth.TRUE);
        expected.put("{\"lt\": [\"time\", \"09:00\"]}", Truth.FALSE);
        expected.put("{\"gte\": [\"time\", \"14:00\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"time\", \"2:30 pm\"]}", Truth.FALSE);
        // Texts are never ordered, nor are mixed pairs.
        expected.put("{\"gt\": [\"service\", \"a\"]}", Truth.FALSE);
        expected.put("{\"lt\": [\"service\", \"z\"]}", Truth.FALSE);
        expected.put("{\"gt\": [\"budget\", \"1\"]}", Truth.FALSE);
        expected.put("{\"gt\": [\"requirements.car\", 1]}", Truth.FALSE);
        expected.put("{\"gt\": [\"is_repeat_customer\", false]}", Truth.FALSE);
        expected.put("{\"gt\": [\"date\", 20261201]}", Truth.FALSE);
        expected(expected);

        Conditions.Facts withSeconds = lead(Map.of("time", Conditions.time(LocalTime.of(14, 30, 15))));
        assertThat(on(withSeconds, "{\"eq\": [\"time\", \"14:30\"]}"))
                .as("a time with seconds equals only itself")
                .isEqualTo(Truth.FALSE);
        assertThat(on(withSeconds, "{\"gt\": [\"time\", \"14:30\"]}")).isEqualTo(Truth.TRUE);
    }

    @Test
    void valuesOfAnotherKindAreNeverEqualSoNeqAndNotInAreTrueForAPresentField() {
        Map<String, Truth> expected = new LinkedHashMap<>();
        expected.put("{\"eq\": [\"service\", 5]}", Truth.FALSE);
        expected.put("{\"neq\": [\"service\", 5]}", Truth.TRUE);
        expected.put("{\"eq\": [\"requirements.guests\", \"120\"]}", Truth.FALSE);
        expected.put("{\"eq\": [\"requirements.drone\", \"true\"]}", Truth.FALSE);
        expected.put("{\"eq\": [\"requirements.drone\", true]}", Truth.TRUE);
        expected.put("{\"not_in\": [\"requirements.guests\", [\"120\"]]}", Truth.TRUE);
        expected.put("{\"eq\": [\"requirements.venue\", \"Taj\"]}", Truth.FALSE);
        expected.put("{\"neq\": [\"requirements.venue\", \"Taj\"]}", Truth.TRUE);
        expected.put("{\"eq\": [\"requirements.deliverables\", \"photos\"]}", Truth.FALSE);
        expected.put("{\"eq\": [\"is_repeat_customer\", true]}", Truth.TRUE);
        expected.put("{\"neq\": [\"opt_out\", true]}", Truth.TRUE);
        expected.put("{\"in\": [\"opt_out\", [true]]}", Truth.FALSE);
        expected(expected);
    }

    @Test
    void containsIsASubstringOfATextAndAnElementOfAList() {
        Map<String, Truth> expected = new LinkedHashMap<>();
        expected.put("{\"contains\": [\"requirements.deliverables\", \"reel\"]}", Truth.TRUE);
        expected.put("{\"contains\": [\"requirements.deliverables\", \"PHOTOS\"]}", Truth.TRUE);
        expected.put("{\"contains\": [\"requirements.deliverables\", 3]}", Truth.TRUE);
        expected.put("{\"contains\": [\"requirements.deliverables\", \"pho\"]}", Truth.FALSE);
        expected.put("{\"contains\": [\"requirements.deliverables\", \"3\"]}", Truth.FALSE);
        expected.put("{\"contains\": [\"budget\", 25]}", Truth.FALSE);
        expected.put("{\"contains\": [\"requirements.guests\", 1]}", Truth.FALSE);
        expected.put("{\"contains\": [\"requirements.car\", \"STANG\"]}", Truth.TRUE);
        expected.put("{\"contains\": [\"requirements.venue\", \"Taj\"]}", Truth.FALSE);
        expected(expected);
    }

    @Test
    void allRequiredFieldsIsTrueOnceEveryRequiredFieldHasAValue() {
        List<String> required = List.of("service", "date", "time", "location", "budget");
        assertThat(on(LEAD, "{\"all_required_fields\": true}", required)).isEqualTo(Truth.TRUE);

        Map<String, Conditions.Reading> noBudget = new HashMap<>();
        for (String field : List.of("service", "date", "time", "location")) {
            noBudget.put(field, new Conditions.Present(new Conditions.Text("x")));
        }
        assertThat(on(lead(noBudget), "{\"all_required_fields\": true}", required))
                .isEqualTo(Truth.FALSE);
        noBudget.put("service", Conditions.text("   "));
        noBudget.put("budget", Conditions.number(0L));
        assertThat(on(lead(noBudget), "{\"all_required_fields\": true}", required))
                .as("a blank text is not captured; a zero budget is")
                .isEqualTo(Truth.FALSE);
        noBudget.put("service", Conditions.text("Reel"));
        assertThat(on(lead(noBudget), "{\"all_required_fields\": true}", required))
                .isEqualTo(Truth.TRUE);
        noBudget.put("budget", Conditions.Absent.UNKNOWN);
        assertThat(on(lead(noBudget), "{\"all_required_fields\": true}", required))
                .isEqualTo(Truth.UNKNOWN);
        noBudget.put("date", Conditions.Absent.MISSING);
        assertThat(on(lead(noBudget), "{\"all_required_fields\": true}", required))
                .as("a missing field makes it false, whatever else is unknown")
                .isEqualTo(Truth.FALSE);
    }

    /** Kleene's logic: an unknown never turns into a true, and a false or true part still decides all or any. */
    @Test
    void allAnyAndNotFollowThreeValuedLogic() {
        Conditions.Facts facts = lead(Map.of("score", Conditions.Absent.UNKNOWN, "band", Conditions.text("hot")));
        String unknown = "{\"gt\": [\"score\", 50]}";
        String yes = "{\"eq\": [\"band\", \"hot\"]}";
        String no = "{\"eq\": [\"band\", \"cold\"]}";

        Map<String, Truth> expected = new LinkedHashMap<>();
        expected.put(unknown, Truth.UNKNOWN);
        expected.put("{\"exists\": [\"score\"]}", Truth.UNKNOWN);
        expected.put("{\"in\": [\"score\", [1]]}", Truth.UNKNOWN);
        expected.put("{\"not\": " + unknown + "}", Truth.UNKNOWN);
        expected.put("{\"not\": {\"not\": " + unknown + "}}", Truth.UNKNOWN);
        expected.put("{\"not\": " + yes + "}", Truth.FALSE);
        expected.put("{\"not\": " + no + "}", Truth.TRUE);
        expected.put("{\"all\": [" + yes + ", " + yes + "]}", Truth.TRUE);
        expected.put("{\"all\": [" + yes + ", " + unknown + "]}", Truth.UNKNOWN);
        expected.put("{\"all\": [" + unknown + ", " + no + "]}", Truth.FALSE);
        expected.put("{\"all\": [" + no + ", " + unknown + "]}", Truth.FALSE);
        expected.put("{\"any\": [" + no + ", " + no + "]}", Truth.FALSE);
        expected.put("{\"any\": [" + no + ", " + unknown + "]}", Truth.UNKNOWN);
        expected.put("{\"any\": [" + unknown + ", " + yes + "]}", Truth.TRUE);
        expected.put("{\"any\": [" + yes + ", " + unknown + "]}", Truth.TRUE);
        expected.put("{\"not\": {\"any\": [" + no + ", " + unknown + "]}}", Truth.UNKNOWN);
        expected.put("{\"not\": {\"all\": [" + no + ", " + unknown + "]}}", Truth.TRUE);
        expect(facts, expected);
    }

    @Test
    void aPartIsReadOnlyWhenItIsEvaluated() {
        List<String> read = new ArrayList<>();
        Conditions.Facts counting = field -> {
            read.add(field);
            return LEAD.read(field);
        };

        assertThat(on(counting, "{\"any\": [{\"eq\": [\"band\", \"hot\"]}, {\"eq\": [\"is_repeat_customer\", true]}]}"))
                .isEqualTo(Truth.TRUE);
        assertThat(on(counting, "{\"all\": [{\"eq\": [\"band\", \"cold\"]}, {\"eq\": [\"opt_out\", false]}]}"))
                .isEqualTo(Truth.FALSE);
        assertThat(read)
                .as("the contact's facts are not read once band decides")
                .containsExactly("band", "band");
    }

    private void expected(Map<String, Truth> expected) {
        expect(LEAD, expected);
    }
}
