package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.QuietHours;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.OutboundCancellation;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * A lead's timers (step 3.6a, workflow-spec.md section 8), as the engine schedules, cancels and acts on them, inside its
 * transaction for the lead, as the system actor, after the lead in the lock order.
 *
 * <p>A stage's follow-up starts when the lead enters the stage (the first time the engine runs that stage entry with
 * automation running) and starts again after each message the client sends while the lead stays there; attempt n fires
 * {@code after_hours[n]} hours after that start, moved past the business's quiet hours in its timezone (P22). Each is a
 * {@code timers} row, keyed so it is scheduled once (P1), and a JobRunr job ({@link FireTimer}) created after the
 * commit. An attempt sends the follow-up's own message: format v1 has none, so nothing is sent and the attempt is done
 * as {@value #MESSAGE_MISSING}, on the timeline. Logs carry IDs, types and codes only.
 */
@Component
class StageTimers {

    private static final Logger log = LoggerFactory.getLogger(StageTimers.class);

    static final String FOLLOW_UP = ConfigFormatV1.FOLLOW_UP;

    /** The timer types that message the client, which an opt-out and a take over cancel. */
    static final List<String> CLIENT_FACING = List.of(FOLLOW_UP);

    /** Why a timer was cancelled, or done without a send: fixed codes. */
    static final String STAGE_CHANGED = "stage_changed";

    static final String CLIENT_REPLIED = "client_replied";
    static final String CONTACT_OPTED_OUT = OutboundCancellation.CONTACT_OPTED_OUT;
    static final String TAKEN_OVER = "taken_over";
    static final String AUTOMATION_PAUSED = "automation_paused";
    static final String STALE_ENTRY = "stale_entry";
    static final String MESSAGE_MISSING = "message_missing";

    /** What a follow-up's key names as its start: the stage entry's own sequence, or a client message's event. */
    private static final String ENTRY = "entry";

    private final TimerRows rows;
    private final TenantSettings settings;
    private final Jobs jobs;

    StageTimers(TimerRows rows, TenantSettings settings, Jobs jobs) {
        this.rows = rows;
        this.settings = settings;
        this.jobs = jobs;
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
        schedule(leadId, entry, keyBase(entry, ENTRY), 1, start, followUp.get());
    }

    /** Starts the stage entry's follow-up again from a client's message, which cancelled the one before. */
    void restartAfterReply(
            UUID leadId, EngineEventRows.LeadRef lead, WorkflowGraph graph, UUID messageEventId, Instant start) {
        UUID entry = lead.stageEntryId();
        if (entry == null) return;
        Optional<WorkflowGraph.FollowUp> followUp = graph.followUp(lead.stage());
        if (followUp.isEmpty()) return;
        schedule(leadId, entry, keyBase(entry, messageEventId.toString()), 1, start, followUp.get());
    }

    /** A stage change: cancels the lead's timers of every stage entry but its current one. */
    void cancelOutsideEntry(UUID leadId, UUID currentEntry) {
        logCancelled(leadId, STAGE_CHANGED, rows.cancelOutsideEntry(leadId, currentEntry, STAGE_CHANGED));
    }

    /** A message from the client: cancels the lead's follow-ups. */
    void cancelFollowUps(UUID leadId) {
        logCancelled(leadId, CLIENT_REPLIED, rows.cancelOfTypes(leadId, List.of(FOLLOW_UP), CLIENT_REPLIED));
    }

    /** An opt-out or a take over: cancels the lead's timers that message the client. */
    void cancelClientFacing(UUID leadId, String reason) {
        logCancelled(leadId, reason, rows.cancelOfTypes(leadId, CLIENT_FACING, reason));
    }

    /** Cancels one timer whose event the engine will not act on (stale, or fired while automation is paused). */
    void cancel(UUID leadId, UUID timerId, String reason) {
        if (rows.cancel(timerId, reason)) logCancelled(leadId, reason, 1);
    }

    /**
     * Does a fired timer's work for the lead as it now is: when it is still fired and of the lead's current stage
     * entry. A follow-up attempt sends nothing yet (no message, {@value #MESSAGE_MISSING}), writes its timeline row and
     * schedules the next attempt, if any.
     */
    void fired(UUID leadId, UUID timerId, EngineEventRows.LeadRef lead, WorkflowGraph graph, UUID eventId) {
        TimerRows.Timer timer =
                rows.lock(timerId).orElseThrow(() -> new IllegalStateException("A fired timer is gone"));
        if (!TimerRows.FIRED.equals(timer.status())) return;
        if (!timer.stageEntryId().equals(lead.stageEntryId())) {
            cancel(leadId, timerId, STALE_ENTRY);
            return;
        }
        if (!FOLLOW_UP.equals(timer.type())) throw new IllegalStateException("A timer type with no work");
        rows.finish(timerId, MESSAGE_MISSING);
        rows.timeline(lead.contactId(), timer, lead.stage(), MESSAGE_MISSING, eventId);
        log.info(
                "timer.done lead_id={} timer_id={} type={} attempt={} reason={}",
                leadId,
                timerId,
                timer.type(),
                timer.attempt(),
                MESSAGE_MISSING);
        Optional<WorkflowGraph.FollowUp> followUp = graph.followUp(lead.stage());
        if (followUp.isPresent() && timer.attempt() < followUp.get().maxAttempts()) {
            String base = timer.key().substring(0, timer.key().lastIndexOf(':'));
            schedule(leadId, timer.stageEntryId(), base, timer.attempt() + 1, timer.startedAt(), followUp.get());
        }
    }

    /** Schedules a follow-up's attempt: due its hours after the start, fired at the next time outside quiet hours. */
    private void schedule(
            UUID leadId, UUID entry, String keyBase, int attempt, Instant start, WorkflowGraph.FollowUp followUp) {
        Instant due = start.plus(Duration.ofHours(followUp.hoursOf(attempt)));
        QuietHours quiet = settings.quietHours();
        ZoneId zone = settings.timezone();
        Instant fire = quiet.nextAllowed(due, zone);
        UUID id = UUID.randomUUID();
        UUID job = FireTimer.jobIdFor(id, fire);
        boolean inserted = rows.insert(new TimerRows.NewTimer(
                id, leadId, entry, FOLLOW_UP, keyBase + ":" + attempt, attempt, start, due, fire, job));
        if (!inserted) return;
        jobs.schedule(job, fire, new FireTimer(TenantScope.require().tenantId(), id));
        log.info(
                "timer.scheduled lead_id={} timer_id={} type={} attempt={} fire_at={} delayed={}",
                leadId,
                id,
                FOLLOW_UP,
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
