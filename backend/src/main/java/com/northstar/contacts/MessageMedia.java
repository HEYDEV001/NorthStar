package com.northstar.contacts;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * An inbound message's file (step 4.5a; integration-specs.md section 2, How step 4.5a downloads and stores media): the
 * media download reads the message, then records where its file is stored, its type and its size, once. Runs only
 * inside the caller's transaction, in the current tenant, as the system actor; another tenant's message is the same as
 * a missing one.
 */
public interface MessageMedia {

    /**
     * The inbound message, for its download: its stored type, WhatsApp's ID for it, and its stored file's path (null
     * when none is stored). Empty for an outbound message, or one the current tenant does not have.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Optional<InboundMedia> inbound(UUID messageId);

    /**
     * Sets the message's {@code media_path}, {@code media_mime_type} and {@code media_bytes} together, if it has none
     * yet: they are set once ({@code messages_set_once}). A message that already has a file, or had one that retention
     * removed, keeps what it has ({@link Recorded#ALREADY_RECORDED}, P1).
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Recorded record(UUID messageId, String path, String mimeType, int bytes);

    /** What {@link #record} did. */
    enum Recorded {
        RECORDED,
        ALREADY_RECORDED,
        NOT_FOUND
    }

    /** An inbound message as the download sees it. Its toString shows the type only. */
    record InboundMedia(UUID id, InboundMessageType type, String providerMessageId, String mediaPath) {

        public InboundMedia {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(providerMessageId, "providerMessageId");
        }

        public boolean stored() {
            return mediaPath != null;
        }

        @Override
        public String toString() {
            return "InboundMedia[type=" + type.code() + ", stored=" + stored() + "]";
        }
    }
}
