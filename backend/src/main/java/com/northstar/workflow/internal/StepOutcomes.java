package com.northstar.workflow.internal;

import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Records {@code action.succeeded} and {@code action.failed} for a step's actions (step 3.5a, workflow-spec.md section
 * 6), in the transaction that records the action's success or its final failure, so the engine sees the result in order
 * with the lead's other events: an exit may wait for it, and it ends or stops the step's run. An action no step created
 * records nothing. Logs carry IDs and codes only.
 */
@Component
class StepOutcomes {

    private static final Logger log = LoggerFactory.getLogger(StepOutcomes.class);

    private static final String STEP_ACTION = """
            select lead_id, stage_entry_id, step_index, step_action
            from northstar.actions
            where tenant_id = ? and id = ? and step_index is not null""";

    private record StepAction(UUID leadId, UUID stageEntryId, int stepIndex, String action) {}

    private final JdbcClient jdbc;
    private final EngineEventsService events;

    StepOutcomes(JdbcClient jdbc, EngineEventsService events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /** The action has just succeeded (its row is updated in this transaction). */
    void succeeded(Action action) {
        if (action.getStepIndex() == null) return;
        record(
                EngineEventsService.ACTION_SUCCEEDED,
                action.getId(),
                new StepAction(
                        action.getLeadId(), action.getStageEntryId(), action.getStepIndex(), action.getStepAction()),
                null);
    }

    /** The action has just failed for good, with this code, wherever that happened. */
    void failed(UUID actionId, String code) {
        Objects.requireNonNull(code, "code");
        jdbc.sql(STEP_ACTION)
                .param(com.northstar.tenancy.TenantScope.require().tenantId())
                .param(actionId)
                .query((row, n) -> new StepAction(
                        row.getObject("lead_id", UUID.class),
                        row.getObject("stage_entry_id", UUID.class),
                        row.getInt("step_index"),
                        row.getString("step_action")))
                .optional()
                .ifPresent(step -> record(EngineEventsService.ACTION_FAILED, actionId, step, code));
    }

    private void record(String type, UUID actionId, StepAction step, String code) {
        boolean recorded = events.recordStepActionClosed(
                type, step.leadId(), actionId, step.action(), step.stepIndex(), step.stageEntryId(), code);
        if (recorded) {
            log.info(
                    "step.action_closed action_id={} lead_id={} event={} action={} step_index={}",
                    actionId,
                    step.leadId(),
                    type,
                    step.action(),
                    step.stepIndex());
        }
    }
}
