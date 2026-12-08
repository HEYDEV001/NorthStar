package com.northstar.workflow;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Why an admin deleted a lead (step 3.9a, workflow-spec.md section 3; decided 8 Dec 2026). Fixed codes only, as
 * {@link MoveReason}: the audit log is insert-only.
 */
public enum DeleteReason {
    DUPLICATE_LEAD,
    TEST_OR_SPAM,
    ENTERED_BY_MISTAKE,
    CLIENT_REQUEST,
    OTHER;

    /** The code as stored and sent, e.g. {@code test_or_spam}. */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The reason with this code, if there is one. */
    public static Optional<DeleteReason> fromCode(String code) {
        return Arrays.stream(values())
                .filter(reason -> reason.code().equals(code))
                .findFirst();
    }
}
