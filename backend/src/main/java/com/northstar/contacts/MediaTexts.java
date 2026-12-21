package com.northstar.contacts;

import java.util.UUID;

/**
 * What the AI read in a client's voice note or image ({@code media_texts}, step 4.5b; workflow-spec.md section 11, How
 * step 4.5b answers voice notes, images and locations): a transcript or a description, or why there is none, once per
 * message and never changed. Read back with the conversation ({@link ContactMessages#recent}). Runs only inside the
 * caller's transaction, in the current tenant, as the system actor; another tenant's message is the same as a missing
 * one. Text: never logged.
 */
public interface MediaTexts {

    /** The longest text kept, in characters (Unicode code points): a backstop until step 4.1b sets the caps. */
    int MAX_TEXT = 10_000;

    /**
     * Saves the voice note's transcript, or the image's description, and the model that made it. False if the message
     * has its row already, which stays as it is (P1), or is no inbound voice note or image of the current tenant.
     *
     * @param text 1 to {@value #MAX_TEXT} characters, not blank
     * @throws IllegalStateException for any caller but the system actor
     */
    boolean saveText(UUID messageId, String text, String model);

    /**
     * Saves why the voice note or image has no text: a fixed code. False as {@link #saveText}.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    boolean saveReason(UUID messageId, String reason);
}
