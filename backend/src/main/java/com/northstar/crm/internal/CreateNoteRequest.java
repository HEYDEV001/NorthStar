package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.workflow.LeadNotes;
import com.northstar.workflow.NoteKind;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * A member's note on a lead (step 3.9b, workflow-spec.md section 3).
 *
 * <pre>
 * {"kind": "call", "body": "..."}
 * </pre>
 *
 * {@code kind} is {@code note} or {@code call} (a logged call); {@code body} 1 to {@value LeadNotes#MAX_BODY}
 * characters, not only white space, no U+0000 (each else 400 {@code validation_failed}). The text is the member's: toString leaves
 * it out.
 */
record CreateNoteRequest(
        @NotNull @Pattern(regexp = "note|call") String kind,

        @NotNull @Size(max = 2 * LeadNotes.MAX_BODY) @Pattern(regexp = StaffReplyRequest.NO_NUL)
        String body) {

    NoteKind noteKind() {
        return NoteKind.fromCode(kind).orElseThrow(() -> invalid("The kind is note or call"));
    }

    /** The text, checked for content and length in characters. */
    String text() {
        if (body.isBlank()) throw invalid("A note has text");
        if (body.codePointCount(0, body.length()) > LeadNotes.MAX_BODY) {
            throw invalid("A note is at most " + LeadNotes.MAX_BODY + " characters");
        }
        return body;
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException("validation_failed", message);
    }

    @Override
    public String toString() {
        return "CreateNoteRequest[kind=" + kind + "]";
    }
}
