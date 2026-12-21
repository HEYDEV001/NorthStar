package com.northstar.integrations.internal;

import com.northstar.contacts.InboundMessageType;
import com.northstar.contacts.MessageMedia;
import com.northstar.storage.MediaStore;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionHandler;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRecipient;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.ClosedAction;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.FailureClass;
import com.northstar.workflow.RetryPolicy;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Downloads a client's voice note or image from Meta and stores it (step 4.5a, W4; integration-specs.md section 2, How
 * step 4.5a downloads and stores media), as the worker's system actor in the message's tenant. One attempt, in order:
 *
 * <ol>
 *   <li>the message: an inbound voice note or image of this tenant, else permanent {@value #NOT_DOWNLOADABLE}; one whose
 *       file is stored already succeeds at once and calls nothing (P1);
 *   <li>the media ID and the number it came to, from the stored webhook slice: gone is permanent
 *       {@value WhatsAppMediaSlices#MEDIA_EXPIRED}, unusable permanent {@code payload_invalid};
 *   <li>WhatsApp not connected, or its credential missing or unreadable: an auth pause, as for sends;
 *   <li>the media's details from Meta ({@link WhatsAppMediaReader}); then its type, which must be allowed for the kind
 *       ({@value #TYPE_NOT_ALLOWED}), and its size, which must be within the kind's cap ({@value #TOO_LARGE}), both
 *       permanent and decided before anything is downloaded;
 *   <li>the bytes, at most the cap; their SHA-256 against Meta's (retryable {@value #CHECKSUM_MISMATCH}) and their first
 *       bytes against the type (permanent {@value #CONTENT_MISMATCH});
 *   <li>the file stored through {@link MediaStore} at {@code <tenant>/media/<message ID>.<ext>}, the same object every
 *       time;
 *   <li>the message's path, type and size, set once, and in the same transaction the engine event
 *       {@code message.media} (step 4.5b), which starts the AI's turn; a final failure records it too ({@link #closed}).
 * </ol>
 *
 * <p>Retries as an AI call (workflow-spec.md section 10): 3 attempts, waiting 10 s then 60 s, as a turn waits on the
 * file (step 4.5b). Logs carry the action and message IDs, the kind, the size, the attempt, the class and the code;
 * never the token, Meta's media ID, the URL, the stored path, the bytes or Meta's type.
 */
@Component
class WhatsAppMediaDownloadHandler implements ActionHandler {

    private static final Logger log = LoggerFactory.getLogger(WhatsAppMediaDownloadHandler.class);

    static final String TYPE = "whatsapp.media_download";

    /** The folder of inbound media in the tenant's part of the bucket. */
    static final String FOLDER = "media";

    static final String PAYLOAD_MESSAGE_ID = "messageId";

    static final String NOT_DOWNLOADABLE = "media_not_downloadable";
    static final String TYPE_NOT_ALLOWED = "media_type_not_allowed";
    static final String TOO_LARGE = "media_too_large";
    static final String CHECKSUM_MISMATCH = "media_checksum_mismatch";
    static final String CONTENT_MISMATCH = "media_content_mismatch";

    /** As the AI call: a first try, then retries after 10 s and 60 s (3 attempts). */
    static final RetryPolicy RETRIES = RetryPolicy.of(Duration.ofSeconds(10), Duration.ofSeconds(60));

    /**
     * Under the 5-minute lease: Meta's details (20 seconds at most), the download (65) and the store (65) end well within
     * it.
     */
    static final Duration TIMEOUT = Duration.ofMinutes(3);

    private static final JsonMapper PAYLOAD_JSON = JsonMapper.builder().build();

    private final MessageMedia messages;
    private final WhatsAppMediaSlices slices;
    private final WhatsAppConnection connection;
    private final ObjectProvider<CredentialStore> credentials;
    private final WhatsAppMediaReader meta;
    private final MediaStore store;
    private final EngineEvents events;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readOnly;

    /** As for sends, the credential store exists only on the worker, and only the worker runs this handler. */
    WhatsAppMediaDownloadHandler(
            MessageMedia messages,
            WhatsAppMediaSlices slices,
            WhatsAppConnection connection,
            ObjectProvider<CredentialStore> credentials,
            WhatsAppMediaReader meta,
            MediaStore store,
            EngineEvents events,
            PlatformTransactionManager transactionManager) {
        this.messages = messages;
        this.slices = slices;
        this.connection = connection;
        this.credentials = credentials;
        this.meta = meta;
        this.store = store;
        this.events = events;
        this.transactions = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** A download messages nobody, so an opt-out never touches it, and a pause never holds it. */
    @Override
    public ActionRecipient recipient() {
        return ActionRecipient.NONE;
    }

    @Override
    public RetryPolicy retryPolicy() {
        return RETRIES;
    }

    @Override
    public Duration timeout() {
        return TIMEOUT;
    }

    /** The action's payload: the message's ID only. */
    static String payloadFor(UUID messageId) {
        return "{\"" + PAYLOAD_MESSAGE_ID + "\": \"" + messageId + "\"}";
    }

    /** What the download found before calling Meta. */
    private sealed interface Prepared {}

    private record Stop(ActionOutcome.Failed failure) implements Prepared {}

    private record AlreadyStored(MessageMedia.InboundMedia message) implements Prepared {}

    private record Ready(
            MessageMedia.InboundMedia message,
            WhatsAppMediaSlices.Reference reference,
            Optional<WhatsAppConnection.Current> connection)
            implements Prepared {}

    @Override
    public ActionOutcome execute(ActionRequest request) {
        UUID messageId = messageId(request.payloadJson());
        if (messageId == null) return failed(request, null, null, permanent(WhatsAppInboundMessage.PAYLOAD_INVALID));

        Prepared prepared = readOnly.execute(status -> prepare(messageId));
        Ready ready;
        switch (prepared) {
            case Stop stop -> {
                return failed(request, messageId, null, stop.failure());
            }
            case AlreadyStored already -> {
                InboundMessageType stored = already.message().type();
                // A file stored before step 4.5b has no event yet; recording one again changes nothing (P1).
                transactions.executeWithoutResult(
                        status -> mediaEnded(already.message(), EngineEvents.MediaOutcome.STORED));
                log.info(
                        "whatsapp.media.already_stored action_id={} message_id={} kind={}",
                        request.actionId(),
                        messageId,
                        stored.code());
                return ActionOutcome.succeeded(result(stored, null));
            }
            case Ready r -> ready = r;
        }
        InboundMessageType kind = ready.message().type();
        if (ready.connection().isEmpty() || !ready.connection().get().usable()) {
            return failed(request, messageId, kind, auth(WhatsAppSendHandler.INTEGRATION_NOT_CONNECTED));
        }

        CredentialStore credentialStore = credentials.getIfAvailable();
        if (credentialStore == null) throw new IllegalStateException("Business tokens are read only on the worker");
        Optional<Secret> token;
        try {
            token = credentialStore.read(ready.connection().get().credentialId());
        } catch (CredentialDecryptionException e) {
            // Its message names the credential and key IDs only; still, only the code is logged.
            transactions.executeWithoutResult(
                    status -> connection.recordFailure(WhatsAppSendHandler.CREDENTIAL_UNREADABLE, true));
            return failed(request, messageId, kind, auth(WhatsAppSendHandler.CREDENTIAL_UNREADABLE));
        }
        if (token.isEmpty()) {
            return failed(request, messageId, kind, auth(WhatsAppSendHandler.INTEGRATION_NOT_CONNECTED));
        }

        byte[] bytes;
        String type;
        try (Secret secret = token.get()) {
            WhatsAppMediaReader.Described described;
            switch (meta.details(ready.reference().mediaId(), ready.reference().phoneNumberId(), secret)) {
                case WhatsAppMediaReader.Failed failed -> {
                    return metaFailed(request, messageId, kind, failed.failure());
                }
                case WhatsAppMediaReader.Described d -> described = d;
            }
            Optional<String> allowed = WhatsAppMediaRules.allowedType(kind, described.mimeType());
            if (allowed.isEmpty()) return failed(request, messageId, kind, permanent(TYPE_NOT_ALLOWED));
            type = allowed.get();
            int cap = WhatsAppMediaRules.cap(kind);
            if (described.fileSize() != null && described.fileSize() > cap) {
                return failed(request, messageId, kind, permanent(TOO_LARGE));
            }
            switch (meta.download(described.url(), cap, secret)) {
                case WhatsAppMediaReader.Failed failed -> {
                    return metaFailed(request, messageId, kind, failed.failure());
                }
                case WhatsAppMediaReader.Downloaded downloaded -> bytes = downloaded.bytes();
            }
            // The reader stops at the cap; checked again here, so no adapter can store more.
            if (bytes.length > cap) return failed(request, messageId, kind, permanent(TOO_LARGE));
            String sha256 = WhatsAppMediaRules.checksumGiven(described.sha256())
                    ? described.sha256()
                    : ready.reference().webhookSha256();
            if (!WhatsAppMediaRules.checksumMatches(bytes, sha256)) {
                return failed(request, messageId, kind, retryable(CHECKSUM_MISMATCH));
            }
            if (!WhatsAppMediaRules.contentMatches(type, bytes)) {
                return failed(request, messageId, kind, permanent(CONTENT_MISMATCH));
            }
        }

        String name = messageId + "." + WhatsAppMediaRules.extension(kind, type);
        String path;
        switch (store.put(FOLDER, name, bytes, type)) {
            case MediaStore.Failed failed -> {
                return failed(
                        request,
                        messageId,
                        kind,
                        failed.retryable() ? retryable(failed.code()) : permanent(failed.code()));
            }
            case MediaStore.Stored stored -> path = stored.path();
        }

        int size = bytes.length;
        MessageMedia.Recorded recorded = transactions.execute(status -> {
            MessageMedia.Recorded done = messages.record(messageId, path, type, size);
            if (done != MessageMedia.Recorded.NOT_FOUND) mediaEnded(ready.message(), EngineEvents.MediaOutcome.STORED);
            connection.recordSuccess();
            return done;
        });
        log.info(
                "whatsapp.media.stored action_id={} message_id={} kind={} bytes={} attempt={} recorded={}",
                request.actionId(),
                messageId,
                kind.code(),
                size,
                request.attempt(),
                recorded == null ? "none" : recorded.name().toLowerCase(java.util.Locale.ROOT));
        return ActionOutcome.succeeded(result(kind, size));
    }

    /**
     * A download that failed for good (step 4.5b): the engine hears of it in the transaction that closes the action, so
     * the AI's turn goes ahead without the file. Only the system actor records engine events; a member closes no
     * download (it is no step's).
     */
    @Override
    public void closed(ClosedAction action) {
        UUID messageId = messageId(action.payloadJson());
        if (messageId == null) return;
        if (!TenantScope.require().isSystem()) {
            log.warn("whatsapp.media.end_not_recorded action_id={} message_id={}", action.actionId(), messageId);
            return;
        }
        messages.inbound(messageId)
                .filter(message -> WhatsAppMediaRules.downloads(message.type()))
                .ifPresent(message -> mediaEnded(message, EngineEvents.MediaOutcome.FAILED));
    }

    private void mediaEnded(MessageMedia.InboundMedia message, EngineEvents.MediaOutcome outcome) {
        events.recordMediaEnded(new EngineEvents.MediaEnded(
                message.providerMessageId(), message.id(), message.type().code(), outcome));
    }

    /** Reads the message and its slice, and the connection, in one read-only transaction. */
    private Prepared prepare(UUID messageId) {
        Optional<MessageMedia.InboundMedia> message = messages.inbound(messageId);
        if (message.isEmpty() || !WhatsAppMediaRules.downloads(message.get().type())) {
            return new Stop(permanent(NOT_DOWNLOADABLE));
        }
        InboundMessageType kind = message.get().type();
        if (message.get().stored()) return new AlreadyStored(message.get());
        return switch (slices.find(message.get().providerMessageId(), kind)) {
            case WhatsAppMediaSlices.Missing missing -> new Stop(permanent(missing.code()));
            case WhatsAppMediaSlices.Reference reference -> new Ready(message.get(), reference, connection.current());
        };
    }

    /**
     * A failed call to Meta: an auth failure sets the integration to error, as for sends; a retryable one is recorded as
     * its last error; a permanent one is about this file, not the connection, and records nothing there.
     */
    private ActionOutcome metaFailed(
            ActionRequest request, UUID messageId, InboundMessageType kind, ActionOutcome.Failed failure) {
        if (failure.failureClass() != FailureClass.PERMANENT) {
            boolean authFailure = failure.failureClass() == FailureClass.AUTH;
            transactions.executeWithoutResult(status -> connection.recordFailure(failure.code(), authFailure));
        }
        return failed(request, messageId, kind, failure);
    }

    private static ActionOutcome failed(
            ActionRequest request, UUID messageId, InboundMessageType kind, ActionOutcome.Failed failure) {
        log.warn(
                "whatsapp.media.failed action_id={} message_id={} kind={} attempt={} class={} code={}",
                request.actionId(),
                messageId == null ? "none" : messageId,
                kind == null ? "none" : kind.code(),
                request.attempt(),
                failure.failureClass().databaseValue(),
                failure.code());
        return failure;
    }

    /** The message's ID from the payload, or null if the payload has none. */
    static UUID messageId(String payloadJson) {
        try {
            JsonNode id = PAYLOAD_JSON.readTree(payloadJson).get(PAYLOAD_MESSAGE_ID);
            return id != null && id.isString() ? UUID.fromString(id.stringValue()) : null;
        } catch (JacksonException | IllegalArgumentException e) {
            return null;
        }
    }

    /** IDs and counts only: never the path or the type. */
    private static String result(InboundMessageType kind, Integer bytes) {
        return bytes == null
                ? "{\"kind\": \"" + kind.code() + "\", \"outcome\": \"already_stored\"}"
                : "{\"kind\": \"" + kind.code() + "\", \"outcome\": \"stored\", \"bytes\": " + bytes + "}";
    }

    private static ActionOutcome.Failed permanent(String code) {
        return new ActionOutcome.Failed(FailureClass.PERMANENT, code, null);
    }

    private static ActionOutcome.Failed retryable(String code) {
        return new ActionOutcome.Failed(FailureClass.RETRYABLE, code, null);
    }

    private static ActionOutcome.Failed auth(String code) {
        return new ActionOutcome.Failed(FailureClass.AUTH, code, null);
    }
}
