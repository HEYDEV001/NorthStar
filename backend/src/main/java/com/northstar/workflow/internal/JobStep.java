package com.northstar.workflow.internal;

import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import java.time.Duration;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code job} step (step 3.9c, workflow-spec.md section 5; W30): opens its {@code tasks} (format v2) on the lead,
 * in their list order, each with the business's own title and, with {@code due_after_hours}, a due time that many
 * hours after the step starts, escalated {@code overdue_after_hours} after it ({@link TaskOverdue#DEFAULT} when absent).
 * It creates no action, so it finishes at once. A step with no tasks (every format v1 one) opens none. Northstar writes
 * no task of its own words.
 */
@Component
class JobStep implements StepExecutor {

    static final String TYPE = "job";
    static final String OVERDUE_AFTER_HOURS = "overdue_after_hours";

    private final JsonMapper json;

    JobStep(JsonMapper json) {
        this.json = json;
    }

    @Override
    public String stepType() {
        return TYPE;
    }

    @Override
    public void start(StepRun run) {
        JsonNode params = json.readTree(run.paramsJson());
        JsonNode tasks = params.get(ConfigFormatV2.TASKS);
        if (tasks == null) return;
        if (!tasks.isArray()) throw new IllegalStateException("A published job step's tasks are not a list");
        Duration overdueAfter = overdueAfter(params.get(OVERDUE_AFTER_HOURS));
        for (int n = 0; n < tasks.size(); n++) {
            WorkflowGraph.TaskDefinition task = WorkflowGraph.TaskDefinition.read(tasks.get(n));
            if (task == null) throw new IllegalStateException("A published job step's task cannot be read");
            run.actions()
                    .openTask(
                            n,
                            task.title(),
                            task.dueAfterHours() == null ? null : Duration.ofHours(task.dueAfterHours()),
                            overdueAfter);
        }
    }

    /** The step's overdue_after_hours, which publishing checked is a whole number of at least 1; the default if absent. */
    private static Duration overdueAfter(JsonNode hours) {
        if (hours == null) return TaskOverdue.DEFAULT;
        if (!hours.isIntegralNumber() || !hours.canConvertToInt() || hours.intValue() < 1) {
            throw new IllegalStateException(
                    "A published job step's overdue_after_hours is not a whole number of hours");
        }
        return Duration.ofHours(hours.intValue());
    }
}
