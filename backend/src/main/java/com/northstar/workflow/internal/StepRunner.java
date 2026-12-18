package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Actions;
import com.northstar.workflow.ApprovalRules;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.StepActions;
import com.northstar.workflow.StepExecutor;
import com.northstar.workflow.StepRun;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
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
 *
 * <p>A step's message to the client (step 3.5b) goes through {@link ClientMessages}: one send for the lead, of the
 * step's own {@code message} only. When it cannot be queued (no conversation, no message, its template unknown, values
 * that do not fit) the step stops with that reason as soon as its executor returns. A text send that failed for good
 * as {@code window_closed_no_template} is replaced, when the step's message names a template, by a template send for
 * the same lead and step (W33), which the step then waits for in its place.
 *
 * <p>A step whose send comes later (step 3.6c, the review request) schedules a timer of its own through
 * {@link StageTimers}, counted from the received time of the event being processed. The step waits while the timer is
 * open, stops as {@value #TIMER_CANCELLED} if it is cancelled, and when it fires ({@link #fired}) its send is queued as
 * the step's own, under the step's key; a send that cannot be queued then is the timer's reason, and stops the step.
 *
 * <p>A {@code score} step (step 4.6a) evaluates the version's filter rules before its executor starts: the first whose
 * condition is true finishes the step, and {@link #drive} returns the rule, which the caller sends the lead to Junk for;
 * one whose condition is unknown makes the step wait, checked again each time the steps run. Once a member has moved
 * the lead out of Junk, its filter rules never run again (decided 18 Dec 2026).
 *
 * <p>A member's Retry (step 3.8b) starts a stopped step again with a new action in its place, which the step then waits
 * for (a review request too, whatever became of its timer); a member's Skip ends it as skipped, and the run goes on
 * ({@link StepResolutionService}).
 */
@Component
class StepRunner {

    private static final Logger log = LoggerFactory.getLogger(StepRunner.class);

    static final String CONDITION_FALSE = "condition_false";
    static final String NOT_BUILT = "not_built";
    static final String ACTION_FAILED = "action_failed";
    static final String ACTION_CANCELLED = "action_cancelled";

    /** A score step waiting for a filter rule whose condition is unknown (step 4.6a). */
    static final String FILTER_RULE_UNKNOWN = "filter_rule_unknown";

    /** A step's send for a lead with no conversation yet (a lead entered by hand before the client writes). */
    static final String NO_CONVERSATION = "no_conversation";

    /** A step's send when the step's config names no message. */
    static final String MESSAGE_MISSING = ClientMessages.MESSAGE_MISSING;

    /** A step whose timer was cancelled (step 3.6c): an opt-out, a take over, or a firing while paused. */
    static final String TIMER_CANCELLED = "timer_cancelled";

    /** What W33's template send adds to the key of the text send it replaces. */
    static final String TEMPLATE_KEY_SUFFIX = ":template";

    private final StepRunRows rows;
    private final StepExecutors executors;
    private final StageChanges changes;
    private final LeadFacts facts;
    private final Actions actions;
    private final ClientMessages clients;
    private final StageTimers timers;
    private final TimerRows timerRows;
    private final TenantSettings settings;
    private final EngineTasks tasks;

    StepRunner(
            StepRunRows rows,
            StepExecutors executors,
            StageChanges changes,
            LeadFacts facts,
            Actions actions,
            ClientMessages clients,
            StageTimers timers,
            TimerRows timerRows,
            TenantSettings settings,
            EngineTasks tasks) {
        this.rows = rows;
        this.executors = executors;
        this.changes = changes;
        this.facts = facts;
        this.actions = actions;
        this.clients = clients;
        this.timers = timers;
        this.timerRows = timerRows;
        this.settings = settings;
        this.tasks = tasks;
    }

    /**
     * Runs the lead's current stage entry's steps as far as they go. {@code at} is the received time of the event being
     * processed, from which a step's timer counts (step 3.6c). Returns the filter rule a {@code score} step found true
     * (step 4.6a), which the caller sends the lead to Junk for; empty otherwise.
     */
    Optional<String> drive(UUID leadId, EngineEventRows.LeadRef lead, WorkflowGraph graph, Instant at) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(at, "at");
        UUID entry = lead.stageEntryId();
        // A lead that entered its stage before step 3.5a has no entry, and no steps run for it.
        if (entry == null) return Optional.empty();
        List<WorkflowGraph.Step> steps = graph.steps(lead.stage());
        if (steps.isEmpty()) return Optional.empty();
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
                    return Optional.empty();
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
                if (ConfigFormatV1.SCORE.equals(step.type())) {
                    Filtered filtered = filterRules(leadId, graph, () -> {
                        if (known[0] == null) known[0] = facts.of(readLead(leadId));
                        return known[0];
                    });
                    if (filtered.unknown()) {
                        log.info(
                                "step.waiting lead_id={} stage_entry_id={} step_index={} step_type={} reason={}",
                                leadId,
                                entry,
                                index,
                                step.type(),
                                FILTER_RULE_UNKNOWN);
                        return Optional.empty();
                    }
                    if (filtered.rule() != null) {
                        // The step has done its work: the lead goes to Junk, which the caller moves it to.
                        if (!rows.insertRun(
                                leadId, entry, lead.stage(), index, step.type(), StepRunRows.STARTED, null)) {
                            throw new IllegalStateException("A step ran twice in one entry");
                        }
                        rows.timeline(
                                leadId,
                                lead.contactId(),
                                StepRunRows.STARTED,
                                lead.stage(),
                                entry,
                                index,
                                step.type(),
                                null);
                        end(leadId, lead, entry, index, step, StepRunRows.FINISHED, null);
                        log.info(
                                "step.filter_rule lead_id={} stage_entry_id={} step_index={} rule_id={}",
                                leadId,
                                entry,
                                index,
                                filtered.rule());
                        return Optional.of(filtered.rule());
                    }
                }
                String refused = start(leadId, lead, graph, entry, index, step, executor.get(), at);
                if (refused != null) {
                    end(leadId, lead, entry, index, step, StepRunRows.STOPPED, refused);
                    return Optional.empty();
                }
                status = StepRunRows.STARTED;
            }
            if (StepRunRows.FINISHED.equals(status) || StepRunRows.SKIPPED.equals(status)) continue;
            if (StepRunRows.STOPPED.equals(status)) return Optional.empty();
            // Started: finished, stopped, or still waiting for its timer (step 3.6c) or its actions.
            TimerState timer = timerState(entry, index, step);
            if (timer.open()) return Optional.empty();
            List<StepRunRows.StepAction> created = rows.stepActions(entry, index);
            // A timer that ended without its send stops the step, unless a member's Retry has queued the send since
            // (step 3.8b): then the send decides.
            if (timer.stops() != null && created.isEmpty()) {
                end(leadId, lead, entry, index, step, StepRunRows.STOPPED, timer.stops());
                return Optional.empty();
            }
            Replacements replaced = replaceRefusedTexts(leadId, lead, graph, entry, index, step, created);
            if (replaced.refused() != null) {
                end(leadId, lead, entry, index, step, StepRunRows.STOPPED, replaced.refused());
                return Optional.empty();
            }
            if (replaced.queued()) created = rows.stepActions(entry, index);
            String ended = progress(created);
            if (ended == null) return Optional.empty();
            if (StepRunRows.FINISHED.equals(ended)) {
                end(leadId, lead, entry, index, step, StepRunRows.FINISHED, null);
                continue;
            }
            end(leadId, lead, entry, index, step, StepRunRows.STOPPED, ended);
            return Optional.empty();
        }
        return Optional.empty();
    }

    /** What a score step's filter rules say (step 4.6a): a rule found true, unknown, or neither (the lead passes). */
    private record Filtered(String rule, boolean unknown) {
        static final Filtered PASS = new Filtered(null, false);
        static final Filtered UNKNOWN = new Filtered(null, true);
    }

    /**
     * The version's filter rules on the lead (workflow-spec.md sections 5 and 7), in list order: the first true one, or
     * unknown at the first whose condition is unknown, so a later rule never wins past a value the engine cannot know.
     * None run on a lead a member has moved out of Junk. Facts are read only if a rule is evaluated.
     */
    private Filtered filterRules(UUID leadId, WorkflowGraph graph, Supplier<Conditions.Facts> facts) {
        if (graph.filterRules().isEmpty()) return Filtered.PASS;
        if (changes.memberMovedOutOfJunk(TenantScope.require().tenantId(), leadId)) {
            log.info("step.filter_rules_skipped lead_id={} reason=restored", leadId);
            return Filtered.PASS;
        }
        for (WorkflowGraph.FilterRule rule : graph.filterRules()) {
            Conditions.Truth truth = Conditions.evaluate(rule.condition(), facts.get());
            if (truth == Conditions.Truth.TRUE) return new Filtered(rule.id(), false);
            if (truth == Conditions.Truth.UNKNOWN) return Filtered.UNKNOWN;
        }
        return Filtered.PASS;
    }

    /**
     * Whether a step runs by its step conditions (workflow-spec.md section 7): true when every {@code enabled_if} is
     * true and every {@code skip_if} false, false when one says otherwise, else unknown. Facts are read only if a
     * condition applies.
     */
    private static Conditions.Truth conditions(
            WorkflowGraph graph, WorkflowGraph.Step step, Supplier<Conditions.Facts> facts) {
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

    /**
     * null while any action is still to run; finished when all succeeded (or none); else why the step stops. An action
     * another one replaces (W33) no longer counts: its replacement does.
     */
    private static String progress(List<StepRunRows.StepAction> created) {
        Set<UUID> replaced = created.stream()
                .map(StepRunRows.StepAction::replaces)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<String> statuses = created.stream()
                .filter(action -> !replaced.contains(action.id()))
                .map(StepRunRows.StepAction::status)
                .toList();
        if (statuses.contains("failed")) return ACTION_FAILED;
        if (statuses.contains("cancelled")) return ACTION_CANCELLED;
        boolean done = statuses.stream().allMatch(status -> "succeeded".equals(status) || "skipped".equals(status));
        return done ? StepRunRows.FINISHED : null;
    }

    /**
     * Where a started step's own timer is (step 3.6c): none (or done, its send queued: the actions decide), open, or why
     * the step stops (cancelled, or done with a send that could not be queued).
     */
    private record TimerState(boolean open, String stops) {
        static final TimerState NONE = new TimerState(false, null);
        static final TimerState OPEN = new TimerState(true, null);

        static TimerState stopping(String reason) {
            return new TimerState(false, reason);
        }
    }

    private TimerState timerState(UUID entry, int index, WorkflowGraph.Step step) {
        if (!StageTimers.STEP_TIMER_TYPES.contains(step.type())) return TimerState.NONE;
        Optional<TimerRows.Timer> timer = timerRows.ofStep(entry, index);
        if (timer.isEmpty()) return TimerState.NONE;
        return switch (timer.get().status()) {
            case TimerRows.SCHEDULED, TimerRows.FIRED -> TimerState.OPEN;
            case TimerRows.CANCELLED -> TimerState.stopping(TIMER_CANCELLED);
            default ->
                timer.get().reason() == null
                        ? TimerState.NONE
                        : TimerState.stopping(timer.get().reason());
        };
    }

    /**
     * A step's timer fired (step 3.6c), for the lead as it now is, when the timer is still fired and of the lead's current
     * stage entry: queues the step's send under its action name and the step's key, choosing by the window now, and
     * closes the timer with the reason nothing could be queued, or none. Called after the exits, so the lead is locked
     * before the timer; the run that follows then waits for the send.
     */
    void fired(UUID leadId, UUID timerId, EngineEventRows.LeadRef lead, WorkflowGraph graph, UUID eventId) {
        TimerRows.Timer timer =
                timerRows.lock(timerId).orElseThrow(() -> new IllegalStateException("A fired timer is gone"));
        if (!timer.isStepTimer()) throw new IllegalStateException("A follow-up is StageTimers'");
        if (!TimerRows.FIRED.equals(timer.status())) return;
        if (!timer.stageEntryId().equals(lead.stageEntryId())) {
            timers.cancel(leadId, timerId, StageTimers.STALE_ENTRY);
            return;
        }
        List<WorkflowGraph.Step> steps = graph.steps(lead.stage());
        int index = timer.stepIndex();
        if (index >= steps.size() || !steps.get(index).type().equals(timer.type())) {
            throw new IllegalStateException("A step's timer names no such step in the lead's version");
        }
        RunActions send = new RunActions(
                leadId,
                lead.contactId(),
                lead.conversationId(),
                timer.stageEntryId(),
                index,
                steps.get(index),
                mode(),
                timer.startedAt());
        send.send(timer.stepAction());
        timerRows.finish(timerId, send.refused);
        timerRows.timeline(lead.contactId(), timer, lead.stage(), send.refused, eventId);
        log.info(
                "timer.done lead_id={} timer_id={} type={} step_index={}{}",
                leadId,
                timerId,
                timer.type(),
                index,
                send.refused == null ? "" : " reason=" + send.refused);
    }

    /** What W33's replacements did: whether one was queued, and the reason one could not be (null: none refused). */
    private record Replacements(boolean queued, String refused) {}

    /**
     * W33 (step 3.5b, workflow-spec.md section 5): each of the step's text sends that failed for good as
     * {@code window_closed_no_template} and is not replaced yet is replaced by a send of the step's template, for the
     * same lead and step, under its key with {@value #TEMPLATE_KEY_SUFFIX}. Nothing for a step whose message names no
     * template: the failed send then stops it.
     */
    private Replacements replaceRefusedTexts(
            UUID leadId,
            EngineEventRows.LeadRef lead,
            WorkflowGraph graph,
            UUID entry,
            int index,
            WorkflowGraph.Step step,
            List<StepRunRows.StepAction> created) {
        if (step.message() == null || step.message().template() == null || lead.conversationId() == null) {
            return new Replacements(false, null);
        }
        Set<UUID> replaced = created.stream()
                .map(StepRunRows.StepAction::replaces)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        boolean queued = false;
        ActionMode mode = null;
        for (StepRunRows.StepAction failed : created) {
            if (!"failed".equals(failed.status())
                    || !ClientMessages.WINDOW_CLOSED_NO_TEMPLATE.equals(failed.errorCode())
                    || replaced.contains(failed.id())) {
                continue;
            }
            if (mode == null) mode = mode();
            ClientMessages.Result result = clients.queue(
                    new ClientMessages.Send(
                            leadId,
                            lead.conversationId(),
                            entry,
                            new NewAction.Step(index, failed.action(), failed.id()),
                            failed.key() + TEMPLATE_KEY_SUFFIX,
                            mode,
                            // W33's template send follows the row of the send it replaces (section 9).
                            approval(failed.action(), mode, step, ActionApproval.NONE)),
                    step.message(),
                    ClientMessages.Choice.TEMPLATE);
            switch (result) {
                case ClientMessages.Refused refused -> {
                    return new Replacements(queued, refused.code());
                }
                case ClientMessages.Queued sent -> {
                    queued = true;
                    log.info(
                            "step.template_retry lead_id={} stage_entry_id={} step_index={} replaces_action_id={}"
                                    + " action_id={}",
                            leadId,
                            entry,
                            index,
                            failed.id(),
                            sent.action().id());
                }
            }
        }
        return new Replacements(queued, null);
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

    /** Starts the step; returns why it stops at once (its message could not be queued), or null. */
    private String start(
            UUID leadId,
            EngineEventRows.LeadRef lead,
            WorkflowGraph graph,
            UUID entry,
            int index,
            WorkflowGraph.Step step,
            StepExecutor executor,
            Instant at) {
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
        RunActions created =
                new RunActions(leadId, lead.contactId(), lead.conversationId(), entry, index, step, mode(), at);
        executor.start(new StepRun(
                leadId,
                lead.contactId(),
                lead.conversationId(),
                entry,
                lead.stage(),
                index,
                step.type(),
                step.paramsJson(),
                step.message(),
                created));
        return created.refused;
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
        if (StepRunRows.STOPPED.equals(status) && !ACTION_FAILED.equals(reason)) {
            // The alert of a step that stopped without a failed action (step 3.8a, section 10): an ERROR line until
            // notifications land; a failed action has its own (action.failed).
            log.error(
                    "step.stopped lead_id={} stage_entry_id={} step_index={} step_type={} reason={}",
                    leadId,
                    entry,
                    index,
                    step.type(),
                    reason);
            return;
        }
        log.info(
                "step.{} lead_id={} stage_entry_id={} step_index={} step_type={}{}",
                status,
                leadId,
                entry,
                index,
                step.type(),
                reason == null ? "" : " reason=" + reason);
    }

    /** The business's mode now (step 3.7a): its own setting, never the config's (workflow-spec.md section 9). */
    private ActionMode mode() {
        return ApprovalRules.mode(settings.approvalMode());
    }

    /**
     * Who approves a step's action of this name in this mode: its row of section 9, with a delivery step's
     * {@code requires_approval}, and at least what the executor asked for.
     */
    static ActionApproval approval(String name, ActionMode mode, WorkflowGraph.Step step, ActionApproval atLeast) {
        return ApprovalRules.forStepAction(name, mode, step.requiresApproval()).atLeast(atLeast);
    }

    private StageChanges.LeadRow readLead(UUID leadId) {
        return changes.read(TenantScope.require().tenantId(), leadId)
                .orElseThrow(() -> new IllegalStateException("The lead the engine is processing is gone"));
    }

    /**
     * The step's handle on its actions: keys, lead, stage entry, mode and the message sent set here, never by the
     * executor; approval by each action's name (section 9), which the executor may only raise. Remembers the first reason a send was refused, which stops the step.
     */
    private final class RunActions implements StepActions {

        private final UUID leadId;
        private final UUID contactId;
        private final UUID conversationId;
        private final UUID entry;
        private final int index;
        private final WorkflowGraph.Step step;
        private final ActionMode mode;
        private final Instant startedAt;
        private String refused;

        RunActions(
                UUID leadId,
                UUID contactId,
                UUID conversationId,
                UUID entry,
                int index,
                WorkflowGraph.Step step,
                ActionMode mode,
                Instant startedAt) {
            this.leadId = leadId;
            this.contactId = contactId;
            this.conversationId = conversationId;
            this.entry = entry;
            this.index = index;
            this.step = step;
            this.mode = mode;
            this.startedAt = startedAt;
        }

        @Override
        public ActionView create(
                String name, String type, String payloadJson, boolean toContact, ActionApproval atLeast) {
            requireName(name);
            return actions.create(new NewAction(
                            type,
                            key(name),
                            mode,
                            approval(name, mode, step, atLeast),
                            payloadJson,
                            leadId,
                            entry,
                            toContact ? contactId : null,
                            new NewAction.Step(index, name)))
                    .action();
        }

        @Override
        public Optional<ActionView> send(String name) {
            requireName(name);
            if (conversationId == null) return refuse(NO_CONVERSATION);
            if (step.message() == null) return refuse(MESSAGE_MISSING);
            ClientMessages.Result result = clients.queue(
                    new ClientMessages.Send(
                            leadId,
                            conversationId,
                            entry,
                            new NewAction.Step(index, name),
                            key(name),
                            mode,
                            approval(name, mode, step, ActionApproval.NONE)),
                    step.message(),
                    ClientMessages.Choice.BY_WINDOW);
            return switch (result) {
                case ClientMessages.Refused refusal -> refuse(refusal.code());
                case ClientMessages.Queued queued -> Optional.of(queued.action());
            };
        }

        @Override
        public void sendAfter(String name, Duration delay) {
            requireName(name);
            Objects.requireNonNull(delay, "delay");
            if (!StageTimers.STEP_TIMER_TYPES.contains(step.type())) {
                throw new IllegalArgumentException("Step type " + step.type() + " has no timer");
            }
            if (delay.isNegative()) throw new IllegalArgumentException("A step's delay is never negative");
            // A conversation may come before the timer fires: it is checked then.
            if (step.message() == null) {
                refuse(MESSAGE_MISSING);
                return;
            }
            timers.scheduleStep(leadId, entry, step.type(), index, name, key(name), startedAt, delay);
        }

        @Override
        public void openTask(int n, String title, Duration dueAfter, Duration overdueAfter) {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(overdueAfter, "overdueAfter");
            if (!ConfigFormatV2.TASK_STEPS.contains(step.type())) {
                throw new IllegalArgumentException("Step type " + step.type() + " opens no tasks");
            }
            if (n < 0) throw new IllegalArgumentException("A task's place in its step's list is never negative");
            if ((dueAfter != null && dueAfter.isNegative()) || overdueAfter.isNegative()) {
                throw new IllegalArgumentException("A task's durations are never negative");
            }
            tasks.open(
                    leadId,
                    "step:" + entry + ":" + index + ":task:" + n,
                    title,
                    dueAfter == null ? null : startedAt.plus(dueAfter),
                    overdueAfter);
        }

        private Optional<ActionView> refuse(String code) {
            if (refused == null) refused = code;
            log.info(
                    "step.send_refused lead_id={} stage_entry_id={} step_index={} reason={}",
                    leadId,
                    entry,
                    index,
                    code);
            return Optional.empty();
        }

        private void requireName(String name) {
            if (!ConfigFormatV2.STEP_ACTIONS.getOrDefault(step.type(), Set.of()).contains(name)) {
                throw new IllegalArgumentException("Not an action name of step type " + step.type());
            }
        }

        private String key(String name) {
            return "step:" + entry + ":" + index + ":" + name;
        }
    }
}
