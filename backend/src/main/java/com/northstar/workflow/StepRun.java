package com.northstar.workflow;

import java.util.Objects;
import java.util.UUID;

/**
 * One step of a lead's stage entry, as its {@link StepExecutor} starts it (step 3.5a): the lead, its contact, its
 * conversation (null for a lead with no conversation yet, entered by hand before the client writes), the stage entry
 * and stage, the step's index in the stage's list and its type, its parameters from the lead's own workflow version as
 * JSON text ({@code {}} when it has none), its {@code message} parameter read (step 3.5b; null when it names none), and
 * the handle that creates its actions and sends that message.
 */
public record StepRun(
        UUID leadId,
        UUID contactId,
        UUID conversationId,
        UUID stageEntryId,
        String stage,
        int stepIndex,
        String stepType,
        String paramsJson,
        ClientMessages.Message message,
        StepActions actions) {

    public StepRun {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(contactId, "contactId");
        Objects.requireNonNull(stageEntryId, "stageEntryId");
        Objects.requireNonNull(stage, "stage");
        Objects.requireNonNull(stepType, "stepType");
        Objects.requireNonNull(paramsJson, "paramsJson");
        Objects.requireNonNull(actions, "actions");
    }
}
