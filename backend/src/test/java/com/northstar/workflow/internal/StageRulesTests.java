package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The state machine's table (step 3.3, workflow-spec.md section 3) with no database: how a stored config is read, its
 * exits' conditions included (step 3.4b), and every move a member may make on the default shoot_production template's
 * revision 1 and on a fuller config, with a lead that has captured nothing unless a test says otherwise.
 */
class StageRulesTests {

    private static final List<String> REVISION_1_STAGES = List.of("new", "qualifying", "scored", "needs_human", "lost");

    /** A lead with no field captured: every condition but a negated one is false. */
    private static final Conditions.Facts NOTHING = field -> Conditions.Absent.MISSING;

    @Test
    void theTestConfigsAreConfigsFormatV1Accepts() {
        assertThat(ConfigValidator.validate(ConfigJson.stored(StageMoveConfigs.FULL), "shoot_production"))
                .isEmpty();
        assertThat(ConfigValidator.validate(ConfigJson.stored(StageMoveConfigs.revision1()), "shoot_production"))
                .isEmpty();
    }

    @Test
    void aVersionIsRunOnlyWithASchemaVersionTheEngineKnowsAndAShapeItCanRead() {
        assertThat(WorkflowGraph.parse(StageMoveConfigs.revision1()).graph()).isNotNull();
        Map<String, String> unsupported = new LinkedHashMap<>();
        // The 2.11 dev seed's version 1, from before step 3.1, has no schema_version.
        unsupported.put("{\"stages\": [{\"key\": \"new\", \"name\": \"New\"}]}", "schema_version_missing");
        unsupported.put("{\"schema_version\": 3, \"stages\": []}", "schema_version_unknown");
        unsupported.put("{\"schema_version\": \"1\", \"stages\": []}", "schema_version_unknown");
        unsupported.put("{\"schema_version\": 1.5, \"stages\": []}", "schema_version_unknown");
        unsupported.put("{\"schema_version\": 1}", "config_unreadable");
        unsupported.put("{\"schema_version\": 1, \"stages\": {}}", "config_unreadable");
        unsupported.put("{\"schema_version\": 1, \"stages\": [{\"name\": \"No key\"}]}", "config_unreadable");
        unsupported.put(
                "{\"schema_version\": 1, \"stages\": [{\"key\": \"new\"}, {\"key\": \"new\"}]}", "config_unreadable");
        unsupported.put(
                "{\"schema_version\": 1, \"stages\": [{\"key\": \"new\", \"exits\": [{\"to\": \"x\"}]}]}",
                "config_unreadable");
        unsupported.put(
                "{\"schema_version\": 1, \"stages\": [{\"key\": \"new\"}], \"filter_rules\": [{\"then\": \"junk\"}]}",
                "config_unreadable");
        unsupported.put("[1, 2]", "config_unreadable");
        unsupported.put("not json", "config_unreadable");
        unsupported.forEach((config, reason) -> {
            WorkflowGraph.Parsed parsed = WorkflowGraph.parse(config);
            assertThat(parsed.graph()).as(config).isNull();
            assertThat(parsed.unsupported()).as(config).isEqualTo(reason);
        });
    }

    @Test
    void theGraphReadsStagesExitsTheScoreStageAndJunkRules() {
        WorkflowGraph graph = WorkflowGraph.parse(StageMoveConfigs.FULL).graph();

        assertThat(graph.declares("payment_pending")).isTrue();
        assertThat(graph.declares("contacted")).isFalse();
        assertThat(graph.declares(null)).isFalse();
        assertThat(graph.exits("payment_pending"))
                .containsExactly(
                        new WorkflowGraph.Exit("booked", "payment.captured", null),
                        new WorkflowGraph.Exit("quoted", "payment.link_expired", null),
                        new WorkflowGraph.Exit("quoted", "staff.action", null));
        assertThat(graph.exits("qualifying"))
                .as("all_required_fields reads the stage step's required_fields")
                .containsExactly(new WorkflowGraph.Exit(
                        "scored",
                        "ai.fields_extracted",
                        new Condition.AllRequiredFields(List.of("service", "budget"))));
        assertThat(graph.exits("lost")).isEmpty();
        assertThat(graph.exits("contacted")).isEmpty();
        assertThat(graph.isScoreStage("scored")).isTrue();
        assertThat(graph.isScoreStage("qualifying")).isFalse();
        assertThat(graph.isJunkRule("min_budget")).isTrue();
        assertThat(graph.isJunkRule("zone")).isFalse();
        for (String closing : List.of("junk", "lost", "completed", "cancelled")) {
            assertThat(WorkflowGraph.isClosing(closing)).as(closing).isTrue();
        }
        assertThat(WorkflowGraph.isClosing("needs_human")).isFalse();
        assertThat(WorkflowGraph.isClosing("booked")).isFalse();
    }

    /** Every member move between the stages of revision 1, from each stage (Needs Human entered from Qualifying). */
    @Test
    void everyMemberMoveOnTheShootProductionTemplatesRevision1() {
        WorkflowGraph graph = WorkflowGraph.parse(StageMoveConfigs.revision1()).graph();
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("new>qualifying", "exit");
        expected.put("new>scored", "transition_not_allowed");
        expected.put("new>needs_human", "needs_human");
        expected.put("new>lost", "lost");
        expected.put("qualifying>new", "transition_not_allowed");
        // Its if is all_required_fields, and this lead has captured nothing (step 3.4b).
        expected.put("qualifying>scored", "exit_condition_not_met");
        expected.put("qualifying>needs_human", "needs_human");
        expected.put("qualifying>lost", "lost");
        expected.put("scored>new", "transition_not_allowed");
        expected.put("scored>qualifying", "transition_not_allowed");
        expected.put("scored>needs_human", "needs_human");
        expected.put("scored>lost", "lost");
        expected.put("needs_human>new", "transition_not_allowed");
        expected.put("needs_human>qualifying", "hand_back");
        expected.put("needs_human>scored", "transition_not_allowed");
        expected.put("needs_human>lost", "lost");
        expected.put("lost>new", "transition_not_allowed");
        expected.put("lost>qualifying", "transition_not_allowed");
        expected.put("lost>scored", "transition_not_allowed");
        expected.put("lost>needs_human", "transition_not_allowed");

        Map<String, String> actual = new LinkedHashMap<>();
        for (String from : REVISION_1_STAGES) {
            for (String to : REVISION_1_STAGES) {
                if (from.equals(to)) continue;
                String previous = from.equals("needs_human") ? "qualifying" : null;
                actual.put(from + ">" + to, outcome(StageRules.forMember(graph, from, previous, to, NOTHING)));
            }
        }
        assertThat(actual).containsExactlyEntriesOf(expected);
    }

    @Test
    void aHandBackGoesOnlyToTheStageNeedsHumanWasEnteredFrom() {
        WorkflowGraph graph = WorkflowGraph.parse(StageMoveConfigs.revision1()).graph();

        assertThat(outcome(StageRules.forMember(graph, "needs_human", "new", "new", NOTHING)))
                .isEqualTo("hand_back");
        assertThat(outcome(StageRules.forMember(graph, "needs_human", "new", "qualifying", NOTHING)))
                .isEqualTo("transition_not_allowed");
        assertThat(outcome(StageRules.forMember(graph, "needs_human", "scored", "scored", NOTHING)))
                .isEqualTo("hand_back");
    }

    @Test
    void onTheFullerConfigRestoresMoneyExitsAndClosingStagesFollowTheRules() {
        WorkflowGraph graph = WorkflowGraph.parse(StageMoveConfigs.FULL).graph();
        Map<String, String> expected = new LinkedHashMap<>();
        // Junk is restored to Qualifying (section 4), and follows its own exit; nothing else leaves it unforced.
        expected.put("junk>qualifying", "restore");
        expected.put("junk>new", "exit");
        expected.put("junk>scored", "transition_not_allowed");
        expected.put("junk>needs_human", "transition_not_allowed");
        expected.put("junk>lost", "transition_not_allowed");
        // Exits only a verified payment or refund event moves; a staff exit beside one is a member's to follow.
        expected.put("payment_pending>booked", "transition_engine_only");
        expected.put("payment_pending>quoted", "exit");
        expected.put("booked>cancelled", "transition_engine_only");
        expected.put("booked>completed", "exit");
        // Lost and Needs Human from any open stage; Cancelled only along an exit (until step 3.5).
        expected.put("booked>lost", "lost");
        expected.put("booked>needs_human", "needs_human");
        expected.put("quoted>cancelled", "transition_not_allowed");
        expected.put("quoted>negotiating", "exit");
        expected.put("negotiating>quoted", "exit");
        // Filter rules are the engine's: a member does not send a lead to Junk.
        expected.put("scored>junk", "transition_not_allowed");
        // Closing stages close for good, but by an admin's force.
        expected.put("completed>booked", "transition_not_allowed");
        expected.put("cancelled>booked", "transition_not_allowed");
        expected.put("lost>new", "transition_not_allowed");
        // A lead whose own stage the version does not declare moves only by force.
        expected.put("contacted>new", "transition_not_allowed");
        expected.put("contacted>lost", "transition_not_allowed");

        Map<String, String> actual = new LinkedHashMap<>();
        expected.keySet().forEach(move -> {
            String[] stages = move.split(">");
            actual.put(move, outcome(StageRules.forMember(graph, stages[0], null, stages[1], NOTHING)));
        });
        assertThat(actual).containsExactlyEntriesOf(expected);
    }

    // Exit conditions (step 3.4b)

    @Test
    void aMemberFollowsAConditionalExitOnlyWhenItsConditionIsTrue() {
        WorkflowGraph graph = WorkflowGraph.parse(StageMoveConfigs.revision1()).graph();
        Map<String, Conditions.Reading> captured = new LinkedHashMap<>();
        for (String field : List.of("service", "date", "time", "location")) {
            captured.put(field, new Conditions.Present(new Conditions.Text("x")));
        }
        Map<String, Conditions.Reading> withoutBudget = Map.copyOf(captured);
        Conditions.Facts allButBudget = field -> withoutBudget.getOrDefault(field, Conditions.Absent.MISSING);
        captured.put("budget", new Conditions.Present(new Conditions.Numeric(BigDecimal.ONE)));
        Conditions.Facts all = field -> captured.getOrDefault(field, Conditions.Absent.MISSING);
        Map<String, Conditions.Reading> unknownBudget = new LinkedHashMap<>(captured);
        unknownBudget.put("budget", Conditions.Absent.UNKNOWN);

        assertThat(outcome(StageRules.forMember(graph, "qualifying", null, "scored", all)))
                .isEqualTo("exit");
        assertThat(outcome(StageRules.forMember(graph, "qualifying", null, "scored", allButBudget)))
                .isEqualTo("exit_condition_not_met");
        assertThat(outcome(StageRules.forMember(
                        graph,
                        "qualifying",
                        null,
                        "scored",
                        field -> unknownBudget.getOrDefault(field, Conditions.Absent.MISSING))))
                .as("an unknown counts as not met for a member")
                .isEqualTo("exit_condition_not_met");
    }

    @Test
    void ofSeveralExitsToOneStageOneThatIsMetIsEnoughAndEngineOnlyExitsStayEngineOnly() {
        WorkflowGraph graph = WorkflowGraph.parse(CONDITIONAL).graph();
        List<String> read = new ArrayList<>();
        Conditions.Facts hot = field -> {
            read.add(field);
            return field.equals("band")
                    ? new Conditions.Present(new Conditions.Text("hot"))
                    : Conditions.Absent.MISSING;
        };

        assertThat(outcome(StageRules.forMember(graph, "scored", null, "quoted", hot)))
                .as("the second exit to Quoted is met")
                .isEqualTo("exit");
        assertThat(read).containsExactly("budget", "band", "requirements.car");
        assertThat(outcome(StageRules.forMember(graph, "scored", null, "quoted", NOTHING)))
                .isEqualTo("exit_condition_not_met");

        read.clear();
        assertThat(outcome(StageRules.forMember(graph, "quoted", null, "negotiating", hot)))
                .as("an exit with no if beside a conditional one: no facts are read")
                .isEqualTo("exit");
        assertThat(read).isEmpty();

        assertThat(outcome(StageRules.forMember(graph, "payment_pending", null, "booked", hot)))
                .as("a verified payment's exit is engine-only whatever its if")
                .isEqualTo("transition_engine_only");
        assertThat(read).isEmpty();
        assertThat(outcome(StageRules.forMember(graph, "scored", null, "lost", NOTHING)))
                .as("Lost is its own move, never an exit's")
                .isEqualTo("lost");
    }

    @Test
    void aStoredConditionIsReadAsFormatV1WritesItOrTheVersionIsUnreadable() {
        WorkflowGraph graph = WorkflowGraph.parse(CONDITIONAL).graph();
        assertThat(graph.exits("scored"))
                .extracting(WorkflowGraph.Exit::condition)
                .containsExactly(
                        new Condition.Compare(
                                Condition.Comparison.GTE, "budget", new Conditions.Numeric(new BigDecimal("5000000"))),
                        new Condition.All(List.of(
                                new Condition.In("band", List.of(new Conditions.Text("hot")), false),
                                new Condition.Not(new Condition.Exists("requirements.car")))),
                        null);

        List<String> unreadable = List.of(
                // within_zone: format v1 refuses it (step 4.6).
                "{\"within_zone\": [\"location\", \"service_zone\"]}",
                // all_required_fields outside a stage whose step has required_fields.
                "{\"all_required_fields\": true}",
                "{\"eq\": [\"colour\", \"red\"]}",
                "{\"eq\": [\"service\"]}",
                "{\"eq\": [\"service\", null]}",
                "{\"eq\": [\"service\", [\"a\"]]}",
                "{\"in\": [\"service\", []]}",
                "{\"all\": []}",
                "{\"eq\": [\"service\", \"a\"], \"neq\": [\"service\", \"b\"]}",
                "{\"matches\": [\"service\", \"a\"]}",
                "{\"not\": ".repeat(10) + "{\"exists\": [\"service\"]}" + "}".repeat(10),
                "\"service\"");
        for (String condition : unreadable) {
            String config = """
                    {"schema_version": 1, "stages": [
                      {"key": "new", "name": "New", "exits": [{"to": "lost", "on": "message.received", "if": %s}]},
                      {"key": "lost"}, {"key": "needs_human"}]}""".formatted(condition);
            WorkflowGraph.Parsed parsed = WorkflowGraph.parse(config);
            assertThat(parsed.unsupported()).as(condition).isEqualTo("config_unreadable");
        }
        String nineDeep = "{\"not\": ".repeat(9) + "{\"exists\": [\"service\"]}" + "}".repeat(9);
        assertThat(WorkflowGraph.parse("""
                        {"schema_version": 1, "stages": [
                          {"key": "new", "name": "New", "exits": [{"to": "lost", "on": "message.received", "if": %s}]},
                          {"key": "lost"}, {"key": "needs_human"}]}""".formatted(nineDeep)).graph())
                .as("ten levels, as format v1 allows")
                .isNotNull();
    }

    @Test
    void aFormatV2VersionIsReadByItsOwnRules() {
        WorkflowGraph graph = WorkflowGraph.parse(EngineFormatV2Tests.CONFIG).graph();

        assertThat(graph).isNotNull();
        assertThat(graph.isScoreStage("scored"))
                .as("a score step in the stage's list")
                .isTrue();
        assertThat(graph.isScoreStage("quoted")).isFalse();
        assertThat(graph.exits("qualifying"))
                .as("all_required_fields reads the required_fields of the stage's qualify step")
                .extracting(WorkflowGraph.Exit::condition)
                .containsExactly(new Condition.AllRequiredFields(List.of("service")));
        assertThat(graph.exits("quoted"))
                .extracting(WorkflowGraph.Exit::condition)
                .first()
                .isEqualTo(new Condition.Compare(
                        Condition.Comparison.EQ, "event.button", new Conditions.Text("request_changes")));
        assertThat(WorkflowGraph.parse(StageMoveConfigs.revision1()).graph().isScoreStage("scored"))
                .as("format v1: the stage's one step")
                .isTrue();

        String stage = """
                {"schema_version": %d, "stages": [{"key": "new", "name": "New", %s}, {"key": "lost"}, {"key": "needs_human"}]}""";
        Map<String, String> unreadable = new LinkedHashMap<>();
        unreadable.put("steps not a list", stage.formatted(2, "\"steps\": {\"type\": \"score\"}"));
        unreadable.put("a step with no type", stage.formatted(2, "\"steps\": [{\"params\": {}}]"));
        unreadable.put("a step that is not an object", stage.formatted(2, "\"steps\": [\"score\"]"));
        unreadable.put(
                "an event field of another event",
                stage.formatted(
                        2,
                        "\"exits\": [{\"to\": \"lost\", \"on\": \"staff.action\","
                                + " \"if\": {\"eq\": [\"event.button\", \"accept\"]}}]"));
        unreadable.put(
                "format v2's fields in format v1",
                stage.formatted(
                        1,
                        "\"exits\": [{\"to\": \"lost\", \"on\": \"staff.action\","
                                + " \"if\": {\"gt\": [\"amount_due\", 0]}}]"));
        unreadable.put(
                "an event field in format v1",
                stage.formatted(
                        1,
                        "\"exits\": [{\"to\": \"lost\", \"on\": \"button.clicked\","
                                + " \"if\": {\"eq\": [\"event.button\", \"accept\"]}}]"));
        unreadable.forEach((what, config) ->
                assertThat(WorkflowGraph.parse(config).unsupported()).as(what).isEqualTo("config_unreadable"));
        assertThat(WorkflowGraph.parse(stage.formatted(1, "\"steps\": [{\"type\": \"score\"}]"))
                        .graph()
                        .isScoreStage("new"))
                .as("format v1 reads only its one step: a steps list is not one (and not published, as v1 refuses it)")
                .isFalse();
    }

    /**
     * A config with conditional exits that format v1 accepts: two exits from Scored to Quoted, the second met by a hot
     * band, an exit with no if beside a conditional one, and a payment exit with a condition.
     */
    static final String CONDITIONAL = """
            {"schema_version": 1, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "scored", "on": "message.received"}]},
               {"key": "scored", "name": "Scored", "step": "score",
                "exits": [{"to": "quoted", "on": "staff.action", "if": {"gte": ["budget", 5000000]}},
                          {"to": "quoted", "on": "staff.action",
                           "if": {"all": [{"in": ["band", ["hot"]]}, {"not": {"exists": ["requirements.car"]}}]}},
                          {"to": "needs_human", "on": "ai.escalation"}]},
               {"key": "quoted", "name": "Quoted",
                "exits": [{"to": "negotiating", "on": "button.clicked", "if": {"eq": ["band", "warm"]}},
                          {"to": "negotiating", "on": "staff.action"},
                          {"to": "payment_pending", "on": "button.clicked"}]},
               {"key": "negotiating", "exits": [{"to": "quoted", "on": "staff.action"}]},
               {"key": "payment_pending", "name": "Payment pending",
                "exits": [{"to": "booked", "on": "payment.captured", "if": {"exists": ["budget"]}}]},
               {"key": "booked", "name": "Booked"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    @Test
    void theConditionalConfigIsOneFormatV1Accepts() {
        assertThat(ConfigValidator.validate(ConfigJson.stored(CONDITIONAL), "shoot_production"))
                .isEmpty();
    }

    private static String outcome(StageRules.Decision decision) {
        return switch (decision) {
            case StageRules.Allowed allowed -> allowed.kind().code();
            case StageRules.Refused refused -> refused.code();
        };
    }
}
