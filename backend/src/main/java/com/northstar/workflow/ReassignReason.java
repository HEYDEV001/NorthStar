package com.northstar.workflow;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Why an admin reassigned a lead (step 3.9a, workflow-spec.md section 3; decided 8 Dec 2026). Fixed codes only, as
 * {@link MoveReason}: the timeline is insert-only, so an explanation in words belongs in a lead note.
 */
public enum ReassignReason {
    WORKLOAD,
    MEMBER_UNAVAILABLE,
    MEMBER_LEFT,
    SKILL_MATCH,
    CLIENT_REQUEST,
    OTHER;

    /** The code as stored and sent, e.g. {@code member_left}. */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The reason with this code, if there is one. */
    public static Optional<ReassignReason> fromCode(String code) {
        return Arrays.stream(values())
                .filter(reason -> reason.code().equals(code))
                .findFirst();
    }
}
