package com.northstar.ai.internal;

import com.northstar.ai.MediaUnderstanding;
import com.northstar.contacts.ContactMessages;
import com.northstar.contacts.ContactMessages.RecentMessage;
import com.northstar.contacts.MediaTexts;
import com.northstar.storage.MediaStore;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.FailureClass;
import com.northstar.workflow.LeadConversations;
import com.northstar.workflow.LeadQualification;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A turn's voice notes and images (step 4.5b, W4; workflow-spec.md section 11, How step 4.5b answers voice notes, images
 * and locations): which of the messages it would be sent are still downloading, and reading those not read yet through
 * {@link MediaUnderstanding}, each result saved once ({@link MediaTexts}) so a turn tried again reads nothing twice.
 *
 * <p>Runs only as the system actor, in the lead's tenant. Logs carry IDs, the kind, the attempt and codes only: never a
 * path, a file, a transcript or a description.
 */
@Component
class TurnMedia {

    private static final Logger log = LoggerFactory.getLogger(TurnMedia.class);

    /** Why media the provider read has no text: a voice note with no words, say. */
    static final String NO_TEXT = "no_text";

    private static final String AUDIO = "audio";

    private final ContactMessages messages;
    private final LeadQualification leads;
    private final EngineEvents events;
    private final LeadConversations conversations;
    private final MediaTexts texts;
    private final MediaStore store;
    private final MediaUnderstanding understanding;
    private final TransactionTemplate transactions;

    TurnMedia(
            ContactMessages messages,
            LeadQualification leads,
            EngineEvents events,
            LeadConversations conversations,
            MediaTexts texts,
            MediaStore store,
            MediaUnderstanding understanding,
            PlatformTransactionManager transactionManager) {
        this.messages = messages;
        this.leads = leads;
        this.events = events;
        this.conversations = conversations;
        this.texts = texts;
        this.store = store;
        this.understanding = understanding;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * The client's voice notes and images among the messages a turn of this lead would be sent, oldest first. Inside the
     * caller's transaction.
     */
    List<RecentMessage> sent(UUID leadId, String stage, UUID conversationId) {
        return leads.read(leadId, stage)
                .map(lead ->
                        messages.recent(conversationId, leadId, lead.createdAt(), TurnPrompts.MAX_MESSAGES).stream()
                                .filter(message -> message.media() != null)
                                .toList()
                                .reversed())
                .orElse(List.of());
    }

    /** Whether any of them is still downloading. Inside the caller's transaction. */
    boolean pending(List<RecentMessage> media) {
        return events.mediaPending(media.stream().map(RecentMessage::id).toList());
    }

    /** Those with a file that has not been read yet. */
    static List<RecentMessage> unread(List<RecentMessage> media) {
        return media.stream()
                .filter(message -> !message.media().read() && message.media().path() != null)
                .toList();
    }

    /**
     * Reads these files, oldest first, outside any transaction, and saves each result under the contact's and the
     * conversation's locks before the next. A failure that will not go away is saved as the reason there is no text, and
     * so is a retryable one on the turn's last attempt: the AI then asks the client to type.
     *
     * @return the retryable failure that stops this attempt of the turn, or empty when every file was read or given up
     */
    Optional<ActionOutcome.Failed> read(
            ActionRequest request, UUID contactId, UUID conversationId, List<RecentMessage> unread) {
        if (!TenantScope.require().isSystem()) throw new IllegalStateException("Only the worker reads media");
        boolean lastAttempt = request.attempt() >= AiTurnHandler.RETRY_POLICY.maxAttempts();
        for (RecentMessage message : unread) {
            MediaUnderstanding.Result result = read(message);
            if (result instanceof MediaUnderstanding.Failed failed) {
                ActionOutcome.Failed failure = failed.failure();
                boolean retry = failure.failureClass() == FailureClass.RETRYABLE && !lastAttempt;
                log.warn(
                        "ai.media_not_read action_id={} message_id={} kind={} attempt={} class={} code={} retried={}",
                        request.actionId(),
                        message.id(),
                        message.type(),
                        request.attempt(),
                        failure.failureClass().databaseValue(),
                        failure.code(),
                        retry);
                if (retry) return Optional.of(failure);
                save(contactId, conversationId, () -> texts.saveReason(message.id(), failure.code()));
                continue;
            }
            MediaUnderstanding.Understood understood = (MediaUnderstanding.Understood) result;
            String text = usable(understood.text());
            save(contactId, conversationId, () -> {
                if (text.isEmpty()) texts.saveReason(message.id(), NO_TEXT);
                else texts.saveText(message.id(), text, understood.model());
            });
            log.info(
                    "ai.media_read action_id={} message_id={} kind={} attempt={} text={}",
                    request.actionId(),
                    message.id(),
                    message.type(),
                    request.attempt(),
                    !text.isEmpty());
        }
        return Optional.empty();
    }

    private MediaUnderstanding.Result read(RecentMessage message) {
        return switch (store.read(message.media().path())) {
            case MediaStore.Failed failed ->
                new MediaUnderstanding.Failed((ActionOutcome.Failed)
                        (failed.retryable()
                                ? ActionOutcome.retryable(failed.code())
                                : ActionOutcome.permanent(failed.code())));
            case MediaStore.Found found -> {
                String key = "ai.media:" + message.id();
                yield AUDIO.equals(message.type())
                        ? understanding.transcribe(
                                new MediaUnderstanding.Audio(message.id(), key, found.bytes(), found.contentType()))
                        : understanding.describe(
                                new MediaUnderstanding.Image(message.id(), key, found.bytes(), found.contentType()));
            }
        };
    }

    /** In section 6's order: the contact (shared), then the conversation. */
    private void save(UUID contactId, UUID conversationId, Runnable saving) {
        transactions.executeWithoutResult(status -> {
            conversations.lock(contactId, conversationId);
            saving.run();
        });
    }

    /** What is stored: no NUL (PostgreSQL holds none), no space at either end, and at most the backstop's length. */
    private static String usable(String text) {
        String clean = text.replace("\u0000", "").strip();
        if (clean.codePointCount(0, clean.length()) <= MediaTexts.MAX_TEXT) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, MediaTexts.MAX_TEXT))
                .strip();
    }
}
