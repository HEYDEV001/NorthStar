package com.northstar.workflow.internal;

import com.northstar.api.BadRequestException;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * The workflow editor's JSON request bodies (step 3.1b), read by the app's strict mapper. A draft is not one of them: it
 * is the body itself ({@link DraftBody}). The name's length and the template are the service's to judge (422
 * {@code workflow_name_invalid}, {@code template_unknown}), as characters are counted as Unicode code points.
 */
final class WorkflowRequests {

    private WorkflowRequests() {}

    record CreateWorkflowRequest(
            @NotNull String name, @NotNull String template) {}

    /** The hash of the draft the admin reviewed, as a draft save or a read of the workflow returned it. */
    record PublishWorkflowRequest(
            @NotNull @Pattern(regexp = "[0-9a-f]{64}") String draftHash) {}

    /**
     * A migration of leads to the workflow's current version (step 3.11, workflow-spec.md section 16): the target's
     * version number, and exactly one of 1 to {@value WorkflowMigrationService#MAX_LEADS} distinct lead IDs and 1 to
     * {@value WorkflowMigrationService#MAX_STAGES} distinct stage keys (each else 400 {@code validation_failed}).
     */
    record MigrateLeadsRequest(
            @NotNull @Positive Integer targetVersion,

            @Size(min = 1, max = WorkflowMigrationService.MAX_LEADS)
            List<@NotNull UUID> leadIds,

            @Size(min = 1, max = WorkflowMigrationService.MAX_STAGES)
            List<@NotNull @Pattern(regexp = "[a-z][a-z0-9_]{0,63}") String> stages) {

        /** Checks that exactly one of the two names the leads, with no repeats. */
        MigrateLeadsRequest checked() {
            if ((leadIds == null) == (stages == null)) {
                throw invalid("A migration names either leadIds or stages");
            }
            List<?> named = leadIds != null ? leadIds : stages;
            if (new HashSet<>(named).size() != named.size()) throw invalid("A migration names each lead or stage once");
            return this;
        }

        private static BadRequestException invalid(String message) {
            return new BadRequestException("validation_failed", message);
        }
    }
}
