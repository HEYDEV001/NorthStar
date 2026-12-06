package com.northstar.workflow.internal;

import com.northstar.workflow.Attention;
import com.northstar.workflow.MoveReason;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a member's Retry and Skip of a stopped step read (step 3.8b, workflow-spec.md section 10): the lead's
 * conversation, the action a Retry replaces, the step's open actions, a replaced action, and a Retry or Skip recorded
 * before. Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7), under the caller's own
 * access (a staff member's own leads, P11), inside their transaction. Plain reads: what must hold is locked by the
 * caller afterwards, in section 6's order.
 */
@Component
class StepResolutionRows {

    private static final String LEAD_CONVERSATION = """
            select conversation_id from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null""";

    // The action a stopped step's Retry replaces: its latest failed or cancelled action no other action replaces yet.
    private static final String REPLACEABLE = """
            select a.id from northstar.actions a
            where a.tenant_id = ? and a.stage_entry_id = ? and a.step_index = ? and a.status in ('failed', 'cancelled')
              and not exists (
                select from northstar.actions n where n.tenant_id = a.tenant_id and n.replaces_action_id = a.id)
            order by a.created_at desc, a.id desc
            limit 1""";

    private static final String ACTION_HEAD = """
            select type, payload::text as payload from northstar.actions where tenant_id = ? and id = ?""";

    private static final String REPLACED = """
            select exists (
              select from northstar.actions where tenant_id = ? and replaces_action_id = ?)""";

    // A Skip's open actions of the step: pending, waiting for review, or paused, in ID order (each locked after).
    private static final String OPEN_STEP_ACTIONS = """
            select id from northstar.actions
            where tenant_id = ? and stage_entry_id = ? and step_index = ?
              and status in ('pending', 'needs_review', 'paused')
            order by id""";

    private static final String RESOLUTION = """
            select payload::text as payload, lead_id from northstar.events
            where tenant_id = ? and id = ? and type = 'staff.action'
              and payload ->> 'action' in ('retry_step', 'skip_step')""";

    /** A lead as the caller sees it: its conversation, null for a lead with none yet. */
    record LeadConversation(UUID conversationId) {}

    /** An action's type and payload, read without a lock. */
    record ActionHead(String type, String payload) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;

    StepResolutionRows(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** The lead's conversation, or empty for a lead the caller may not see. */
    Optional<LeadConversation> leadConversation(UUID tenant, UUID leadId) {
        return jdbc.sql(LEAD_CONVERSATION)
                .param(tenant)
                .param(leadId)
                .query((row, n) -> new LeadConversation(row.getObject("conversation_id", UUID.class)))
                .optional();
    }

    /** The step's latest failed or cancelled action that nothing replaces yet. */
    Optional<UUID> replaceable(UUID tenant, UUID stageEntryId, int index) {
        return jdbc.sql(REPLACEABLE)
                .param(tenant)
                .param(stageEntryId)
                .param(index)
                .query(UUID.class)
                .optional();
    }

    Optional<ActionHead> actionHead(UUID tenant, UUID actionId) {
        return jdbc.sql(ACTION_HEAD)
                .param(tenant)
                .param(actionId)
                .query((row, n) -> new ActionHead(row.getString("type"), row.getString("payload")))
                .optional();
    }

    /** Whether another action replaces this one in its step. */
    boolean replaced(UUID tenant, UUID actionId) {
        return Boolean.TRUE.equals(jdbc.sql(REPLACED)
                .param(tenant)
                .param(actionId)
                .query(Boolean.class)
                .single());
    }

    List<UUID> openStepActions(UUID tenant, UUID stageEntryId, int index) {
        return jdbc.sql(OPEN_STEP_ACTIONS)
                .param(tenant)
                .param(stageEntryId)
                .param(index)
                .query(UUID.class)
                .list();
    }

    /** A Retry or Skip as recorded in its {@code staff.action} event, as the caller may see it (events' own RLS). */
    Optional<Attention.Resolved> resolution(UUID tenant, UUID eventId) {
        return jdbc.sql(RESOLUTION)
                .param(tenant)
                .param(eventId)
                .query((row, n) -> resolved(
                        eventId, row.getObject("lead_id", UUID.class), json.readTree(row.getString("payload"))))
                .optional();
    }

    private static Attention.Resolved resolved(UUID eventId, UUID leadId, JsonNode payload) {
        boolean retry = EngineEventsService.RETRY_STEP.equals(text(payload, "action"));
        return new Attention.Resolved(
                eventId,
                Attention.Kind.of(text(payload, "item_kind"))
                        .orElseThrow(() -> new IllegalStateException("A step's Retry or Skip names an item's kind")),
                uuid(payload, "item_id"),
                retry ? Attention.Outcome.RETRIED : Attention.Outcome.SKIPPED,
                leadId,
                uuid(payload, "stage_entry_id"),
                payload.get("step_index").asInt(),
                uuid(payload, "action_id"),
                uuid(payload, "replaces_action_id"),
                text(payload, "action_status"),
                retry
                        ? null
                        : MoveReason.fromCode(text(payload, "reason"))
                                .orElseThrow(() -> new IllegalStateException("A Skip names a fixed move reason")),
                uuid(payload, "membership_id"),
                Instant.parse(text(payload, "at")));
    }

    private static String text(JsonNode payload, String member) {
        JsonNode value = payload.get(member);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private static UUID uuid(JsonNode payload, String member) {
        String value = text(payload, member);
        return value == null ? null : UUID.fromString(value);
    }
}
