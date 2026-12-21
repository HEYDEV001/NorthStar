package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import com.northstar.ai.AiTurns;
import com.northstar.contacts.ContactMessages;
import com.northstar.contacts.ContactMessages.RecentMessage;
import com.northstar.tenancy.Languages;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.LeadQualification;
import com.northstar.workflow.LeadQualification.Qualification;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Puts a turn's request together (step 4.3b, workflow-spec.md section 11, How step 4.3b builds the prompt). The
 * instructions are the stage's reviewed file, untouched ({@link PromptFiles}); the tools are the guard's offer,
 * untouched; everything read here, the client's words and the business's alike, goes into the request's data and
 * nowhere else (W7).
 *
 * <p>Runs only as the system actor, in the lead's tenant, inside the caller's transaction (MANDATORY): its reads take
 * no lock, and the answer is checked again after the engine's locks ({@link AiTurns#check}). Never read: the client's
 * name and phone number, staff notes, the score, band and source, and anything of another lead. Logs carry the lead's
 * ID and a code only.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class TurnPrompts {

    private static final Logger log = LoggerFactory.getLogger(TurnPrompts.class);

    /** Why a turn is skipped: the AI may act in the stage, but it has no prompt yet. */
    static final String NO_PROMPT = "no_prompt";

    /** The most messages a turn is sent. */
    static final int MAX_MESSAGES = 20;

    /** The most text those messages hold together, in characters (Unicode code points); the newest is always sent. */
    static final int MAX_CONVERSATION = 20_000;

    private final PromptFiles prompts;
    private final FaqEntries faq;
    private final LeadQualification leads;
    private final ContactMessages messages;
    private final TenantSettings settings;
    private final Clock clock;

    @Autowired
    TurnPrompts(
            PromptFiles prompts,
            FaqEntries faq,
            LeadQualification leads,
            ContactMessages messages,
            TenantSettings settings) {
        this(prompts, faq, leads, messages, settings, Clock.systemUTC());
    }

    /** With the clock today's date is read from: for tests. */
    TurnPrompts(
            PromptFiles prompts,
            FaqEntries faq,
            LeadQualification leads,
            ContactMessages messages,
            TenantSettings settings,
            Clock clock) {
        this.prompts = prompts;
        this.faq = faq;
        this.leads = leads;
        this.messages = messages;
        this.settings = settings;
        this.clock = clock;
    }

    /** What putting a request together came to. */
    sealed interface Assembly {}

    /** The request, ready for {@link AiService#turn}. */
    record Ready(AiService.TurnRequest request) implements Assembly {

        Ready {
            Objects.requireNonNull(request, "request");
        }
    }

    /**
     * No turn, and no model call: {@value #NO_PROMPT}, or {@link AiTurns#NOT_FOUND} or
     * {@link AiTurns#VERSION_UNSUPPORTED} for a lead that changed since the guard.
     */
    record Skipped(String code) implements Assembly {

        Skipped {
            Objects.requireNonNull(code, "code");
        }
    }

    /**
     * The request for the lead's turn, from what the guard offered it.
     *
     * @param idempotencyKey the key of the action that makes the call
     * @throws IllegalStateException for any caller but the system actor
     */
    Assembly assemble(String idempotencyKey, UUID leadId, AiTurns.Offer offer) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(offer, "offer");
        if (!TenantScope.require().isSystem()) {
            throw new IllegalStateException("Only the system actor puts an AI turn together");
        }
        Optional<PromptFiles.Instructions> instructions = prompts.forStage(offer.stage());
        if (instructions.isEmpty()) return skipped(leadId, NO_PROMPT);
        Optional<Qualification> found = leads.read(leadId, offer.stage());
        if (found.isEmpty()) return skipped(leadId, AiTurns.NOT_FOUND);
        Qualification lead = found.get();
        if (!lead.versionSupported()) return skipped(leadId, AiTurns.VERSION_UNSUPPORTED);
        return new Ready(new AiService.TurnRequest(
                idempotencyKey,
                leadId,
                offer.stage(),
                instructions.get().version(),
                instructions.get().text(),
                data(leadId, offer, lead),
                offer.tools()));
    }

    private AiService.TurnData data(UUID leadId, AiTurns.Offer offer, Qualification lead) {
        ZoneId zone = settings.timezone();
        List<String> allowed = offer.fields() ? allowed(lead.settings().requiredFields()) : List.of();
        Map<String, JsonNode> known = offer.fields() ? known(lead) : Map.of();
        return new AiService.TurnData(
                clock.instant().atZone(zone).toLocalDate(),
                business(lead.settings()),
                faq.active(),
                known,
                lead.settings().requiredFields().stream()
                        .filter(allowed::contains)
                        .toList(),
                allowed.stream()
                        .map(name -> new AiService.AllowedField(
                                name, FieldRules.rule(name).orElseThrow().document()))
                        .toList(),
                conversation(messages, offer.conversationId(), leadId, lead.createdAt(), zone));
    }

    /**
     * The lead's fields that have a value, among those the AI may fill in: a turn's {@code known_fields}, and since step
     * 4.6b a score's.
     */
    static Map<String, JsonNode> known(Qualification lead) {
        Map<String, JsonNode> known = new LinkedHashMap<>();
        for (String name : allowed(lead.settings().requiredFields())) {
            JsonNode value = lead.fields().get(name);
            if (value != null) known.put(name, value);
        }
        return known;
    }

    /** The standard fields, then each requirement the step names; never a field the AI may not write. */
    private static List<String> allowed(List<String> required) {
        Set<String> names = new LinkedHashSet<>(FieldRules.STANDARD);
        required.stream().filter(FieldRules::isRequirement).forEach(names::add);
        return List.copyOf(names);
    }

    /**
     * The step's tone and language if set, else the business's; with no language at all, English ({@link Languages}).
     * Whether to reply in the client's language is the business's setting (step 4.5c, W5): the model is told, and finds
     * out itself which language the client writes in.
     */
    private AiService.Business business(LeadQualification.Settings step) {
        TenantSettings.BusinessVoice voice = settings.voice();
        return new AiService.Business(
                voice.name(),
                firstSet(step.tone(), voice.tone()),
                Languages.business(step.language(), voice.locale()),
                voice.replyInClientLanguage(),
                step.questions());
    }

    private static String firstSet(String first, String second) {
        if (first != null && !first.isBlank()) return first;
        return second != null && !second.isBlank() ? second : null;
    }

    /**
     * The latest messages that fit, oldest first: whole messages only, and always the newest. A turn's, and since step
     * 4.6b a score's; none for a lead with no conversation.
     */
    static List<AiService.ConversationMessage> conversation(
            ContactMessages messages, UUID conversation, UUID leadId, Instant since, ZoneId zone) {
        if (conversation == null) return List.of();
        List<AiService.ConversationMessage> kept = new ArrayList<>();
        int characters = 0;
        for (RecentMessage message : messages.recent(conversation, leadId, since, MAX_MESSAGES)) {
            String text = text(message);
            characters += text.codePointCount(0, text.length());
            if (!kept.isEmpty() && characters > MAX_CONVERSATION) break;
            kept.add(new AiService.ConversationMessage(
                    message.id(),
                    message.fromClient() ? AiService.Author.CLIENT : AiService.Author.BUSINESS,
                    message.at().atZone(zone).toOffsetDateTime(),
                    kind(message),
                    text));
        }
        return kept.reversed();
    }

    /**
     * What the model reads of a message (step 4.5b): a voice note's transcript, an image's caption, if any, with its
     * description on a new line, a pin's place, or the message's own text; empty when it has none.
     */
    private static String text(RecentMessage message) {
        String read = message.media() == null ? null : message.media().text();
        if (read == null) return message.text();
        return message.text().isBlank() ? read : message.text() + "\n" + read;
    }

    private static AiService.MessageKind kind(RecentMessage message) {
        return switch (message.type()) {
            case "text" -> AiService.MessageKind.TEXT;
            case "interactive" ->
                message.fromClient() ? AiService.MessageKind.BUTTON_REPLY : AiService.MessageKind.TEXT;
            case "audio" -> AiService.MessageKind.VOICE_NOTE;
            case "image" -> AiService.MessageKind.IMAGE;
            case "location" -> AiService.MessageKind.LOCATION;
            case "document" -> AiService.MessageKind.DOCUMENT;
            case "template" -> AiService.MessageKind.TEMPLATE;
            default -> AiService.MessageKind.OTHER;
        };
    }

    private static Skipped skipped(UUID leadId, String code) {
        log.info("ai.turn_skipped lead_id={} reason={}", leadId, code);
        return new Skipped(code);
    }
}
