package com.northstar.crm.internal;

import com.northstar.api.BadRequestException;
import com.northstar.workflow.LeadTasks;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;

/**
 * A member's task on a lead (step 3.9b, workflow-spec.md section 3).
 *
 * <pre>
 * {"title": "...", "dueAt": "2026-12-20T05:30:00Z", "ownerMembershipId": "..."}
 * </pre>
 *
 * {@code title} is 1 to {@value LeadTasks#MAX_TITLE} characters on one line (no control characters), not only white
 * space (each else 400 {@code validation_failed}); {@code dueAt} optional, ISO-8601 UTC; {@code ownerMembershipId}
 * optional, the caller when left out. The title is the member's: toString leaves it out.
 */
record CreateTaskRequest(
        @NotNull @Size(max = 2 * LeadTasks.MAX_TITLE) @Pattern(regexp = "[^\\p{Cntrl}]*")
        String title,

        Instant dueAt,
        UUID ownerMembershipId) {

    /** The title, checked for content and length in characters. */
    String checkedTitle() {
        if (title.isBlank()) throw invalid("A task has a title");
        if (title.codePointCount(0, title.length()) > LeadTasks.MAX_TITLE) {
            throw invalid("A task's title is at most " + LeadTasks.MAX_TITLE + " characters");
        }
        return title;
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException("validation_failed", message);
    }

    @Override
    public String toString() {
        return "CreateTaskRequest[dueAt=" + dueAt + ", ownerMembershipId=" + ownerMembershipId + "]";
    }
}
