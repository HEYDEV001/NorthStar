package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Actions;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.StepActions;
import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs a lead's stage entry's steps (step 3.5a, workflow-spec.md section 5): in list order, each after the previous one
 * finishes or is skipped, as far as they go. Called by the engine inside its transaction for the lead, as the system
 * actor, after it has locked the lead's contact and conversation, and only while automation runs for the lead.
 *
 * <p>Each step's run is a {@code step_runs} row, unique per entry and step, so a step runs once per entry however often
 * the runner is called (P1). A step's conditions decide first (false skips it, unknown waits); a type with no executor
 * is skipped as {@code not_built}; otherwise its executor creates its actions, each keyed
 * {@code step:<entry>:<index>:<name>}. A started step finishes when all its actions succeed (at once if it created
 * none) and stops when one fails for good or is cancelled; a stopped step ends the run. Logs carry IDs, stage keys,
 * types and codes only.
 */
@Component
class StepRunner {

    private static final Logger log = LoggerFactory.getLogger(StepRunner.class);

    static final String CONDITION_FALSE = "condition_false";
    static final String NOT_BUILT = "not_built";
    static final String ACTION_FAILED = "action_failed";
    static final String ACTION_CANCELLED = "action_cancelled";

    private final StepRunRows rows;
    private final StepExecutors executors;
    private final StageChanges changes;
    private final LeadFacts facts;
    private final Actions actions;

    StepRunner(StepRunRows rows, StepExecutors executors, StageChanges changes, LeadFacts facts, Actions actions) {
        this.rows = rows;
        this.executors = executors;
        this.changes = changes;
        this.facts = facts;
        this.actions = actions;
    }

    /** Runs the lead's current stage entry's steps as far as they go. */
    void drive(UUID leadId, EngineEventRows.LeadRef lead, WorkflowGraph graph) {
        Objects.requireNonNull(leadId, "leadId");
        UUID entry = lead.stageEntryId();
        // A lead that entered its stage before step 3.5a has no entry, and no steps run for it.
        if (entry == null) return;
        List<WorkflowGraph.Step> steps = graph.steps(lead.stage());
        if (steps.isEmpty()) return;
        Map<Integer, String> runs = rows.runs(entry);
        Conditions.Facts[] known = new Conditions.Facts[1];
        for (int index = 0; index < steps.size(); index++) {
            WorkflowGraph.Step step = steps.get(index);
            String status = runs.get(index);
            if (status == null) {
                Conditions.Truth truth = conditions(graph, step, () -> {
                    if (known[0] == null) known[0] = facts.of(readLead(leadId));
                    return known[0];
                });
                if (truth == Conditions.Truth.UNKNOWN) {
                    log.info(
                            "step.waiting lead_id={} stage_entry_id={} step_index={} step_type={} reason=condition_unknown",
                            leadId,
                            entry,
                            index,
                            step.type());
                    return;
                }
                if (truth == Conditions.Truth.FALSE) {
                    skip(leadId, lead, entry, index, step, CONDITION_FALSE);
                    continue;
                }
                Optional<StepExecutor> executor = executors.get(step.type());
                if (executor.isEmpty()) {
                    skip(leadId, lead, entry, index, step, NOT_BUILT);
                    continue;
                }
                start(leadId, lead, graph, entry, index, step, executor.get());
                status = StepRunRows.STARTED;
            }
            if (StepRunRows.FINISHED.equals(status) || StepRunRows.SKIPPED.equals(status)) continue;
            if (StepRunRows.STOPPED.equals(status)) return;
            // Started: finished, stopped, or still waiting for its actions.
            String ended = progress(rows.actionStatuses(entry, index));
            if (ended == null) return;
            if (StepRunRows.FINISHED.equals(ended)) {
                end(leadId, lead, entry, index, step, StepRunRows.FINISHED, null);
                continue;
            }
            end(leadId, lead, entry, index, step, StepRunRows.STOPPED, ended);
            return;
        }
    }

    /**
     * Whether a step runs by its step conditions (workflow-spec.md section 7): true when every {@code enabled_if} is
     * true and every {@code skip_if} false, false when one says otherwise, else unknown. Facts are read only if a
     * condition applies.
     */
    private static Conditions.Truth conditions(
            WorkflowGraph graph, WorkflowGraph.Step step, java.util.function.Supplier<Conditions.Facts> facts) {
        Conditions.Truth result = Conditions.Truth.TRUE;
        for (WorkflowGraph.StepCondition condition : graph.stepConditions()) {
            if (!applies(condition.step(), step)) continue;
            Conditions.Truth truth = Conditions.evaluate(condition.condition(), facts.get());
            if (condition.skip()) truth = truth.not();
            if (truth == Conditions.Truth.FALSE) return Conditions.Truth.FALSE;
            if (truth == Conditions.Truth.UNKNOWN) result = Conditions.Truth.UNKNOWN;
        }
        return result;
    }

    /** A step condition's step: the step's type, or payment.<kind> for a payment step of that kind. */
    private static boolean applies(String named, WorkflowGraph.Step step) {
        if (named.equals(step.type())) return true;
        return ConfigFormatV1.PAYMENT.equals(step.type())
                && step.paymentKind() != null
                && named.equals(ConfigFormatV1.PAYMENT + "." + step.paymentKind());
    }

    /** null while any action is still to run; finished when all succeeded (or none); else why the step stops. */
    private static String progress(List<String> statuses) {
        if (statuses.contains("failed")) return ACTION_FAILED;
        if (statuses.contains("cancelled")) return ACTION_CANCELLED;
        boolean done = statuses.stream().allMatch(status -> "succeeded".equals(status) || "skipped".equals(status));
        return done ? StepRunRows.FINISHED : null;
    }

    private void skip(
            UUID leadId, EngineEventRows.LeadRef lead, UUID entry, int index, WorkflowGraph.Step step, String reason) {
        if (!rows.insertRun(leadId, entry, lead.stage(), index, step.type(), StepRunRows.SKIPPED, reason)) {
            throw new IllegalStateException("A step ran twice in one entry");
        }
        rows.timeline(leadId, lead.contactId(), StepRunRows.SKIPPED, lead.stage(), entry, index, step.type(), reason);
        log.info(
                "step.skipped lead_id={} stage_entry_id={} step_index={} step_type={} reason={}",
                leadId,
                entry,
                index,
                step.type(),
                reason);
    }

    private void start(
            UUID leadId,
            EngineEventRows.LeadRef lead,
            WorkflowGraph graph,
            UUID entry,
            int index,
            WorkflowGraph.Step step,
            StepExecutor executor) {
        // The engine's lock for the lead serialises its runs, so the run is new.
        if (!rows.insertRun(leadId, entry, lead.stage(), index, step.type(), StepRunRows.STARTED, null)) {
            throw new IllegalStateException("A step ran twice in one entry");
        }
        rows.timeline(leadId, lead.contactId(), StepRunRows.STARTED, lead.stage(), entry, index, step.type(), null);
        log.info(
                "step.started lead_id={} stage_entry_id={} step_index={} step_type={}",
                leadId,
                entry,
                index,
                step.type());
        StepActions created = new RunActions(
                leadId,
                lead.contactId(),
                entry,
                index,
                step.type(),
                graph.approvalMode() ? ActionMode.APPROVAL : ActionMode.AUTOMATIC,
                graph.approval(lead.stage()));
        executor.start(new StepRun(
                leadId,
                lead.contactId(),
                lead.conversationId(),
                entry,
                lead.stage(),
                index,
                step.type(),
                step.paramsJson(),
                created));
    }

    private void end(
            UUID leadId,
            EngineEventRows.LeadRef lead,
            UUID entry,
            int index,
            WorkflowGraph.Step step,
            String status,
            String reason) {
        if (!rows.endRun(entry, index, status, reason)) return;
        rows.timeline(leadId, lead.contactId(), status, lead.stage(), entry, index, step.type(), reason);
        log.info(
                "step.{} lead_id={} stage_entry_id={} step_index={} step_type={}{}",
                status,
                leadId,
                entry,
                index,
                step.type(),
                reason == null ? "" : " reason=" + reason);
    }

    private StageChanges.LeadRow readLead(UUID leadId) {
        return changes.read(TenantScope.require().tenantId(), leadId)
                .orElseThrow(() -> new IllegalStateException("The lead the engine is processing is gone"));
    }

    /** The step's handle on its actions: keys, lead, stage entry, approval and mode set here, never by the executor. */
    private final class RunActions implements StepActions {

        private final UUID leadId;
        private final UUID contactId;
        private final UUID entry;
        private final int index;
        private final String stepType;
        private final ActionMode mode;
        private final boolean needsReview;

        RunActions(
                UUID leadId,
                UUID contactId,
                UUID entry,
                int index,
                String stepType,
                ActionMode mode,
                boolean needsReview) {
            this.leadId = leadId;
            this.contactId = contactId;
            this.entry = entry;
            this.index = index;
            this.stepType = stepType;
            this.mode = mode;
            this.needsReview = needsReview;
        }

        @Override
        public ActionView create(String name, String type, String payloadJson, boolean toContact) {
            if (!ConfigFormatV2.STEP_ACTIONS.getOrDefault(stepType, Set.of()).contains(name)) {
                throw new IllegalArgumentException("Not an action name of step type " + stepType);
            }
            String key = "step:" + entry + ":" + index + ":" + name;
            return actions.create(new NewAction(
                            type,
                            key,
                            mode,
                            needsReview,
                            payloadJson,
                            leadId,
                            entry,
                            toContact ? contactId : null,
                            new NewAction.Step(index, name)))
                    .action();
        }
    }
}
