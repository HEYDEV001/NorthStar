package com.northstar.workflow.internal;

import com.northstar.workflow.Approvals;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The rows behind {@link Approvals} (step 3.7b, workflow-spec.md section 9): an action's lead read as a plain value, the
 * list of waiting actions, and a decision's {@code approval} timeline row. Native SQL with bind parameters and an
 * explicit tenant filter on top of RLS (D7), inside the caller's transaction. A staff member's view of an action comes
 * through its lead, under leads_staff_assigned: the list joins the lead, so another member's leads' actions never show.
 */
@Component
class ApprovalRows {

    static final String APPROVAL = "approval";

    // Written once, so read unlocked, without loading the action into the persistence context: the decision then locks
    // the lead, and only after it the action, which it loads fresh.
    // What a decision reads first, unlocked: all written once.
    private static final String ACTION_LEAD = """
            select lead_id, type, payload::text as payload from northstar.actions where tenant_id = ? and id = ?""";

    // The action that replaces this one in its step (actions_replaces_key: at most one).
    private static final String REPLACEMENT = """
            select id from northstar.actions where tenant_id = ? and replaces_action_id = ?""";

    // Waiting actions, oldest first (actions_waiting_for_review). An admin sees every one (a lead-less one too, but not
    // a deleted lead's); a staff member, through the join under the leads' staff policy, their own leads' staff ones.
    private static final String WAITING = """
            select a.id, a.lead_id, a.type, a.step_action, a.approval, a.mode, a.created_at, a.payload::text as payload,
                   l.stage, l.workflow_version_id, l.assigned_membership_id
            from northstar.actions a
            left join northstar.leads l on l.tenant_id = a.tenant_id and l.id = a.lead_id and l.deleted_at is null
            where a.tenant_id = :tenant and a.status = 'needs_review'
              and case when :admin then a.lead_id is null or l.id is not null
                       else l.id is not null and a.approval = 'staff' end
              and (cast(:afterAt as timestamptz) is null
                   or (a.created_at, a.id) > (cast(:afterAt as timestamptz), cast(:afterId as uuid)))
            order by a.created_at, a.id
            limit :limit""";

    private static final String INSERT_DECISION = """
            insert into northstar.timeline_events
              (tenant_id, lead_id, contact_id, type, actor_type, actor_membership_id, ref_table, ref_id, summary, data,
               occurred_at)
            values (?, ?, ?, 'approval', 'staff', ?, 'actions', ?, ?, cast(? as jsonb), clock_timestamp())""";

    // A reminder of an action still waiting (step 3.7d), written by its job as the system actor.
    private static final String INSERT_REMINDER = """
            insert into northstar.timeline_events
              (tenant_id, lead_id, contact_id, type, actor_type, ref_table, ref_id, summary, data, occurred_at)
            values (?, ?, ?, 'approval', 'system', 'actions', ?, 'reminded', cast(? as jsonb), clock_timestamp())""";

    // What a reminder's job reads of its action and the action's lead, unlocked (step 3.7d).
    private static final String REMINDED = """
            select a.status, a.type, a.step_action, a.approval, a.mode, a.stage_entry_id, l.contact_id,
                   l.assigned_membership_id
            from northstar.actions a
            join northstar.leads l on l.tenant_id = a.tenant_id and l.id = a.lead_id
            where a.tenant_id = ? and a.id = ?""";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ApprovalRows(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** An action's lead: empty when there is no such action in the tenant, a head with a null lead for a lead-less one. */
    Optional<Head> head(UUID tenant, UUID actionId) {
        return jdbc.sql(ACTION_LEAD)
                .param(tenant)
                .param(actionId)
                .query((row, n) ->
                        new Head(row.getObject("lead_id", UUID.class), row.getString("type"), row.getString("payload")))
                .optional();
    }

    /** An action as the decision first reads it: its lead (or null), type and payload. */
    record Head(UUID leadId, String type, String payload) {}

    /** The ID of the action that replaces this one in its step (an edit's new send, W33's template send), if any. */
    Optional<UUID> replacement(UUID tenant, UUID actionId) {
        return jdbc.sql(REPLACEMENT)
                .param(tenant)
                .param(actionId)
                .query(UUID.class)
                .optional();
    }

    /** A waiting action as listed, with its payload, its lead's version for the caller to resolve, and its assignee. */
    record Row(
            UUID id,
            UUID leadId,
            String type,
            String stepAction,
            String approval,
            String mode,
            Instant createdAt,
            String payload,
            String stage,
            UUID workflowVersionId,
            UUID assignee) {}

    /** Up to limit waiting actions after the position (null: from the oldest), as the caller may decide them. */
    List<Row> waiting(UUID tenant, boolean admin, Approvals.Position after, int limit) {
        return jdbc.sql(WAITING)
                .param("tenant", tenant)
                .param("admin", admin)
                .param("afterAt", after == null ? null : OffsetDateTime.ofInstant(after.createdAt(), ZoneOffset.UTC))
                .param("afterId", after == null ? null : after.id())
                .param("limit", limit)
                .query((row, n) -> new Row(
                        row.getObject("id", UUID.class),
                        row.getObject("lead_id", UUID.class),
                        row.getString("type"),
                        row.getString("step_action"),
                        row.getString("approval"),
                        row.getString("mode"),
                        row.getObject("created_at", OffsetDateTime.class).toInstant(),
                        row.getString("payload"),
                        row.getString("stage"),
                        row.getObject("workflow_version_id", UUID.class),
                        row.getObject("assigned_membership_id", UUID.class)))
                .list();
    }

    /** A reminded action as its reminder's job reads it: its state, and its lead's contact and assignee (step 3.7d). */
    record Reminded(
            String status,
            String type,
            String stepAction,
            String approval,
            String mode,
            UUID stageEntryId,
            UUID contactId,
            UUID assignee) {}

    /** The action a reminder names, with its lead, read without a lock (step 3.7d). */
    Optional<Reminded> reminded(UUID tenant, UUID actionId) {
        return jdbc.sql(REMINDED)
                .param(tenant)
                .param(actionId)
                .query((row, n) -> new Reminded(
                        row.getString("status"),
                        row.getString("type"),
                        row.getString("step_action"),
                        row.getString("approval"),
                        row.getString("mode"),
                        row.getObject("stage_entry_id", UUID.class),
                        row.getObject("contact_id", UUID.class),
                        row.getObject("assigned_membership_id", UUID.class)))
                .optional();
    }

    /**
     * A reminder's {@code reminded} row on the lead's timeline (step 3.7d, data-model.md section 10), with the system as
     * its actor and the action as its ref: the action's name, type, approval, mode and stage entry, the attempt, and who
     * it goes to ({@code assignee}, with the membership, or {@code admins}). IDs and fixed codes only.
     */
    void recordReminder(UUID tenant, UUID leadId, UUID actionId, Reminded action, int attempt, String to, UUID member) {
        ObjectNode data = json.createObjectNode();
        data.put("action", action.stepAction());
        data.put("type", action.type());
        data.put("approval", action.approval());
        data.put("mode", action.mode());
        data.put(
                "stage_entry_id",
                action.stageEntryId() == null ? null : action.stageEntryId().toString());
        data.put("attempt", attempt);
        data.put("to", to);
        if (member != null) data.put("membership_id", member.toString());
        jdbc.sql(INSERT_REMINDER)
                .param(tenant)
                .param(leadId)
                .param(action.contactId())
                .param(actionId)
                .param(json.writeValueAsString(data))
                .update();
    }

    /**
     * The decision's {@code approval} row on the lead's timeline (data-model.md section 10), with the member as its actor
     * and the action as its ref: the decision as summary, and the action's name, type, approval, mode, stage entry, and
     * a rejection's reason or an edit's replacement (step 3.7c) as data. IDs and fixed codes only.
     */
    void recordDecision(
            UUID tenant,
            StageChanges.LeadRow lead,
            UUID membershipId,
            Action action,
            String decision,
            String reason,
            UUID replacement) {
        Objects.requireNonNull(lead, "lead");
        ObjectNode data = json.createObjectNode();
        data.put("action", action.getStepAction());
        data.put("type", action.getType());
        data.put("approval", action.getApproval());
        data.put("mode", action.getMode());
        data.put(
                "stage_entry_id",
                action.getStageEntryId() == null
                        ? null
                        : action.getStageEntryId().toString());
        if (reason != null) data.put("reason", reason);
        if (replacement != null) data.put("replacement", replacement.toString());
        jdbc.sql(INSERT_DECISION)
                .param(tenant)
                .param(lead.id())
                .param(lead.contactId())
                .param(Objects.requireNonNull(membershipId, "membershipId"))
                .param(action.getId())
                .param(Objects.requireNonNull(decision, "decision"))
                .param(json.writeValueAsString(data))
                .update();
    }
}
