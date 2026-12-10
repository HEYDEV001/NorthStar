package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.QuietHours;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ApprovalRules;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.EngineMoves;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.OutboundCancellation;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * A lead's timers (steps 3.6a and 3.6b, workflow-spec.md section 8), as the engine schedules, cancels and acts on them,
 * inside its transaction for the lead, as the system actor, after the lead in the lock order.
 *
 * <p>A stage's follow-up starts when the lead enters the stage (the first time the engine runs that stage entry with
 * automation running) and starts again after each message the client sends while the lead stays there; attempt n fires
 * {@code after_hours[n]} hours after that start, moved past the business's quiet hours in its timezone (P22). Each is a
 * {@code timers} row, keyed so it is scheduled once (P1), and a JobRunr job ({@link FireTimer}) created after the
 * commit.
 *
 * <p>An attempt sends the follow-up's own message (format v2) through {@link ClientMessages}, for the lead, keyed
 * {@code timer:<timer>}, text or template by the window then. With none (format v1 has none) nothing is sent, as
 * {@value #MESSAGE_MISSING}; a send that cannot be queued is done with the port's reason. After the last attempt, a
 * follow-up whose {@code after_last} is {@code lost} or {@code needs_human} schedules a final firing (attempt
 * {@code max_attempts + 1}) {@code after_last_hours} after its start, which sends nothing and moves the lead with the
 * reason {@code client_unresponsive}, unless an exit moved it first; since step 3.9c, with {@code task}, it opens the
 * task {@code after_last_task} names instead ({@link EngineTasks}), and the lead stays. An attempt held across the business's paused
 * automation (step 3.8c) carries the time held forward: the next attempt, or the final firing, is due its hours after
 * the start plus how late the held attempt fired (its firing minus when it was due to fire as it was held), plus what
 * earlier attempts carried ({@link #carried}). Without a pause nothing is carried.
 *
 * <p>A step's timer (step 3.6c, the review request's) is scheduled here as the step runner asks ({@link #scheduleStep}),
 * with the same quiet hours, and fired by the runner, which queues the step's send. Logs carry IDs, types and codes only.
 */
@Component
class StageTimers {

    private static final Logger log = LoggerFactory.getLogger(StageTimers.class);

    static final String FOLLOW_UP = ConfigFormatV1.FOLLOW_UP;

    /** The review request step's timer (step 3.6c), whose firing queues the step's send. */
    static final String REVIEW_REQUEST = ReviewRequestStep.TYPE;

    /** The step types whose steps send through a timer, which is of the step's type (step 3.6c). */
    static final Set<String> STEP_TIMER_TYPES = Set.of(REVIEW_REQUEST);

    /**
     * The timer types that message the client, which an opt-out and a take over cancel (a final firing and a review
     * request included).
     */
    static final List<String> CLIENT_FACING = List.of(FOLLOW_UP, REVIEW_REQUEST);

    /** Why a timer was cancelled, or done without a send: fixed codes. */
    static final String STAGE_CHANGED = "stage_changed";

    static final String CLIENT_REPLIED = "client_replied";
    static final String CONTACT_OPTED_OUT = OutboundCancellation.CONTACT_OPTED_OUT;
    static final String TAKEN_OVER = "taken_over";
    static final String AUTOMATION_PAUSED = "automation_paused";
    static final String STALE_ENTRY = "stale_entry";

    /** The cancel reason of a migrated lead's timers of the entry it left (step 3.11). */
    static final String MIGRATED = "migrated";

    static final String MESSAGE_MISSING = "message_missing";

    /** A follow-up attempt's send's key: one send per timer (P1). */
    static final String SEND_KEY_PREFIX = "timer:";

    /** What a follow-up's key names as its start: the stage entry's own sequence, or a client message's event. */
    private static final String ENTRY = "entry";

    private final TimerRows rows;
    private final TenantSettings settings;
    private final Jobs jobs;
    private final ClientMessages clients;
    private final EngineMoves moves;
    private final LeadActionCancellation cancellation;
    private final EngineTasks tasks;

    StageTimers(
            TimerRows rows,
            TenantSettings settings,
            Jobs jobs,
            ClientMessages clients,
            EngineMoves moves,
            LeadActionCancellation cancellation,
            EngineTasks tasks) {
        this.rows = rows;
        this.settings = settings;
        this.jobs = jobs;
        this.clients = clients;
        this.moves = moves;
        this.cancellation = cancellation;
        this.tasks = tasks;
    }

    /**
     * Starts the stage entry's follow-up from {@code start}, unless the entry has had one: a hand back restores an entry
     * whose timers were cancelled, and schedules nothing again.
     */
    void startForEntry(UUID leadId, EngineEventRows.LeadRef lead, WorkflowGraph graph, Instant start) {
        UUID entry = lead.stageEntryId();
        if (entry == null) return;
        Optional<WorkflowGraph.FollowUp> followUp = graph.followUp(lead.stage());
        if (followUp.isEmpty() || rows.hasTypeInEntry(entry, FOLLOW_UP)) return;
        schedule(leadId, entry, keyBase(entry, ENTRY), 1, start, followUp.get().hoursOf(1));
    }

    /** Starts the stage entry's follow-up again from a client's message, which cancelled the one before. */
    void restartAfterReply(
            UUID leadId, EngineEventRows.LeadRef lead, WorkflowGraph graph, UUID messageEventId, Instant start) {
        UUID entry = lead.stageEntryId();
        if (entry == null) return;
        Optional<WorkflowGraph.FollowUp> followUp = graph.followUp(lead.stage());
        if (followUp.isEmpty()) return;
        schedule(
                leadId,
                entry,
                keyBase(entry, messageEventId.toString()),
                1,
                start,
                followUp.get().hoursOf(1));
    }

    /** A stage change: cancels the lead's timers of every stage entry but its current one. */
    void cancelOutsideEntry(UUID leadId, UUID currentEntry) {
        cancelOutsideEntry(leadId, currentEntry, STAGE_CHANGED);
    }

    /**
     * {@link #cancelOutsideEntry(UUID, UUID)} with this reason: {@value #MIGRATED} for a migration's new entry (step
     * 3.11). A task's overdue timers belong to no stage entry, so they stay.
     */
    void cancelOutsideEntry(UUID leadId, UUID currentEntry, String reason) {
        logCancelled(leadId, reason, rows.cancelOutsideEntry(leadId, currentEntry, reason));
    }

    /** A message from the client: cancels the lead's follow-ups, then their sends not yet sent (step 3.6b). */
    void cancelFollowUps(UUID leadId) {
        logCancelled(leadId, CLIENT_REPLIED, rows.cancelOfTypes(leadId, List.of(FOLLOW_UP), CLIENT_REPLIED));
        int sends = cancellation.cancelTimerSends(leadId, CLIENT_REPLIED);
        if (sends > 0)
            log.info("timer.sends_cancelled lead_id={} reason={} cancelled={}", leadId, CLIENT_REPLIED, sends);
    }

    /** An opt-out or a take over: cancels the lead's timers that message the client. */
    void cancelClientFacing(UUID leadId, String reason) {
        logCancelled(leadId, reason, rows.cancelOfTypes(leadId, CLIENT_FACING, reason));
    }

    /** Cancels one timer whose event the engine will not act on (stale, or fired while automation is paused). */
    void cancel(UUID leadId, UUID timerId, String reason) {
        if (rows.cancel(timerId, reason)) logCancelled(leadId, reason, 1);
    }

    /** Whether this timer is a follow-up's final firing in the lead's version (step 3.6b). */
    static boolean isFinalFiring(TimerRows.Timer timer, String stage, WorkflowGraph graph) {
        Optional<WorkflowGraph.FollowUp> followUp = graph.followUp(stage);
        return FOLLOW_UP.equals(timer.type())
                && followUp.isPresent()
                && timer.attempt() > followUp.get().maxAttempts();
    }

    /** Whether the stage's follow-up's final firing moves the lead (lost, needs_human), rather than open a task. */
    static boolean finalFiringMoves(String stage, WorkflowGraph graph) {
        return graph.followUp(stage)
                .map(followUp -> followUp.hasFinalFiring() && !ConfigFormatV2.TASK.equals(followUp.afterLast()))
                .orElse(false);
    }

    /**
     * A follow-up's final firing (step 3.6b), when no exit moved the lead: moves it as {@code after_last} says, with the
     * reason {@code client_unresponsive}, then closes the timer. Called after the exits, so the lead is locked first.
     */
    EngineMoves.Result afterLast(
            UUID leadId,
            TimerRows.Timer timer,
            EngineEventRows.LeadRef lead,
            WorkflowGraph graph,
            EngineMoves.Trigger trigger,
            UUID eventId) {
        WorkflowGraph.FollowUp followUp = graph.followUp(lead.stage())
                .orElseThrow(() -> new IllegalStateException("A final firing of a stage with no follow-up"));
        String reason = MoveReason.CLIENT_UNRESPONSIVE.code();
        EngineMoves.Result result = switch (followUp.afterLast()) {
            case "lost" -> moves.toLost(leadId, trigger, reason);
            case "needs_human" -> moves.toNeedsHuman(leadId, trigger, reason);
            default -> throw new IllegalStateException("A final firing of a follow-up that moves no lead");
        };
        rows.lock(timer.id());
        if (rows.finish(timer.id(), null)) rows.timeline(lead.contactId(), timer, lead.stage(), null, eventId);
        log.info(
                "timer.after_last lead_id={} timer_id={} after_last={} result={}",
                leadId,
                timer.id(),
                followUp.afterLast(),
                result);
        return result;
    }

    /**
     * Does a fired attempt's work for the lead as it now is, when the timer is still fired and of the lead's current
     * stage entry: sends the follow-up's message (or nothing, with the reason), writes its timeline row, and schedules
     * the next attempt, or the final firing after the last one.
     */
    void fired(UUID leadId, UUID timerId, EngineEventRows.LeadRef lead, WorkflowGraph graph, UUID eventId) {
        TimerRows.Timer seen = rows.find(timerId).orElseThrow(() -> new IllegalStateException("A fired timer is gone"));
        // A final firing no exit moved the lead from opens its task (step 3.9c, after_last task) before the timer is
        // locked, as tasks come first in the lock order (section 6). The timer as read stays so: while the engine holds
        // the lead's row, nothing else changes a fired follow-up of it.
        if (TimerRows.FIRED.equals(seen.status())
                && FOLLOW_UP.equals(seen.type())
                && Objects.equals(seen.stageEntryId(), lead.stageEntryId())) {
            graph.followUp(lead.stage())
                    .filter(followUp -> seen.attempt() > followUp.maxAttempts() && followUp.afterLastTask() != null)
                    .ifPresent(followUp -> openTask(leadId, seen, followUp.afterLastTask()));
        }
        TimerRows.Timer timer =
                rows.lock(timerId).orElseThrow(() -> new IllegalStateException("A fired timer is gone"));
        if (!TimerRows.FIRED.equals(timer.status())) return;
        if (!timer.stageEntryId().equals(lead.stageEntryId())) {
            cancel(leadId, timerId, STALE_ENTRY);
            return;
        }
        if (!FOLLOW_UP.equals(timer.type())) throw new IllegalStateException("A step's timer is the runner's");
        WorkflowGraph.FollowUp followUp = graph.followUp(lead.stage()).orElse(null);
        if (followUp == null || timer.attempt() > followUp.maxAttempts()) {
            // A final firing an exit did not leave in place (its task, if any, is open above), or a stage whose
            // follow-up is gone: nothing more to do.
            if (rows.finish(timerId, null)) rows.timeline(lead.contactId(), timer, lead.stage(), null, eventId);
            return;
        }
        String reason = send(leadId, timer, lead, graph, followUp.message());
        rows.finish(timerId, reason);
        rows.timeline(lead.contactId(), timer, lead.stage(), reason, eventId);
        log.info(
                "timer.done lead_id={} timer_id={} type={} attempt={}{}",
                leadId,
                timerId,
                timer.type(),
                timer.attempt(),
                reason == null ? "" : " reason=" + reason);
        String base = timer.key().substring(0, timer.key().lastIndexOf(':'));
        Duration carried = carried(timer, followUp.hoursOf(timer.attempt()));
        if (timer.attempt() < followUp.maxAttempts()) {
            int next = timer.attempt() + 1;
            schedule(leadId, timer.stageEntryId(), base, next, timer.startedAt(), followUp.hoursOf(next), carried);
        } else if (followUp.hasFinalFiring()) {
            schedule(
                    leadId,
                    timer.stageEntryId(),
                    base,
                    timer.attempt() + 1,
                    timer.startedAt(),
                    followUp.afterLastHours(),
                    carried);
        }
    }

    /**
     * Opens the final firing's task (step 3.9c): keyed {@code timer:<timer>:task}, due {@code due_after_hours} after the
     * firing, overdue {@link TaskOverdue#DEFAULT} after that. Once per firing (P1).
     */
    private void openTask(UUID leadId, TimerRows.Timer timer, WorkflowGraph.TaskDefinition task) {
        Instant firedAt = timer.firedAt() == null ? Instant.now() : timer.firedAt();
        boolean opened = tasks.open(
                leadId,
                SEND_KEY_PREFIX + timer.id() + ":task",
                task.title(),
                task.dueAfterHours() == null ? null : firedAt.plus(Duration.ofHours(task.dueAfterHours())),
                TaskOverdue.DEFAULT);
        log.info("timer.after_last lead_id={} timer_id={} after_last=task opened={}", leadId, timer.id(), opened);
    }

    /**
     * The time a follow-up's next firing carries forward (step 3.8c): what this attempt carried already (its due time
     * past its own hours after the start), plus, if the business's paused automation held it, how late it fired (from
     * when it was due to fire as it was held). Zero for an attempt never held after none was.
     */
    static Duration carried(TimerRows.Timer timer, int hours) {
        Duration before = Duration.between(timer.startedAt(), timer.dueAt()).minusHours(hours);
        Duration carried = before.isNegative() ? Duration.ZERO : before;
        if (timer.heldSince() != null
                && timer.firedAt() != null
                && timer.firedAt().isAfter(timer.heldSince())) {
            carried = carried.plus(Duration.between(timer.heldSince(), timer.firedAt()));
        }
        return carried;
    }

    /** Queues the attempt's message for the lead; returns why nothing was queued, or null. */
    private String send(
            UUID leadId,
            TimerRows.Timer timer,
            EngineEventRows.LeadRef lead,
            WorkflowGraph graph,
            ClientMessages.Message message) {
        if (message == null) return MESSAGE_MISSING;
        if (lead.conversationId() == null) return StepRunner.NO_CONVERSATION;
        ActionMode mode = ApprovalRules.mode(settings.approvalMode());
        ClientMessages.Result result = clients.queue(
                new ClientMessages.Send(
                        leadId,
                        lead.conversationId(),
                        timer.stageEntryId(),
                        null,
                        SEND_KEY_PREFIX + timer.id(),
                        mode,
                        // A follow-up's send never waits for review (section 9, step 3.7a).
                        ApprovalRules.forKind(ApprovalRules.FOLLOW_UP_SEND).in(mode),
                        timer.id()),
                message,
                ClientMessages.Choice.BY_WINDOW);
        return switch (result) {
            case ClientMessages.Refused refused -> refused.code();
            case ClientMessages.Queued queued -> null;
        };
    }

    /**
     * Schedules a step's timer (step 3.6c) of the step's type, under the step's send's key, due {@code delay} after
     * {@code start} and fired at the next time outside quiet hours; nothing when the step already has it (P1).
     */
    void scheduleStep(
            UUID leadId,
            UUID entry,
            String stepType,
            int stepIndex,
            String stepAction,
            String key,
            Instant start,
            Duration delay) {
        if (!STEP_TIMER_TYPES.contains(stepType)) throw new IllegalArgumentException("Not a step type with a timer");
        if (delay.isNegative()) throw new IllegalArgumentException("A step's delay is never negative");
        schedule(leadId, entry, stepType, key, 1, stepIndex, stepAction, start, delay);
    }

    /** Schedules a follow-up's firing: due its hours after the start, fired at the next time outside quiet hours. */
    private void schedule(UUID leadId, UUID entry, String keyBase, int attempt, Instant start, int hours) {
        schedule(leadId, entry, keyBase, attempt, start, hours, Duration.ZERO);
    }

    /** As above, due later by the time carried forward from attempts held across a pause (step 3.8c). */
    private void schedule(
            UUID leadId, UUID entry, String keyBase, int attempt, Instant start, int hours, Duration carried) {
        schedule(
                leadId,
                entry,
                FOLLOW_UP,
                keyBase + ":" + attempt,
                attempt,
                null,
                null,
                start,
                Duration.ofHours(hours).plus(carried));
    }

    private void schedule(
            UUID leadId,
            UUID entry,
            String type,
            String key,
            int attempt,
            Integer stepIndex,
            String stepAction,
            Instant start,
            Duration delay) {
        Instant due = start.plus(delay);
        QuietHours quiet = settings.quietHours();
        ZoneId zone = settings.timezone();
        Instant fire = quiet.nextAllowed(due, zone);
        UUID id = UUID.randomUUID();
        UUID job = FireTimer.jobIdFor(id, fire);
        boolean inserted = rows.insert(new TimerRows.NewTimer(
                id, leadId, entry, type, key, attempt, stepIndex, stepAction, null, null, start, due, fire, job));
        if (!inserted) return;
        jobs.schedule(job, fire, new FireTimer(TenantScope.require().tenantId(), id));
        log.info(
                "timer.scheduled lead_id={} timer_id={} type={} attempt={} fire_at={} delayed={}",
                leadId,
                id,
                type,
                attempt,
                fire,
                fire.isAfter(due));
    }

    private static String keyBase(UUID entry, String startedBy) {
        return FOLLOW_UP + ":" + Objects.requireNonNull(entry, "entry") + ":" + startedBy;
    }

    private static void logCancelled(UUID leadId, String reason, int cancelled) {
        if (cancelled > 0) log.info("timer.cancelled lead_id={} reason={} cancelled={}", leadId, reason, cancelled);
    }
}
