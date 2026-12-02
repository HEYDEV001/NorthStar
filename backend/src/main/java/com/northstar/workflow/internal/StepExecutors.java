package com.northstar.workflow.internal;

import com.northstar.workflow.StepExecutor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Every {@link StepExecutor} bean by step type (step 3.5a). Checked at startup: each runs a step type of
 * workflow-spec.md section 5, and no type has two. A type with none is not built yet, and its steps are skipped as
 * {@code not_built}.
 */
@Component
class StepExecutors {

    private final Map<String, StepExecutor> byType = new HashMap<>();

    StepExecutors(List<StepExecutor> executors) {
        for (StepExecutor executor : executors) {
            String type = executor.stepType();
            if (!ConfigFormatV1.STEPS.containsKey(type)) {
                throw new IllegalStateException("Step executor for " + type + ", which is not a step type");
            }
            if (byType.putIfAbsent(type, executor) != null) {
                throw new IllegalStateException("Two step executors for " + type);
            }
        }
    }

    Optional<StepExecutor> get(String stepType) {
        return Optional.ofNullable(byType.get(stepType));
    }
}
