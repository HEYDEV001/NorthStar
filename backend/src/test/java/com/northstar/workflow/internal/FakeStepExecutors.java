package com.northstar.workflow.internal;

import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Test-only step executors (steps 3.5a, 3.5c and 3.6c): one for every step type of workflow-spec.md section 5,
 * imported by the classes that use them, so every other test context keeps the app's own executors ({@code close}'s,
 * {@code review_request}'s, {@code job}'s, {@code qualify}'s and {@code score}'s, and every other type not built). A test plans what a type's steps do for one lead ({@link FakeSteps#plan}), in order: create
 * one of the type's actions ({@link Create}: an internal {@value FakeActionHandlers#TYPE}, or a
 * {@value FakeActionHandlers#CONTACT_TYPE} to the client, both answered by the fake provider), queue the step's own
 * message ({@link Send}), run the type's real executor ({@link Real}) or throw as a bug would ({@link Throw}).
 * Unplanned, schedule creates {@code hold_slot}, quote {@code send_quote} to the client, close, review_request, job and
 * qualify run their real executors, and every other type creates nothing: score too since step 4.6b, whose real executor
 * starts the AI's score (a test plans {@link Real} for it). Every run is recorded.
 *
 * <p>A type the app has a real executor for ({@code close} since step 3.5c, {@code review_request} since 3.6c,
 * {@code job} since 3.9c, {@code qualify} since 4.4c, {@code score} since 4.6a) has no
 * fake bean here: a post-processor wraps the real executor in its type's fake, so each type still has exactly one
 * executor. When a later step builds a type's executor, remove that type's bean here.
 */
@TestConfiguration(proxyBeanMethods = false)
class FakeStepExecutors {

    /** One thing a fake step does when it starts. */
    sealed interface Does {}

    /**
     * Creates one of the step's actions: its name, its action type, whether it messages the contact, and the approval
     * the executor asks for at least (step 3.7a; none: its name's row alone decides).
     */
    record Create(String name, String type, boolean toContact, ActionApproval atLeast) implements Does {

        Create(String name, String type, boolean toContact) {
            this(name, type, toContact, ActionApproval.NONE);
        }
    }

    /** Queues the step's own message under this action name (step 3.5b). */
    record Send(String name) implements Does {}

    /** Runs the type's real executor. */
    record Real() implements Does {}

    /** Throws, as an executor with a bug would, after what came before it. */
    record Throw() implements Does {}

    /** What each type does for a lead no test planned. */
    private static final Map<String, List<Does>> UNPLANNED = Map.of(
            "schedule", List.of(new Create("hold_slot", FakeActionHandlers.TYPE, false)),
            "quote", List.of(new Create("send_quote", FakeActionHandlers.CONTACT_TYPE, true)),
            "close", List.of(new Real()),
            "review_request", List.of(new Real()),
            "job", List.of(new Real()),
            "qualify", List.of(new Real()));

    /** The runs the fakes saw, and what each lead's steps do. */
    static final class FakeSteps {

        private final List<StepRun> runs = new CopyOnWriteArrayList<>();
        private final Map<UUID, Map<String, List<Does>>> plans = new ConcurrentHashMap<>();

        List<StepRun> runs() {
            return List.copyOf(runs);
        }

        /** From now on, this lead's steps of this type do these, in order (none: create nothing). */
        void plan(UUID lead, String stepType, Does... does) {
            plans.computeIfAbsent(lead, key -> new ConcurrentHashMap<>()).put(stepType, List.of(does));
        }

        private void start(String stepType, StepRun run, StepExecutor real) {
            runs.add(run);
            List<Does> planned = plans.getOrDefault(run.leadId(), Map.of()).get(stepType);
            for (Does does : planned != null ? planned : UNPLANNED.getOrDefault(stepType, List.of())) {
                switch (does) {
                    case Create create ->
                        run.actions().create(create.name(), create.type(), "{}", create.toContact(), create.atLeast());
                    case Send send -> run.actions().send(send.name());
                    case Real ignored -> {
                        if (real == null) throw new IllegalStateException("No real executor for " + stepType);
                        real.start(run);
                    }
                    case Throw ignored -> throw new IllegalStateException("A fake step's planned failure");
                }
            }
        }
    }

    /** A step type's fake: the lead's plan for it, or what the type does unplanned. */
    static final class Fake implements StepExecutor {

        private final String stepType;
        private final Supplier<FakeSteps> steps;
        private final StepExecutor real;

        Fake(String stepType, Supplier<FakeSteps> steps, StepExecutor real) {
            this.stepType = Objects.requireNonNull(stepType, "stepType");
            this.steps = Objects.requireNonNull(steps, "steps");
            this.real = real;
        }

        /** The app's executor this fake stands in for; null for a type not built. */
        StepExecutor real() {
            return real;
        }

        @Override
        public String stepType() {
            return stepType;
        }

        @Override
        public void start(StepRun run) {
            steps.get().start(stepType, run, real);
        }
    }

    @Bean
    FakeSteps fakeSteps() {
        return new FakeSteps();
    }

    /**
     * Wraps each of the app's real executors in its type's fake, which runs it unless a test plans otherwise. Static, so
     * it exists before the executors it wraps; it reads the runs' record only when a step starts.
     */
    @Bean
    static BeanPostProcessor fakesAroundRealStepExecutors(ObjectProvider<FakeSteps> steps) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof StepExecutor real && !(bean instanceof Fake)) {
                    return new Fake(real.stepType(), steps::getObject, real);
                }
                return bean;
            }
        };
    }

    // One fake for each step type the app has no executor for yet.

    @Bean
    StepExecutor fakeCallStep(FakeSteps steps) {
        return fake("call", steps);
    }

    @Bean
    StepExecutor fakeSiteVisitStep(FakeSteps steps) {
        return fake("site_visit", steps);
    }

    @Bean
    StepExecutor fakeQuoteStep(FakeSteps steps) {
        return fake("quote", steps);
    }

    @Bean
    StepExecutor fakePaymentStep(FakeSteps steps) {
        return fake("payment", steps);
    }

    @Bean
    StepExecutor fakeInvoiceStep(FakeSteps steps) {
        return fake("invoice", steps);
    }

    @Bean
    StepExecutor fakeScheduleStep(FakeSteps steps) {
        return fake("schedule", steps);
    }

    @Bean
    StepExecutor fakeAssignStep(FakeSteps steps) {
        return fake("assign", steps);
    }

    @Bean
    StepExecutor fakeBatchAssignStep(FakeSteps steps) {
        return fake("batch_assign", steps);
    }

    @Bean
    StepExecutor fakeDeliveryStep(FakeSteps steps) {
        return fake("delivery", steps);
    }

    private static StepExecutor fake(String stepType, FakeSteps steps) {
        return new Fake(stepType, () -> steps, null);
    }
}
