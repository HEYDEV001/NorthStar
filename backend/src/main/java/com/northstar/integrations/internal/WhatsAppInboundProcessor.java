package com.northstar.integrations.internal;

import com.northstar.contacts.ContactConsent;
import com.northstar.contacts.ContactSource;
import com.northstar.contacts.InboundContacts;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.EngineEvents.LeadOutcome;
import com.northstar.workflow.LeadIntake;
import com.northstar.workflow.LeadIntake.OpenLead;
import com.northstar.workflow.LeadOrigin;
import com.northstar.workflow.OutboundCancellation;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Processes one stored WhatsApp webhook event (step 2.4b; integration-specs.md section 1, step 6), all inside the
 * caller's one transaction as the system actor in the event's tenant, so it is stored in full or not at all (P3):
 *
 * <ol>
 *   <li>lock the event row: one already processed is left alone (P1); a status row is handed to
 *       {@link WhatsAppStatusProcessor} (step 2.7) and an account-level change routed by WABA ID to
 *       {@link WhatsAppAccountUpdateProcessor} (step 2.8a) or, for a template, {@link WhatsAppTemplateUpdateProcessor}
 *       (step 2.8b), each of which does the rest for it; a row of any other kind
 *       but a message is closed as {@value #EVENT_UNSUPPORTED}, so the sweep never retries it forever;
 *   <li>read the message from the stored slice; an unusable one is closed with a fixed code and nothing else is
 *       written (P4);
 *   <li>a message already stored is a duplicate: the row is closed and nothing else is written (P1);
 *   <li>the contact, created if new and locked, so one contact's messages are processed one at a time (P3);
 *   <li>whether the message opts its sender out (step 2.5, W32), decided first, before anything hands the message on;
 *   <li>its source ({@code direct} until Phase 7), its open lead, its conversation (with the open lead's assignee if
 *       new), the conversation's last inbound time (and, unless the message is a reaction or a system message, the
 *       time the client last wrote, step 2.9b), and the message, which reopens a closed conversation and moves its
 *       latest activity (step 2.9a); a voice note or an image also queues its download (step 4.5a, W4);
 *   <li>for an opt-out: the contact opted out ({@code opt_out_at} the first time only), every action that could still
 *       message the contact cancelled, the open lead joined (never a new one opened, and its stage unchanged), and
 *       {@code optout.received} recorded instead of {@code message.received};
 *   <li>otherwise the lead: the open lead is joined, and linked to the conversation if it had none (W1); otherwise a
 *       new lead is opened in New on the tenant's published version with the conversation's assignee (W2, P3), unless
 *       the message is a reaction or system message, or no workflow is published ({@value #NO_PUBLISHED_WORKFLOW});
 *       then the engine event {@code message.received}, with IDs and codes only;
 *   <li>processed_at.
 * </ol>
 *
 * <p>Nothing here logs; the job logs the outcome, with IDs and codes only, after the commit.
 */
@Component
class WhatsAppInboundProcessor {

    static final String PROVIDER = WhatsAppWebhookIntake.PROVIDER;
    static final String STATUS_EVENT_PREFIX = "status:";
    static final String MESSAGE_EVENT_PREFIX = "message:";

    /** A stored row of a kind this job does not process (none is stored today); closed, never retried. */
    static final String EVENT_UNSUPPORTED = "event_unsupported";

    /** Processed in full, but no lead was opened because the tenant has no single published workflow. */
    static final String NO_PUBLISHED_WORKFLOW = "no_published_workflow";

    /** What processing one event did. */
    sealed interface Outcome {}

    /** The job's tenant has no such event: a bug, as the job exists only for its own row. */
    record Missing() implements Outcome {}

    record AlreadyProcessed() implements Outcome {}

    /** A delivery status, processed by {@link WhatsAppStatusProcessor} (step 2.7). */
    record StatusProcessed(WhatsAppStatusProcessor.Outcome outcome) implements Outcome {}

    /** An account-level change, processed by {@link WhatsAppAccountUpdateProcessor} (step 2.8a). */
    record AccountUpdateProcessed(WhatsAppAccountUpdateProcessor.Outcome outcome) implements Outcome {}

    /** A template change, processed by {@link WhatsAppTemplateUpdateProcessor} (step 2.8b). */
    record TemplateUpdateProcessed(WhatsAppTemplateUpdateProcessor.Outcome outcome) implements Outcome {}

    /** Closed for good with this fixed code; nothing else was written. */
    record Rejected(String errorCode) implements Outcome {}

    /** The message was already stored (by an earlier run); closed with nothing else written. */
    record DuplicateMessage() implements Outcome {}

    /**
     * Stored: the message, the lead it opened or joined (null for none), and whether it reopened its closed
     * conversation (step 2.9a).
     */
    record Stored(UUID messageId, UUID leadId, LeadOutcome lead, boolean noPublishedWorkflow, boolean reopened)
            implements Outcome {}

    /**
     * Stored as an opt-out (step 2.5): the message, the lead it joined (null for none), whether this was the contact's
     * first opt-out, how many of its actions were cancelled, and whether it reopened its closed conversation.
     */
    record OptedOut(
            UUID messageId,
            UUID contactId,
            UUID leadId,
            LeadOutcome lead,
            boolean firstOptOut,
            int cancelledActions,
            boolean reopened)
            implements Outcome {}

    private final WebhookEventProcessing rows;
    private final InboundContacts contacts;
    private final ContactConsent consent;
    private final LeadIntake leads;
    private final OutboundCancellation cancellation;
    private final EngineEvents events;
    private final WhatsAppStatusProcessor statuses;
    private final WhatsAppAccountUpdateProcessor accountUpdates;
    private final WhatsAppTemplateUpdateProcessor templateUpdates;
    private final WhatsAppMediaDownloads mediaDownloads;

    WhatsAppInboundProcessor(
            WebhookEventProcessing rows,
            InboundContacts contacts,
            ContactConsent consent,
            LeadIntake leads,
            OutboundCancellation cancellation,
            EngineEvents events,
            WhatsAppStatusProcessor statuses,
            WhatsAppAccountUpdateProcessor accountUpdates,
            WhatsAppTemplateUpdateProcessor templateUpdates,
            WhatsAppMediaDownloads mediaDownloads) {
        this.rows = rows;
        this.contacts = contacts;
        this.consent = consent;
        this.leads = leads;
        this.cancellation = cancellation;
        this.events = events;
        this.statuses = statuses;
        this.accountUpdates = accountUpdates;
        this.templateUpdates = templateUpdates;
        this.mediaDownloads = mediaDownloads;
    }

    /** Runs inside the caller's transaction. */
    Outcome process(UUID webhookEventId) {
        Optional<WebhookEventProcessing.Locked> locked = rows.lock(webhookEventId, PROVIDER);
        if (locked.isEmpty()) return new Missing();
        WebhookEventProcessing.Locked row = locked.get();
        if (row.processed()) return new AlreadyProcessed();
        if (row.providerEventId().startsWith(STATUS_EVENT_PREFIX)) {
            return new StatusProcessed(statuses.process(webhookEventId, row));
        }
        if (WhatsAppAccountUpdate.handles(row.providerEventId())) {
            return new AccountUpdateProcessed(accountUpdates.process(webhookEventId, row));
        }
        if (WhatsAppTemplateUpdate.handles(row.providerEventId())) {
            return new TemplateUpdateProcessed(templateUpdates.process(webhookEventId, row));
        }
        if (!row.providerEventId().startsWith(MESSAGE_EVENT_PREFIX)) {
            rows.finish(webhookEventId, EVENT_UNSUPPORTED);
            return new Rejected(EVENT_UNSUPPORTED);
        }

        WhatsAppInboundMessage message;
        switch (WhatsAppInboundMessage.parse(row.providerEventId(), row.payloadJson())) {
            case WhatsAppInboundMessage.Rejected rejected -> {
                rows.finish(webhookEventId, rejected.errorCode());
                return new Rejected(rejected.errorCode());
            }
            case WhatsAppInboundMessage.Usable usable -> message = usable.message();
        }
        if (contacts.hasInboundMessage(message.wamid())) {
            rows.finish(webhookEventId, null);
            return new DuplicateMessage();
        }

        UUID contact = contacts.lockContact(message.from(), message.profileName());
        // Opt-out first (W32), under the contact's lock; the message is still stored in its conversation as usual.
        boolean optOut = consent.isOptOutMessage(message.type(), message.body());
        contacts.recordSource(contact, ContactSource.DIRECT, message.sentAt());
        Optional<OpenLead> open = leads.findOpenLead(contact);
        InboundContacts.Conversation conversation = contacts.lockConversation(
                contact,
                message.phoneNumberId(),
                open.map(OpenLead::assignedMembershipId).orElse(null));
        contacts.recordInboundAt(conversation.id(), message.sentAt());
        // The client writing (step 2.9b): every message but a reaction or a system message, an opt-out included, which
        // opens nothing, as the staff reply exception needs a message newer than the latest opt-out.
        if (message.mayOpenLead()) contacts.recordContactMessageAt(conversation.id(), message.sentAt());
        InboundContacts.StoredInbound stored = contacts.storeInbound(conversation.id(), message.toStored());
        UUID messageId = stored.messageId();
        // A voice note or an image is downloaded and stored by its own action (step 4.5a, W4), lead or not.
        mediaDownloads.queue(messageId, message.type());
        if (optOut) {
            return optOut(webhookEventId, message, contact, conversation.id(), messageId, stored.reopened(), open);
        }

        UUID leadId = null;
        LeadOutcome lead = LeadOutcome.NONE;
        boolean noPublishedWorkflow = false;
        if (open.isPresent()) {
            leadId = leads.linkConversation(open.get(), conversation.id()).id();
            lead = LeadOutcome.JOINED;
        } else if (message.mayOpenLead()) {
            Optional<UUID> version = leads.publishedWorkflowVersion();
            if (version.isPresent()) {
                OpenLead opened = leads.open(new LeadIntake.NewLead(
                        contact,
                        conversation.id(),
                        version.get(),
                        LeadOrigin.DIRECT,
                        conversation.assignedMembershipId(),
                        messageId));
                leadId = opened.id();
                lead = opened.created() ? LeadOutcome.OPENED : LeadOutcome.JOINED;
            } else {
                noPublishedWorkflow = true;
            }
        }

        events.recordMessageReceived(new EngineEvents.MessageReceived(
                message.wamid(),
                leadId,
                lead,
                webhookEventId,
                contact,
                conversation.id(),
                messageId,
                message.type().code(),
                message.sentAt()));
        rows.finish(webhookEventId, noPublishedWorkflow ? NO_PUBLISHED_WORKFLOW : null);
        return new Stored(messageId, leadId, lead, noPublishedWorkflow, stored.reopened());
    }

    /**
     * The opt-out (W32), in the same transaction: the contact opted out, its actions that could still run cancelled,
     * the open lead joined if there is one (its stage is not changed, and no lead is opened), and the event.
     */
    private Outcome optOut(
            UUID webhookEventId,
            WhatsAppInboundMessage message,
            UUID contact,
            UUID conversationId,
            UUID messageId,
            boolean reopened,
            Optional<OpenLead> open) {
        boolean first = consent.recordOptOut(contact, message.sentAt());
        int cancelled = cancellation.cancelForOptedOutContact(contact);
        UUID leadId = null;
        LeadOutcome lead = LeadOutcome.NONE;
        if (open.isPresent()) {
            leadId = leads.linkConversation(open.get(), conversationId).id();
            lead = LeadOutcome.JOINED;
        }
        events.recordOptOutReceived(new EngineEvents.OptOutReceived(
                message.wamid(), leadId, lead, webhookEventId, contact, conversationId, messageId, message.sentAt()));
        rows.finish(webhookEventId, null);
        return new OptedOut(messageId, contact, leadId, lead, first, cancelled, reopened);
    }
}
