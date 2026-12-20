package com.northstar.integrations.internal;

import com.northstar.workflow.ActionOutcome;
import java.util.Objects;

/**
 * Fetches a client's voice note or image from Meta (step 4.5a; integration-specs.md section 2, How step 4.5a downloads
 * and stores media): the provider adapter behind the {@code whatsapp.media_download} handler; nothing else calls it.
 * Tests use a fake; {@link CloudApiWhatsAppMediaReader} calls the Graph API.
 *
 * <p>Two reads, each safe to repeat: the media's details, with a URL Meta honours for 5 minutes, then its bytes. Answers
 * are already classified retryable, permanent or auth. Nothing logs the token, the media ID, the URL or the bytes.
 */
interface WhatsAppMediaReader {

    /** The media's details, for the number it came to. */
    Details details(String mediaId, String phoneNumberId, Secret businessToken);

    /** The file at the URL {@link #details} gave, at most {@code cap} bytes. */
    Download download(String url, int cap, Secret businessToken);

    sealed interface Details {}

    sealed interface Download {}

    /**
     * Meta's answer: the URL, its {@code mime_type}, its {@code sha256} (null if absent) and its {@code file_size} (null
     * if absent or not a whole number). toString shows the size only.
     */
    record Described(String url, String mimeType, String sha256, Long fileSize) implements Details {
        public Described {
            Objects.requireNonNull(url, "url");
        }

        @Override
        public String toString() {
            return "Described[fileSize=" + fileSize + "]";
        }
    }

    /** The file's bytes. toString shows their number only. */
    record Downloaded(byte[] bytes) implements Download {
        public Downloaded {
            Objects.requireNonNull(bytes, "bytes");
        }

        @Override
        public String toString() {
            return "Downloaded[bytes=" + bytes.length + "]";
        }
    }

    record Failed(ActionOutcome.Failed failure) implements Details, Download {
        public Failed {
            Objects.requireNonNull(failure, "failure");
        }
    }
}
