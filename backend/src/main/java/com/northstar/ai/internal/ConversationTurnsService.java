package com.northstar.ai.internal;

import com.northstar.contacts.ContactMessages;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.Actions;
import com.northstar.workflow.ApprovalRules;
import com.northstar.workflow.ConversationTurns;
import com.northstar.workflow.LeadStates;
import com.northstar.workflow.NewAction;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link ConversationTurns} (step 4.4c, workflow-spec.md section 11, How step 4.4c runs the conversation): one
 * {@value AiTurnHandler#TYPE} action per client message, keyed by the stage entry and the message (P1), to start
 * {@link #QUICK_MESSAGES} after the client's latest text or button reply, or {@link #STAFF_WAIT} after a staff
 * member's latest message when that is later. Its payload names the lead, the stage entry, the message and that staff
 * message (IDs only), which the turn reads again when it runs ({@link AiTurnHandler}).
 *
 * <p>Runs inside the engine's transaction (MANDATORY), as the system actor, under its locks. Logs carry IDs only.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class ConversationTurnsService implements ConversationTurns {

    private static final Logger log = LoggerFactory.getLogger(ConversationTurnsService.class);

    /** The wait after the client's latest message, so one reply answers several quick ones. */
    static final Duration QUICK_MESSAGES = Duration.ofSeconds(8);

    /** The wait after a staff member's latest message, so the AI never talks over a person (step 2.9's rule). */
    static final Duration STAFF_WAIT = Duration.ofMinutes(30);

    private final Actions actions;
    private final ContactMessages messages;
    private final LeadStates leads;
    private final TenantSettings settings;
    private final Clock clock;

    @Autowired
    ConversationTurnsService(Actions actions, ContactMessages messages, LeadStates leads, TenantSettings settings) {
        this(actions, messages, leads, settings, Clock.systemUTC());
    }

    /** With the clock a turn with no stored message counts from: for tests. */
    ConversationTurnsService(
            Actions actions, ContactMessages messages, LeadStates leads, TenantSettings settings, Clock clock) {
        this.actions = actions;
        this.messages = messages;
        this.leads = leads;
        this.settings = settings;
        this.clock = clock;
    }

    @Override
    public void clientMessage(ClientMessage message) {
        Objects.requireNonNull(message, "message");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the engine starts an AI turn");
        // Read under the engine's locks: the lead as this event left it, in the stage entry the engine names.
        LeadStates.LeadState lead = leads.read(message.leadId()).orElse(null);
        if (lead == null || !message.stageEntryId().equals(lead.stageEntryId())) {
            log.warn("ai.turn_not_queued lead_id={} message_id={}", message.leadId(), message.messageId());
            return;
        }
        ContactMessages.Activity activity = messages.activity(message.conversationId());
        Instant start = startAt(activity);
        AiTurnHandler.Payload payload = new AiTurnHandler.Payload(
                message.leadId(),
                message.stageEntryId(),
                lead.stageEnteredAt(),
                message.messageId(),
                activity.staffMessageId());
        Actions.Created created = actions.create(new NewAction(
                AiTurnHandler.TYPE,
                AiTurnHandler.keyFor(message.stageEntryId(), message.messageId()),
                ApprovalRules.mode(settings.approvalMode()),
                ActionApproval.NONE,
                payload.json(),
                message.leadId(),
                message.stageEntryId(),
                null,
                null,
                null,
                start));
        log.info(
                "ai.turn_queued lead_id={} action_id={} message_id={} start_at={} created={}",
                message.leadId(),
                created.action().id(),
                message.messageId(),
                start,
                created.created());
    }

    /**
     * When the turn starts: 8 seconds after the client's latest text or button reply (now, if none is stored), or 30
     * minutes after a staff member's latest message when that is later.
     */
    private Instant startAt(ContactMessages.Activity activity) {
        Instant client = activity.clientMessageAt() != null ? activity.clientMessageAt() : clock.instant();
        Instant start = client.plus(QUICK_MESSAGES);
        if (activity.staffMessageAt() != null) {
            Instant afterStaff = activity.staffMessageAt().plus(STAFF_WAIT);
            if (afterStaff.isAfter(start)) start = afterStaff;
        }
        return start;
    }
}
