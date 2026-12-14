package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The AI's tools by stage (step 4.2, workflow-spec.md section 11, decided 15 Dec 2026): section 11's table by stage
 * key, failing closed. A stage it does not name ({@code needs_human}, {@code negotiating}, {@code junk}, {@code lost},
 * {@code cancelled}, or any key a business writes) gets no turn at all. Extracted fields ({@code update_allowed_fields})
 * only in {@code new} and {@code qualifying}; a tool call only of a tool section 11 names for the stage and whose
 * {@link AiToolHandler} exists. Nothing from a conversation reaches this class: what is offered depends on the stage
 * alone (W7).
 */
@Component
class StageTools {

    /** Section 11's tool calls by stage key; a stage the AI acts in with none maps to an empty set. */
    static final Map<String, Set<String>> TOOLS_BY_STAGE = Map.ofEntries(
            Map.entry("new", Set.of()),
            Map.entry("qualifying", Set.of()),
            Map.entry("scored", Set.of("check_availability", "draft_quote")),
            Map.entry("quoted", Set.of()),
            Map.entry("payment_pending", Set.of()),
            Map.entry("booked", Set.of("create_callback_task")),
            Map.entry("scheduled", Set.of("create_callback_task")),
            Map.entry("in_progress", Set.of("create_callback_task")),
            Map.entry("balance_pending", Set.of("create_callback_task")),
            Map.entry("completed", Set.of("create_callback_task")));

    /** The stages the AI may extract fields in: New / Qualifying's {@code update_allowed_fields}. */
    static final Set<String> FIELD_STAGES = Set.of("new", "qualifying");

    /** A tool as offered: its handler and its schema, read once. */
    record Registered(AiToolHandler handler, ArgumentSchema schema, AiService.Tool tool) {}

    /** What a stage offers: its tools by name and whether fields may be extracted. */
    record StageOffer(Map<String, Registered> tools, boolean fields) {

        StageOffer {
            tools = Map.copyOf(tools);
        }

        /** The tools as the model is sent them, by name. */
        List<AiService.Tool> modelTools() {
            return tools.values().stream()
                    .map(Registered::tool)
                    .sorted(Comparator.comparing(AiService.Tool::name))
                    .toList();
        }
    }

    private final Map<String, Registered> handlers;

    /** Every handler in the context: none until Phases 5 and 6 build the tools' effects. */
    @Autowired
    StageTools(ObjectProvider<AiToolHandler> handlers) {
        this(handlers.orderedStream().toList());
    }

    StageTools(List<AiToolHandler> handlers) {
        Map<String, Registered> byName = new HashMap<>();
        for (AiToolHandler handler : handlers) {
            String name = handler.name();
            if (TOOLS_BY_STAGE.values().stream().noneMatch(tools -> tools.contains(name))) {
                throw new IllegalStateException("No stage offers the tool " + name + " (workflow-spec.md section 11)");
            }
            ArgumentSchema schema = ArgumentSchema.of(handler.inputSchema());
            if (!schema.isObject()) throw new IllegalStateException("A tool's arguments are an object: " + name);
            AiService.Tool tool = new AiService.Tool(name, handler.description(), schema.document());
            if (byName.put(name, new Registered(handler, schema, tool)) != null) {
                throw new IllegalStateException("Two handlers for the tool " + name);
            }
        }
        this.handlers = Map.copyOf(byName);
    }

    /** What the stage offers, or empty for a stage the AI does not act in. */
    Optional<StageOffer> offer(String stage) {
        Set<String> names = TOOLS_BY_STAGE.get(stage);
        if (names == null) return Optional.empty();
        List<Registered> offered = new ArrayList<>();
        for (String name : names) {
            Registered registered = handlers.get(name);
            if (registered != null) offered.add(registered);
        }
        Map<String, Registered> tools = new HashMap<>();
        offered.forEach(registered -> tools.put(registered.tool().name(), registered));
        return Optional.of(new StageOffer(tools, FIELD_STAGES.contains(stage)));
    }
}
