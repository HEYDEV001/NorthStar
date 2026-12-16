package com.northstar.ai.internal;

import com.northstar.api.BadRequestException;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * The FAQ API's JSON request bodies (step 4.3a, workflow-spec.md section 11). A question is 1 to {@value #MAX_QUESTION}
 * characters and an answer 1 to {@value #MAX_ANSWER}, counted as Unicode code points, not only white space, with no
 * U+0000 (each else 400 {@code validation_failed}); both are kept as sent. The text is the business's: toString leaves
 * it out.
 */
final class FaqEntryRequests {

    static final int MAX_QUESTION = 300;
    static final int MAX_ANSWER = 1_000;

    private static final String NO_NUL = "[^\\x00]*";

    private FaqEntryRequests() {}

    /** <pre>{"question": "...", "answer": "..."}</pre> */
    record CreateFaqEntryRequest(
            @NotNull @Size(max = 2 * MAX_QUESTION) @Pattern(regexp = NO_NUL)
            String question,

            @NotNull @Size(max = 2 * MAX_ANSWER) @Pattern(regexp = NO_NUL)
            String answer) {

        CreateFaqEntryRequest checked() {
            check(question, answer);
            return this;
        }

        @Override
        public String toString() {
            return "CreateFaqEntryRequest[]";
        }
    }

    /** <pre>{"question": "...", "answer": "...", "isActive": true}</pre> The whole entry, as it is to be. */
    record UpdateFaqEntryRequest(
            @NotNull @Size(max = 2 * MAX_QUESTION) @Pattern(regexp = NO_NUL)
            String question,

            @NotNull @Size(max = 2 * MAX_ANSWER) @Pattern(regexp = NO_NUL)
            String answer,

            @NotNull Boolean isActive) {

        UpdateFaqEntryRequest checked() {
            check(question, answer);
            return this;
        }

        @Override
        public String toString() {
            return "UpdateFaqEntryRequest[isActive=" + isActive + "]";
        }
    }

    private static void check(String question, String answer) {
        check("question", question, MAX_QUESTION);
        check("answer", answer, MAX_ANSWER);
    }

    private static void check(String field, String text, int max) {
        if (text.isBlank()) throw invalid("An FAQ entry's " + field + " has text");
        if (text.codePointCount(0, text.length()) > max) {
            throw invalid("An FAQ entry's " + field + " is at most " + max + " characters");
        }
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException("validation_failed", message);
    }
}
