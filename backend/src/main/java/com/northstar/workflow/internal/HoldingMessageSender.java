package com.northstar.workflow.internal;

import com.northstar.tenancy.Languages;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ApprovalRules;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.ContactFacts;
import com.northstar.workflow.HoldingMessages;
import com.northstar.workflow.LeadQualification;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Queues the client's holding message when the AI hands their lead to a person (step 4.7, W8, workflow-spec.md section
 * 11, How step 4.7 sends the holding message). The engine calls it while it processes an {@code ai.escalation} that
 * moved the lead into Needs Human, after the move and before Needs Human's effects pause the conversation (queueing
 * refuses automated sends to a paused one), as the system actor, under the engine's locks (the contact shared, the
 * conversation, the lead).
 *
 * <p>One per hand-over: its key names the Needs Human stage entry, so processing the event again queues nothing more
 * (P1). Not queued for a contact who has opted out, or outside the 24-hour window (text only, never a template). It is
 * from the system, names the lead and its Needs Human entry, has no step, and never waits for review. Logs carry IDs and
 * codes only, never the text.
 */
@Component
class HoldingMessageSender {

    private static final Logger log = LoggerFactory.getLogger(HoldingMessageSender.class);

    /** The outcome logged when the message was queued (or found already queued under its key). */
    static final String QUEUED = "queued";

    /** Not queued: the contact has opted out (W32). */
    static final String CONTACT_OPTED_OUT = "contact_opted_out";

    /** Not queued: the lead has no conversation to send in. */
    static final String NO_CONVERSATION = "no_conversation";

    private final ClientMessages clients;
    private final ContactFacts contacts;
    private final LeadQualification qualification;
    private final TenantSettings settings;

    HoldingMessageSender(
            ClientMessages clients, ContactFacts contacts, LeadQualification qualification, TenantSettings settings) {
        this.clients = clients;
        this.contacts = contacts;
        this.qualification = qualification;
        this.settings = settings;
    }

    /** The send's idempotency key for a hand-over into this Needs Human stage entry. */
    static String key(UUID needsHumanEntry) {
        return HoldingMessages.KEY_PREFIX + Objects.requireNonNull(needsHumanEntry, "needsHumanEntry");
    }

    /**
     * Queues the holding message for a lead the engine has just moved into Needs Human for the AI's hand-over:
     * {@code from} is the stage it left (whose {@code qualify} step's language applies), {@code now} the lead as it is
     * now. Returns the outcome: {@value #QUEUED} or the code it was not queued for.
     */
    String queue(UUID leadId, String from, EngineEventRows.LeadRef now) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(now, "now");
        if (!ConfigFormatV1.NEEDS_HUMAN.equals(now.stage()) || now.stageEntryId() == null) {
            throw new IllegalStateException("A holding message is queued only for a lead just moved into Needs Human");
        }
        String outcome;
        UUID actionId = null;
        if (now.conversationId() == null) {
            outcome = NO_CONVERSATION;
        } else if (contacts.optedOut(now.contactId())) {
            outcome = CONTACT_OPTED_OUT;
        } else {
            ClientMessages.Result result = clients.queue(
                    new ClientMessages.Send(
                            leadId,
                            now.conversationId(),
                            now.stageEntryId(),
                            null,
                            key(now.stageEntryId()),
                            ApprovalRules.mode(settings.approvalMode()),
                            ActionApproval.NONE),
                    new ClientMessages.Message(text(leadId, from, now.conversationId()), null),
                    ClientMessages.Choice.TEXT_IN_WINDOW);
            switch (result) {
                case ClientMessages.Queued queued -> {
                    outcome = QUEUED;
                    actionId = queued.action().id();
                }
                case ClientMessages.Refused refused -> outcome = refused.code();
            }
        }
        log.info(
                "engine.holding_message lead_id={} stage_entry_id={} outcome={} action_id={}",
                leadId,
                now.stageEntryId(),
                outcome,
                actionId);
        return outcome;
    }

    /**
     * Hindi when the business replies in the client's language and their latest text is in Devanagari (step 4.5c, W5);
     * else the text for the business's language: the {@code qualify} step's in the stage the lead left, else its locale.
     */
    private String text(UUID leadId, String from, UUID conversationId) {
        TenantSettings.BusinessVoice voice = settings.voice();
        if (voice.replyInClientLanguage() && contacts.latestTextInDevanagari(conversationId)) {
            return HoldingMessages.HINDI;
        }
        String step = from == null
                ? null
                : qualification
                        .read(leadId, from)
                        .map(found -> found.settings().language())
                        .orElse(null);
        return HoldingMessages.text(Languages.business(step, voice.locale()));
    }
}
