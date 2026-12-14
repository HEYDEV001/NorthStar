package com.northstar.ai.internal;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Writes {@code ai_tool_calls} (step 4.2, data-model.md section 10): one row per part of a turn's answer, inside the
 * caller's transaction and tenant. Native SQL with bind parameters (D7); {@code on conflict do nothing}, so checking an
 * attempt again records nothing new (P1). Names, stage keys, codes and IDs only: never an argument or a value.
 */
@Component
class ToolCallRows {

    private static final String INSERT = """
            insert into northstar.ai_tool_calls
              (tenant_id, lead_id, action_id, attempt, part_index, kind, name, stage, stage_entry_id, outcome, code,
               model, prompt_version)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (tenant_id, action_id, attempt, part_index) do nothing""";

    private static final Pattern CODE = Pattern.compile("[a-z0-9_]{1,64}");

    /** What a part is. */
    enum Kind {
        FIELD("field"),
        TOOL("tool"),
        ESCALATION("escalation");

        private final String code;

        Kind(String code) {
            this.code = code;
        }
    }

    /** What became of a part. */
    enum Outcome {
        ACCEPTED("accepted"),
        REFUSED("refused"),
        DISCARDED("discarded");

        private final String code;

        Outcome(String code) {
            this.code = code;
        }
    }

    /** One part: its kind and name, what became of it, and its code (null exactly when accepted). */
    record Part(Kind kind, String name, Outcome outcome, String code) {

        Part {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(outcome, "outcome");
            if ((outcome == Outcome.ACCEPTED) != (code == null)
                    || (code != null && !CODE.matcher(code).matches())) {
                throw new IllegalArgumentException("A part has a fixed code exactly when it is not accepted");
            }
        }
    }

    /** The turn the parts belong to. */
    record Turn(
            UUID tenantId,
            UUID leadId,
            UUID actionId,
            int attempt,
            String stage,
            UUID stageEntryId,
            String model,
            String promptVersion) {}

    private final JdbcClient jdbc;

    ToolCallRows(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Records the turn's parts in order, from index 0; parts already recorded for the attempt are left as they are. */
    void record(Turn turn, List<Part> parts) {
        for (int index = 0; index < parts.size(); index++) {
            Part part = parts.get(index);
            jdbc.sql(INSERT)
                    .param(turn.tenantId())
                    .param(turn.leadId())
                    .param(turn.actionId())
                    .param((short) turn.attempt())
                    .param((short) index)
                    .param(part.kind().code)
                    .param(part.name())
                    .param(turn.stage())
                    .param(turn.stageEntryId())
                    .param(part.outcome().code)
                    .param(part.code())
                    .param(turn.model())
                    .param(turn.promptVersion())
                    .update();
        }
    }
}
