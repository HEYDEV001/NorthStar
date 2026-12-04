package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.contacts.OutboundContent;
import com.northstar.workflow.ClientMessages;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * An edit of a send waiting for review (step 3.7c, workflow-spec.md section 9): new text for a text send, or new
 * values for a template send, which keeps its template and language.
 *
 * <pre>
 * {"text": "..."}
 * {"values": ["...", ...]}            positional {{1}} ... {{n}}
 * {"namedValues": {"name": "..."}}    named {{name}}
 * </pre>
 *
 * Exactly one of the three ({@value #EDIT_INVALID} otherwise). Field rules are Jakarta validation
 * ({@code validation_failed}), as for a staff reply ({@link StaffReplyRequest}). Text and values are message text:
 * never logged, so toString shows none of it.
 *
 * @param text 1 to {@value OutboundContent#MAX_TEXT_LENGTH} characters (Meta's limit), no U+0000
 */
record EditRequest(
        @Size(max = 2 * OutboundContent.MAX_TEXT_LENGTH) @Pattern(regexp = StaffReplyRequest.NO_NUL)
        String text,

        @Size(max = StaffReplyRequest.MAX_VALUES)
        List<@NotNull @Pattern(regexp = StaffReplyRequest.NO_NUL) String> values,

        @Size(min = 1, max = StaffReplyRequest.MAX_VALUES)
        Map<
                        @NotNull @Pattern(regexp = "[a-z_]{1,64}") String,
                        @NotNull @Pattern(regexp = StaffReplyRequest.NO_NUL) String>
                namedValues) {

    static final String EDIT_INVALID = "edit_invalid";

    /** The edit, once its fields are known to fit. */
    ClientMessages.Edit toEdit() {
        int given = (text != null ? 1 : 0) + (values != null ? 1 : 0) + (namedValues != null ? 1 : 0);
        if (given != 1) {
            throw new BadRequestException(EDIT_INVALID, "An edit has new text, values or named values, one of them");
        }
        if (text != null) {
            if (text.isBlank()) throw new BadRequestException(EDIT_INVALID, "New text cannot be blank");
            if (text.codePointCount(0, text.length()) > OutboundContent.MAX_TEXT_LENGTH) {
                throw new BadRequestException(
                        "text_too_long",
                        "A text message is at most " + OutboundContent.MAX_TEXT_LENGTH + " characters");
            }
            return new ClientMessages.Edit.Text(text);
        }
        if (values != null) return new ClientMessages.Edit.Values(values);
        return new ClientMessages.Edit.NamedValues(namedValues);
    }

    /** The edit as the request's hash takes it: its kind, then its text, values in order, or names and values by name. */
    List<String> hashFields(UUID actionId) {
        List<String> fields = new ArrayList<>();
        fields.add(actionId.toString());
        if (text != null) {
            fields.add("text");
            fields.add(text);
        } else if (values != null) {
            fields.add("values");
            fields.addAll(values);
        } else {
            fields.add("named_values");
            new TreeMap<>(namedValues).forEach((name, value) -> {
                fields.add(name);
                fields.add(value);
            });
        }
        return fields;
    }

    @Override
    public String toString() {
        return "EditRequest[text=" + (text != null) + ", values=" + (values != null) + ", namedValues="
                + (namedValues != null) + "]";
    }
}
