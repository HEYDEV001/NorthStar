package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import com.northstar.contacts.ContactMessages;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.LeadQualification;
import com.northstar.workflow.LeadStates;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Puts a score's request together (step 4.6b, workflow-spec.md section 11, How step 4.6b scores a lead): the reviewed
 * {@code scoring} prompt, untouched ({@link PromptFiles}), and the data: today's date in the business's timezone, the
 * business's name, the lead's fields and the conversation, as a turn reads them ({@link TurnPrompts}).
 *
 * <p>Runs only as the system actor, in the lead's tenant, inside the caller's transaction (MANDATORY); its reads take
 * no lock. Never read: the client's name and phone number, the source, staff notes, an earlier score or band, the FAQ,
 * and anything of another lead.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class ScorePrompts {

    private final PromptFiles prompts;
    private final LeadStates states;
    private final LeadQualification leads;
    private final ContactMessages messages;
    private final TenantSettings settings;
    private final Clock clock;

    @Autowired
    ScorePrompts(
            PromptFiles prompts,
            LeadStates states,
            LeadQualification leads,
            ContactMessages messages,
            TenantSettings settings) {
        this(prompts, states, leads, messages, settings, Clock.systemUTC());
    }

    /** With the clock today's date is read from: for tests. */
    ScorePrompts(
            PromptFiles prompts,
            LeadStates states,
            LeadQualification leads,
            ContactMessages messages,
            TenantSettings settings,
            Clock clock) {
        this.prompts = prompts;
        this.states = states;
        this.leads = leads;
        this.messages = messages;
        this.settings = settings;
        this.clock = clock;
    }

    /**
     * The request for the lead's score, or empty for no such lead in the business, or a deleted one.
     *
     * @param idempotencyKey the key of the action that makes the call
     * @throws IllegalStateException for any caller but the system actor
     */
    Optional<AiService.ScoreRequest> assemble(String idempotencyKey, UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        if (!TenantScope.require().isSystem()) {
            throw new IllegalStateException("Only the system actor puts a score together");
        }
        Optional<LeadStates.LeadState> state = states.read(leadId);
        if (state.isEmpty()) return Optional.empty();
        Optional<LeadQualification.Qualification> lead =
                leads.read(leadId, state.get().stage());
        if (lead.isEmpty()) return Optional.empty();
        ZoneId zone = settings.timezone();
        PromptFiles.Instructions instructions = prompts.scoring();
        return Optional.of(new AiService.ScoreRequest(
                idempotencyKey,
                leadId,
                instructions.version(),
                instructions.text(),
                new AiService.ScoreData(
                        clock.instant().atZone(zone).toLocalDate(),
                        settings.voice().name(),
                        TurnPrompts.known(lead.get()),
                        TurnPrompts.conversation(
                                messages,
                                state.get().conversationId(),
                                leadId,
                                lead.get().createdAt(),
                                zone))));
    }
}
