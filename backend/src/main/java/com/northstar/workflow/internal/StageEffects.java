package com.northstar.workflow.internal;

import static com.northstar.workflow.internal.ConfigFormatV1.NEEDS_HUMAN;

import com.northstar.workflow.LeadConversations;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * What entering or leaving a side stage does (step 3.5a, workflow-spec.md section 3), when the engine processes the
 * move: at once for its own moves, and from the {@code staff.action} event for a member's. Entering Needs Human sets the
 * conversation's inbox flag and pauses its automation; leaving it clears the flag and resumes automation unless a member
 * has the conversation taken over. A lead with no conversation has nothing to flag. Entering Junk, Lost or Cancelled
 * cancels the lead's actions that would still message the client, and since step 3.9b its open tasks (each with
 * a {@code task} timeline row); entering Completed does neither.
 *
 * <p>Each effect is checked against the lead as it now is, so a member's move processed after a later move changes
 * nothing that move did not leave in place. Logs carry IDs and stage keys only.
 */
@Component
class StageEffects {

    private static final Logger log = LoggerFactory.getLogger(StageEffects.class);

    /** The closing stages whose entry cancels the lead's sends to the client; Completed's does not. */
    static final Set<String> CANCELS_CLIENT_SENDS =
            Set.of(ConfigFormatV1.JUNK, ConfigFormatV1.LOST, ConfigFormatV1.CANCELLED);

    /** The cancel reason of a closing lead's open tasks (step 3.9b), as of its client sends. */
    static final String LEAD_CLOSED = LeadActionCancellation.LEAD_CLOSED;

    private final LeadConversations conversations;
    private final LeadActionCancellation cancellation;
    private final TaskRows tasks;
    private final TaskOverdue overdue;

    StageEffects(
            LeadConversations conversations, LeadActionCancellation cancellation, TaskRows tasks, TaskOverdue overdue) {
        this.conversations = conversations;
        this.cancellation = cancellation;
        this.tasks = tasks;
        this.overdue = overdue;
    }

    /** The lead moved from {@code from} to {@code to} and is now as {@code now} says. */
    void afterMove(UUID leadId, String from, String to, EngineEventRows.LeadRef now) {
        UUID conversation = now.conversationId();
        if (NEEDS_HUMAN.equals(from) && !NEEDS_HUMAN.equals(now.stage()) && conversation != null) {
            conversations.leaveNeedsHuman(conversation);
            log.info("lead.needs_human_left lead_id={} conversation_id={}", leadId, conversation);
        }
        if (NEEDS_HUMAN.equals(to) && NEEDS_HUMAN.equals(now.stage()) && conversation != null) {
            conversations.enterNeedsHuman(conversation);
            log.info("lead.needs_human_entered lead_id={} conversation_id={}", leadId, conversation);
        }
        // Junk, Lost and Cancelled only: a completed lead's last sends still go out (section 3, corrected in 3.6a).
        if (CANCELS_CLIENT_SENDS.contains(to) && to.equals(now.stage())) {
            // Its open tasks first (step 3.9b): they come before its actions in the lock order (section 6).
            List<TaskRows.Cancelled> tasksCancelled = tasks.cancelOpenOf(leadId, LEAD_CLOSED);
            for (TaskRows.Cancelled task : tasksCancelled) {
                tasks.timeline(
                        leadId,
                        now.contactId(),
                        task.id(),
                        StageChanges.Actor.of("system"),
                        TaskRows.CANCELLED,
                        task.ownerMembershipId(),
                        null,
                        LEAD_CLOSED);
            }
            // Their overdue timers next (step 3.9c): timers come after tasks.
            overdue.cancel(tasksCancelled.stream().map(TaskRows.Cancelled::id).toList());
            if (!tasksCancelled.isEmpty()) {
                log.info(
                        "lead.closed_tasks_cancelled lead_id={} stage={} cancelled={}",
                        leadId,
                        to,
                        tasksCancelled.size());
            }
            int cancelled = cancellation.cancelForClosedLead(leadId);
            if (cancelled > 0) {
                log.info("lead.closed_actions_cancelled lead_id={} stage={} cancelled={}", leadId, to, cancelled);
            }
        }
    }
}
