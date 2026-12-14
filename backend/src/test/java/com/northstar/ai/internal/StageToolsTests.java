package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.ai.AiService;
import com.northstar.workflow.LeadStates;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The AI's tools by stage (step 4.2, workflow-spec.md section 11): section 11's table by stage key, failing closed, and
 * a tool offered only once its handler exists.
 */
class StageToolsTests {

    /** A handler standing in for a tool a later phase builds. */
    record Handler(String name, String schema) implements AiToolHandler {

        Handler(String name) {
            this(name, """
                    {"type": "object", "additionalProperties": false,
                     "properties": {"note": {"type": "string", "maxLength": 200}}}""");
        }

        @Override
        public String description() {
            return "A test tool";
        }

        @Override
        public JsonNode inputSchema() {
            return JsonMapper.builder().build().readTree(schema);
        }

        @Override
        public String refusal(LeadStates.LeadState lead, JsonNode arguments) {
            return null;
        }
    }

    private static Set<String> offered(StageTools tools, String stage) {
        return tools.offer(stage).orElseThrow().modelTools().stream()
                .map(AiService.Tool::name)
                .collect(Collectors.toSet());
    }

    @Test
    void sectionElevensStagesByKeyAndNoOthers() {
        StageTools none = new StageTools(List.of());
        for (String stage : List.of(
                "new",
                "qualifying",
                "scored",
                "quoted",
                "payment_pending",
                "booked",
                "scheduled",
                "in_progress",
                "balance_pending",
                "completed")) {
            assertThat(none.offer(stage)).as(stage).isPresent();
            assertThat(offered(none, stage))
                    .as("no tool is built yet, so none is offered in " + stage)
                    .isEmpty();
        }
        assertThat(none.offer("new").orElseThrow().fields()).isTrue();
        assertThat(none.offer("qualifying").orElseThrow().fields()).isTrue();
        for (String stage : List.of("scored", "quoted", "payment_pending", "booked", "completed")) {
            assertThat(none.offer(stage).orElseThrow().fields()).as(stage).isFalse();
        }
        for (String stage : List.of(
                "needs_human",
                "negotiating",
                "junk",
                "lost",
                "cancelled",
                "consultation",
                "qualifying_2",
                "new_lead")) {
            assertThat(none.offer(stage)).as(stage + " gets no turn at all").isEmpty();
        }
    }

    @Test
    void aBuiltToolIsOfferedOnlyInItsOwnStagesWithItsSchema() {
        Handler callback = new Handler("create_callback_task");
        Handler quote = new Handler("draft_quote");
        StageTools tools = new StageTools(List.of(callback, quote));

        assertThat(offered(tools, "scored")).containsExactly("draft_quote");
        for (String stage : List.of("booked", "scheduled", "in_progress", "balance_pending", "completed")) {
            assertThat(offered(tools, stage)).as(stage).containsExactly("create_callback_task");
        }
        for (String stage : List.of("new", "qualifying", "quoted", "payment_pending")) {
            assertThat(offered(tools, stage)).as(stage).isEmpty();
        }
        AiService.Tool sent = tools.offer("booked").orElseThrow().modelTools().getFirst();
        assertThat(sent.inputSchema()).isEqualTo(callback.inputSchema());
        assertThat(sent.description()).isEqualTo("A test tool");
    }

    @Test
    void aHandlerOutsideSectionElevenOrWithABadSchemaStopsTheApp() {
        for (String name : List.of("get_lead", "propose_stage_change", "update_allowed_fields", "mark_paid")) {
            assertThatThrownBy(() -> new StageTools(List.of(new Handler(name))))
                    .as(name)
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> new StageTools(List.of(new Handler("draft_quote"), new Handler("draft_quote"))))
                .as("two handlers for one tool")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new StageTools(List.of(new Handler("draft_quote", """
                        {"type": "string"}"""))))
                .as("arguments that are not an object")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new StageTools(List.of(new Handler("draft_quote", """
                        {"type": "object", "properties": {}}"""))))
                .as("an object that does not refuse unknown members")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theTableMatchesSectionEleven() {
        assertThat(StageTools.TOOLS_BY_STAGE)
                .containsAllEntriesOf(Map.of(
                        "scored", Set.of("check_availability", "draft_quote"),
                        "booked", Set.of("create_callback_task"),
                        "completed", Set.of("create_callback_task")));
        assertThat(StageTools.TOOLS_BY_STAGE.values().stream().flatMap(Set::stream))
                .as("no tool the spec dropped (step 4.2)")
                .doesNotContain("get_lead", "propose_stage_change", "escalate_to_human", "update_allowed_fields");
        assertThat(StageTools.FIELD_STAGES).containsExactlyInAnyOrder("new", "qualifying");
    }
}
