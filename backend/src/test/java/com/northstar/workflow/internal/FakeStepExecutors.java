package com.northstar.workflow.internal;

import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Test-only step executors (step 3.5a) for the runner's tests, imported by the classes that use them (so the other test
 * contexts keep every step type unbuilt): score creates nothing of its own, schedule an internal action
 * ({@value FakeActionHandlers#TYPE}, {@code hold_slot}), quote one to the lead's contact
 * ({@value FakeActionHandlers#CONTACT_TYPE}, {@code send_quote}), and close sends the step's own message
 * ({@code send_thank_you}, step 3.5b), a real WhatsApp send queued through the ClientMessages port. Every run is
 * recorded, and a test may change what a type creates.
 */
@TestConfiguration(proxyBeanMethods = false)
class FakeStepExecutors {

    /** What one of the step's actions is: its name, its action type, and whether it messages the contact. */
    record Planned(String name, String type, boolean toContact) {}

    /** The runs the fakes saw, and what each type creates. */
    static final class FakeSteps {

        private final List<StepRun> runs = new CopyOnWriteArrayList<>();
        private final Map<String, List<Planned>> plans = new ConcurrentHashMap<>(Map.of(
                "score",
                List.of(),
                "schedule",
                List.of(new Planned("hold_slot", FakeActionHandlers.TYPE, false)),
                "quote",
                List.of(new Planned("send_quote", FakeActionHandlers.CONTACT_TYPE, true))));

        List<StepRun> runs() {
            return List.copyOf(runs);
        }

        void plan(String stepType, List<Planned> actions) {
            plans.put(stepType, List.copyOf(actions));
        }

        private void start(String stepType, StepRun run) {
            runs.add(run);
            for (Planned action : plans.getOrDefault(stepType, List.of())) {
                run.actions().create(action.name(), action.type(), "{}", action.toContact());
            }
            if ("close".equals(stepType)) run.actions().send("send_thank_you");
        }
    }

    @Bean
    FakeSteps fakeSteps() {
        return new FakeSteps();
    }

    @Bean
    StepExecutor fakeScoreStep(FakeSteps steps) {
        return executor("score", steps);
    }

    @Bean
    StepExecutor fakeScheduleStep(FakeSteps steps) {
        return executor("schedule", steps);
    }

    @Bean
    StepExecutor fakeQuoteStep(FakeSteps steps) {
        return executor("quote", steps);
    }

    @Bean
    StepExecutor fakeCloseStep(FakeSteps steps) {
        return executor("close", steps);
    }

    static StepExecutor executor(String stepType, FakeSteps steps) {
        return new StepExecutor() {
            @Override
            public String stepType() {
                return stepType;
            }

            @Override
            public void start(StepRun run) {
                steps.start(stepType, run);
            }
        };
    }
}
