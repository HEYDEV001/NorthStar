package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the step runner reads and writes (step 3.5a, workflow-spec.md section 5; data-model.md sections 6 and 10): a
 * stage entry's step runs, its step actions' statuses, and the {@code step} rows of the lead's timeline. Native SQL with
 * bind parameters and an explicit tenant filter on top of RLS (D7), inside the engine's transaction for the lead, as the
 * system actor.
 */
@Component
class StepRunRows {

    static final String STARTED = "started";
    static final String FINISHED = "finished";
    static final String SKIPPED = "skipped";
    static final String STOPPED = "stopped";

    private static final String RUNS = """
            select step_index, status from northstar.step_runs where tenant_id = ? and stage_entry_id = ?""";

    // A step runs once per entry: the unique key makes a second insert a no-op (P1).
    private static final String INSERT_RUN = """
            insert into northstar.step_runs
              (tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status, reason)
            values (?, ?, ?, ?, ?, ?, ?, ?)
            on conflict on constraint step_runs_entry_step_key do nothing""";

    private static final String END_RUN = """
            update northstar.step_runs set status = ?, reason = ?
            where tenant_id = ? and stage_entry_id = ? and step_index = ? and status = 'started'""";

    private static final String STEP_ACTIONS = """
            select id, status, idempotency_key, step_action, last_error_code, replaces_action_id
            from northstar.actions where tenant_id = ? and stage_entry_id = ? and step_index = ?
            order by created_at, id""";

    private static final String SUCCEEDED_STEP_ACTIONS = """
            select id, step_action from northstar.actions
            where tenant_id = ? and stage_entry_id = ? and step_index is not null and status = 'succeeded'
            order by step_index, created_at, id""";

    private static final String EVENT_BY_KEY = """
            select id from northstar.events where tenant_id = ? and dedupe_key = ?""";

    private static final String INSERT_TIMELINE_ROW = """
            insert into northstar.timeline_events
              (tenant_id, lead_id, contact_id, type, actor_type, summary, data, occurred_at)
            values (?, ?, ?, 'step', 'system', ?, cast(? as jsonb), clock_timestamp())""";

    // A member's Retry or Skip (step 3.8b): the run, locked after the lead.
    private static final String LOCK_RUN = """
            select id, stage, step_type, status from northstar.step_runs
            where tenant_id = ? and stage_entry_id = ? and step_index = ?
            for no key update""";

    private static final String RESTART_RUN = """
            update northstar.step_runs set status = 'started', reason = null
            where tenant_id = ? and stage_entry_id = ? and step_index = ? and status = 'stopped'""";

    private static final String SKIP_STOPPED_RUN = """
            update northstar.step_runs set status = 'skipped', reason = ?
            where tenant_id = ? and stage_entry_id = ? and step_index = ? and status = 'stopped'""";

    // A member's own step row (step 3.8b): the member as actor (timeline_events_actor_own), their event as ref.
    private static final String INSERT_MEMBER_TIMELINE_ROW = """
            insert into northstar.timeline_events
              (tenant_id, lead_id, contact_id, type, actor_type, actor_membership_id, ref_table, ref_id, summary, data,
               occurred_at)
            values (?, ?, ?, 'step', 'staff', ?, 'events', ?, ?, cast(? as jsonb), clock_timestamp())""";

    /** A step's run as a member's Retry or Skip locks it (step 3.8b): its ID, stage, type and status. */
    record Run(UUID id, String stage, String type, String status) {}

    /** A step action that has succeeded: its ID and its name. */
    record SucceededAction(UUID actionId, String action) {}

    /**
     * One of a step's actions as the runner reads it (step 3.5b): its status, key, name, last error code, and the
     * failed action it replaces (null for most).
     */
    record StepAction(UUID id, String status, String key, String action, String errorCode, UUID replaces) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;

    StepRunRows(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** The entry's runs: step index to status. */
    Map<Integer, String> runs(UUID stageEntryId) {
        Map<Integer, String> runs = new HashMap<>();
        jdbc.sql(RUNS).param(tenant()).param(stageEntryId).query(row -> {
            runs.put(row.getInt("step_index"), row.getString("status"));
        });
        return runs;
    }

    /** Records a step's run as started or skipped; false if the step already has one. */
    boolean insertRun(
            UUID leadId, UUID stageEntryId, String stage, int index, String type, String status, String reason) {
        return jdbc.sql(INSERT_RUN)
                        .param(tenant())
                        .param(leadId)
                        .param(stageEntryId)
                        .param(stage)
                        .param(index)
                        .param(type)
                        .param(status)
                        .param(reason)
                        .update()
                == 1;
    }

    /** Ends a started run as finished or stopped; false if it was not started. */
    boolean endRun(UUID stageEntryId, int index, String status, String reason) {
        return jdbc.sql(END_RUN)
                        .param(status)
                        .param(reason)
                        .param(tenant())
                        .param(stageEntryId)
                        .param(index)
                        .update()
                == 1;
    }

    /** The step's run in the entry, locked until the caller's transaction ends (step 3.8b); empty if it has none. */
    Optional<Run> lockRun(UUID stageEntryId, int index) {
        return jdbc.sql(LOCK_RUN)
                .param(tenant())
                .param(stageEntryId)
                .param(index)
                .query((row, n) -> new Run(
                        row.getObject("id", UUID.class),
                        row.getString("stage"),
                        row.getString("step_type"),
                        row.getString("status")))
                .optional();
    }

    /** Starts a stopped run again, its reason cleared (a member's Retry, step 3.8b); false if it was not stopped. */
    boolean restartRun(UUID stageEntryId, int index) {
        return jdbc.sql(RESTART_RUN)
                        .param(tenant())
                        .param(stageEntryId)
                        .param(index)
                        .update()
                == 1;
    }

    /** Ends a stopped run as skipped with this reason (a member's Skip, step 3.8b); false if it was not stopped. */
    boolean skipStoppedRun(UUID stageEntryId, int index, String reason) {
        return jdbc.sql(SKIP_STOPPED_RUN)
                        .param(reason)
                        .param(tenant())
                        .param(stageEntryId)
                        .param(index)
                        .update()
                == 1;
    }

    /** The actions this step of the entry created, oldest first. */
    List<StepAction> stepActions(UUID stageEntryId, int index) {
        return jdbc.sql(STEP_ACTIONS)
                .param(tenant())
                .param(stageEntryId)
                .param(index)
                .query((row, n) -> new StepAction(
                        row.getObject("id", UUID.class),
                        row.getString("status"),
                        row.getString("idempotency_key"),
                        row.getString("step_action"),
                        row.getString("last_error_code"),
                        row.getObject("replaces_action_id", UUID.class)))
                .list();
    }

    /** The entry's step actions that have succeeded, in step order. */
    List<SucceededAction> succeeded(UUID stageEntryId) {
        return jdbc.sql(SUCCEEDED_STEP_ACTIONS)
                .param(tenant())
                .param(stageEntryId)
                .query((row, n) -> new SucceededAction(row.getObject("id", UUID.class), row.getString("step_action")))
                .list();
    }

    /** The event recorded under this dedupe key, if any. */
    Optional<UUID> event(String dedupeKey) {
        return jdbc.sql(EVENT_BY_KEY)
                .param(tenant())
                .param(dedupeKey)
                .query(UUID.class)
                .optional();
    }

    /**
     * A {@code step} row on the lead's timeline (data-model.md section 10): what happened to the step (summary) and the
     * step itself, with the reason a skipped or stopped one has. IDs, stage keys, codes and a number only.
     */
    void timeline(
            UUID leadId,
            UUID contactId,
            String summary,
            String stage,
            UUID stageEntryId,
            int index,
            String type,
            String reason) {
        ObjectNode data = json.createObjectNode();
        data.put("stage", stage);
        data.put("stage_entry_id", stageEntryId.toString());
        data.put("step_index", index);
        data.put("step_type", type);
        if (reason != null) data.put("reason", reason);
        jdbc.sql(INSERT_TIMELINE_ROW)
                .param(tenant())
                .param(leadId)
                .param(contactId)
                .param(summary)
                .param(json.writeValueAsString(data))
                .update();
    }

    /**
     * A member's {@code step} row on the lead's timeline (step 3.8b, data-model.md section 10): their Retry
     * ({@code retried}) or Skip ({@code skipped}) of the step, with the member as actor and their {@code staff.action}
     * event as ref. data: the step, and the reason and these more fields (IDs and fixed codes; a null value is written
     * as null).
     */
    void memberTimeline(
            UUID leadId,
            UUID contactId,
            String summary,
            Run run,
            UUID stageEntryId,
            int index,
            String reason,
            Map<String, String> more,
            UUID membershipId,
            UUID eventId) {
        ObjectNode data = json.createObjectNode();
        data.put("stage", run.stage());
        data.put("stage_entry_id", stageEntryId.toString());
        data.put("step_index", index);
        data.put("step_type", run.type());
        if (reason != null) data.put("reason", reason);
        more.forEach(data::put);
        jdbc.sql(INSERT_MEMBER_TIMELINE_ROW)
                .param(tenant())
                .param(leadId)
                .param(contactId)
                .param(membershipId)
                .param(eventId)
                .param(summary)
                .param(json.writeValueAsString(data))
                .update();
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }
}
