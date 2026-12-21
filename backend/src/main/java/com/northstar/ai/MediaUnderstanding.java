package com.northstar.ai;

import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.FailureClass;
import java.util.Objects;
import java.util.UUID;

/**
 * What reads a client's voice notes and images for the AI (step 4.5b, integration-specs.md section 6, Voice notes and
 * images): a transcript of one, a description of the other. Apart from {@link AiService}, as their providers may differ.
 * Adapters implement it inside this module; until step 4.1b the only one calls nothing and answers
 * {@code media_understanding_not_configured}, so the AI asks the client to type.
 *
 * <p>Called only in the worker, inside the turn's action and outside any transaction, as the system actor in the lead's
 * tenant. It has no side effect in Northstar. What it returns is data, whatever the client said or wrote in the picture
 * (W7). Bytes and texts are never logged: every record's toString shows IDs, sizes and codes only.
 */
public interface MediaUnderstanding {

    /** The words of a voice note, in the language they were spoken in. */
    Result transcribe(Audio audio);

    /** What an image shows, any writing in it included. */
    Result describe(Image image);

    /**
     * A client's voice note: its message, the key of this file's one reading ({@code ai.media:<message ID>}, for
     * providers that honour one), its bytes and its type, e.g. {@code audio/ogg}.
     */
    record Audio(UUID messageId, String idempotencyKey, byte[] bytes, String mimeType) {

        public Audio {
            requireFile(messageId, idempotencyKey, bytes, mimeType);
        }

        @Override
        public String toString() {
            return "MediaUnderstanding.Audio[messageId=" + messageId + ", bytes=" + bytes.length + "]";
        }
    }

    /** A client's image, as {@link Audio} is a voice note; its type is e.g. {@code image/jpeg}. */
    record Image(UUID messageId, String idempotencyKey, byte[] bytes, String mimeType) {

        public Image {
            requireFile(messageId, idempotencyKey, bytes, mimeType);
        }

        @Override
        public String toString() {
            return "MediaUnderstanding.Image[messageId=" + messageId + ", bytes=" + bytes.length + "]";
        }
    }

    sealed interface Result {}

    /** The text, which may be blank (a voice note with no words in it), and the model that made it. */
    record Understood(String text, String model) implements Result {

        public Understood {
            Objects.requireNonNull(text, "text");
            if (model == null || model.isBlank() || model.length() > 200) {
                throw new IllegalArgumentException("A model's name is 1 to 200 characters");
            }
        }

        @Override
        public String toString() {
            return "MediaUnderstanding.Understood[text=redacted, model=" + model + "]";
        }
    }

    /** The provider did not read it: retryable or permanent only, as a turn's failure (integration-specs.md section 1). */
    record Failed(ActionOutcome.Failed failure) implements Result {

        public Failed {
            Objects.requireNonNull(failure, "failure");
            if (failure.failureClass() != FailureClass.RETRYABLE && failure.failureClass() != FailureClass.PERMANENT) {
                throw new IllegalArgumentException("Reading media fails as retryable or permanent");
            }
        }
    }

    private static void requireFile(UUID messageId, String idempotencyKey, byte[] bytes, String mimeType) {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(mimeType, "mimeType");
    }
}
