package com.northstar.workflow.internal;

import com.northstar.workflow.Attention;
import com.northstar.workflow.Attention.Kind;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The rows behind {@link Attention} (step 3.8a, workflow-spec.md section 10): one source query per kind, the list that
 * unions them newest first, the probe of one item, and the acknowledgement's insert and read. Native SQL with bind
 * parameters and an explicit tenant filter on top of RLS (D7), inside the caller's transaction.
 *
 * <p>Each source reads its rows with the lead joined as the caller sees it (leads_staff_assigned, deleted leads left
 * out), so a staff member's items are their own leads' only, and a lead-less item (or a template) is an admin's only. It
 * says per row whether it is resolved by Retry or Skip, whether it is handled (replaced or skipped, or a stopped step of
 * an entry its lead has left) and whether it is acknowledged; the list shows the rows that are neither.
 */
@Component
class AttentionRows {

    /** The columns every source gives, in order, with their types (a source leaves out what it does not have). */
    private static final Map<String, String> COLUMNS = columns(
            "kind text",
            "id uuid",
            "at timestamptz",
            "lead_id uuid",
            "retry_or_skip boolean",
            "handled boolean",
            "acknowledged boolean",
            "changed_at timestamptz",
            "stage text",
            "workflow_version_id uuid",
            "type text",
            "step_action text",
            "step_index integer",
            "step_type text",
            "stage_entry_id uuid",
            "step_stage text",
            "attempts integer",
            "attempt integer",
            "last_attempt_at timestamptz",
            "error_class text",
            "code text",
            "message_id uuid",
            "conversation_id uuid",
            "name text",
            "language text",
            "category text",
            "previous_category text",
            "due_at timestamptz");

    // A step's entry is the lead's current one, or the one Needs Human keeps while the lead is there.
    private static final String CURRENT_ENTRY = "((%1$s.stage_entry_id = l.stage_entry_id"
            + " or (l.stage = 'needs_human' and %1$s.stage_entry_id = l.previous_stage_entry_id)) is true)";

    // An admin sees a lead-less row and every lead's; staff (through leads_staff_assigned) their own leads' only.
    private static final String VISIBLE =
            "(case when :admin then %1$s.lead_id is null or l.id is not null" + " else l.id is not null end)";

    private static final String LEAD = "left join northstar.leads l"
            + " on l.tenant_id = %1$s.tenant_id and l.id = %1$s.lead_id and l.deleted_at is null";

    private static String acknowledged(String kind, String alias) {
        return "exists (select from northstar.attention_acknowledgements k where k.tenant_id = " + alias
                + ".tenant_id and k.kind = '" + kind + "' and k.ref_id = " + alias + ".id)";
    }

    private static final String UUID_TEXT = "'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'";

    private static String payloadUuid(String field) {
        return "case when e.payload ->> '" + field + "' ~ " + UUID_TEXT + " then cast(e.payload ->> '" + field
                + "' as uuid) end";
    }

    /** Each kind's source: its rows as the caller sees them, with every column (in a fixed order). */
    private static final Map<Kind, String> SOURCES = sources();

    private static Map<Kind, String> sources() {
        Map<Kind, String> sources = new EnumMap<>(Kind.class);

        // An action that failed for good; handled once another action replaces it in its step, or its step is skipped.
        sources.put(
                Kind.FAILED_ACTION,
                select(
                        Map.ofEntries(
                                Map.entry("kind", "'failed_action'"),
                                Map.entry("id", "a.id"),
                                Map.entry("at", "a.updated_at"),
                                Map.entry("lead_id", "a.lead_id"),
                                Map.entry(
                                        "retry_or_skip",
                                        "(r.status = 'stopped' and " + CURRENT_ENTRY.formatted("r") + ")"),
                                Map.entry(
                                        "handled",
                                        "(exists (select from northstar.actions n where n.tenant_id = a.tenant_id"
                                                + " and n.replaces_action_id = a.id)"
                                                + " or r.status is not distinct from 'skipped')"),
                                Map.entry("acknowledged", acknowledged("failed_action", "a")),
                                Map.entry("stage", "l.stage"),
                                Map.entry("workflow_version_id", "l.workflow_version_id"),
                                Map.entry("type", "a.type"),
                                Map.entry("step_action", "a.step_action"),
                                Map.entry("step_index", "a.step_index"),
                                Map.entry("step_type", "r.step_type"),
                                Map.entry("stage_entry_id", "a.stage_entry_id"),
                                Map.entry("attempts", "a.attempts"),
                                Map.entry("last_attempt_at", "a.last_attempt_at"),
                                Map.entry("error_class", "a.last_error_class"),
                                Map.entry("code", "a.last_error_code")),
                        "northstar.actions a " + LEAD.formatted("a")
                                + " left join northstar.step_runs r on r.tenant_id = a.tenant_id"
                                + " and r.stage_entry_id = a.stage_entry_id and r.step_index = a.step_index",
                        "a.tenant_id = :tenant and a.status = 'failed' and " + VISIBLE.formatted("a")));

        // A step that stopped without a failed action (that one is its failed action's item); handled once its lead
        // has left the entry.
        sources.put(
                Kind.STOPPED_STEP,
                select(
                        Map.ofEntries(
                                Map.entry("kind", "'stopped_step'"),
                                Map.entry("id", "r.id"),
                                Map.entry("at", "r.updated_at"),
                                Map.entry("lead_id", "r.lead_id"),
                                Map.entry("retry_or_skip", "true"),
                                Map.entry("handled", "not " + CURRENT_ENTRY.formatted("r")),
                                Map.entry("acknowledged", "false"),
                                Map.entry("stage", "l.stage"),
                                Map.entry("workflow_version_id", "l.workflow_version_id"),
                                Map.entry("step_index", "r.step_index"),
                                Map.entry("step_type", "r.step_type"),
                                Map.entry("stage_entry_id", "r.stage_entry_id"),
                                Map.entry("step_stage", "r.stage"),
                                Map.entry("code", "r.reason")),
                        "northstar.step_runs r join northstar.leads l"
                                + " on l.tenant_id = r.tenant_id and l.id = r.lead_id and l.deleted_at is null",
                        "r.tenant_id = :tenant and r.status = 'stopped' and r.reason <> 'action_failed'"));

        // A follow-up attempt that sent nothing: done with the reason.
        sources.put(
                Kind.UNSENT_FOLLOW_UP,
                select(
                        Map.ofEntries(
                                Map.entry("kind", "'unsent_follow_up'"),
                                Map.entry("id", "t.id"),
                                Map.entry("at", "t.updated_at"),
                                Map.entry("lead_id", "t.lead_id"),
                                Map.entry("retry_or_skip", "false"),
                                Map.entry("handled", "false"),
                                Map.entry("acknowledged", acknowledged("unsent_follow_up", "t")),
                                Map.entry("stage", "l.stage"),
                                Map.entry("workflow_version_id", "l.workflow_version_id"),
                                Map.entry("stage_entry_id", "t.stage_entry_id"),
                                Map.entry("attempt", "t.attempt"),
                                Map.entry("code", "t.reason")),
                        "northstar.timers t join northstar.leads l"
                                + " on l.tenant_id = t.tenant_id and l.id = t.lead_id and l.deleted_at is null",
                        "t.tenant_id = :tenant and t.type = 'follow_up' and t.status = 'done' and t.reason is not null"));

        // A send Meta accepted and later reported failed: its failed message.status.
        sources.put(
                Kind.DELIVERY_FAILED,
                select(
                        Map.ofEntries(
                                Map.entry("kind", "'delivery_failed'"),
                                Map.entry("id", "e.id"),
                                Map.entry("at", "e.received_at"),
                                Map.entry("lead_id", "e.lead_id"),
                                Map.entry("retry_or_skip", "false"),
                                Map.entry("handled", "false"),
                                Map.entry("acknowledged", acknowledged("delivery_failed", "e")),
                                Map.entry("stage", "l.stage"),
                                Map.entry("workflow_version_id", "l.workflow_version_id"),
                                Map.entry("code", "e.payload ->> 'error_code'"),
                                Map.entry("message_id", payloadUuid("message_id")),
                                Map.entry("conversation_id", payloadUuid("conversation_id"))),
                        "northstar.events e " + LEAD.formatted("e"),
                        "e.tenant_id = :tenant and e.type = 'message.status' and e.payload ->> 'status' = 'failed'"
                                + " and " + VISIBLE.formatted("e")));

        // An engine event that failed for good.
        sources.put(
                Kind.EVENT_FAILED,
                select(
                        Map.ofEntries(
                                Map.entry("kind", "'event_failed'"),
                                Map.entry("id", "e.id"),
                                Map.entry("at", "e.processed_at"),
                                Map.entry("lead_id", "e.lead_id"),
                                Map.entry("retry_or_skip", "false"),
                                Map.entry("handled", "false"),
                                Map.entry("acknowledged", acknowledged("event_failed", "e")),
                                Map.entry("stage", "l.stage"),
                                Map.entry("workflow_version_id", "l.workflow_version_id"),
                                Map.entry("type", "e.type"),
                                Map.entry("attempts", "e.attempts"),
                                Map.entry("code", "e.error_code")),
                        "northstar.events e " + LEAD.formatted("e"),
                        "e.tenant_id = :tenant and e.outcome = 'failed' and " + VISIBLE.formatted("e")));

        // A template whose category Meta changed, for admins; acknowledged per change.
        sources.put(
                Kind.TEMPLATE_CATEGORY_CHANGED,
                select(
                        Map.ofEntries(
                                Map.entry("kind", "'template_category_changed'"),
                                Map.entry("id", "t.id"),
                                Map.entry("at", "t.category_changed_at"),
                                Map.entry("retry_or_skip", "false"),
                                Map.entry("handled", "false"),
                                Map.entry(
                                        "acknowledged",
                                        "exists (select from northstar.attention_acknowledgements k"
                                                + " where k.tenant_id = t.tenant_id"
                                                + " and k.kind = 'template_category_changed' and k.ref_id = t.id"
                                                + " and k.changed_at = t.category_changed_at)"),
                                Map.entry("changed_at", "t.category_changed_at"),
                                Map.entry("name", "t.name"),
                                Map.entry("language", "t.language"),
                                Map.entry("category", "t.category"),
                                Map.entry("previous_category", "t.previous_category")),
                        "northstar.message_templates t",
                        "t.tenant_id = :tenant and :admin and t.category_changed_at is not null"));

        // An unowned task its overdue timer found open (step 3.9c), for admins; its ID is the task's. Handled once the
        // task is done or cancelled, or has an owner (an owned task's escalation is its timeline row).
        sources.put(
                Kind.OVERDUE_TASK,
                select(
                        Map.ofEntries(
                                Map.entry("kind", "'overdue_task'"),
                                Map.entry("id", "t.id"),
                                Map.entry("at", "o.updated_at"),
                                Map.entry("lead_id", "t.lead_id"),
                                Map.entry("retry_or_skip", "false"),
                                Map.entry("handled", "(t.status <> 'open' or t.owner_membership_id is not null)"),
                                Map.entry("acknowledged", acknowledged("overdue_task", "t")),
                                Map.entry("stage", "l.stage"),
                                Map.entry("workflow_version_id", "l.workflow_version_id"),
                                Map.entry("due_at", "t.due_at")),
                        "northstar.timers o join northstar.tasks t on t.tenant_id = o.tenant_id and t.id = o.task_id"
                                + " join northstar.leads l"
                                + " on l.tenant_id = t.tenant_id and l.id = t.lead_id and l.deleted_at is null",
                        "o.tenant_id = :tenant and :admin and o.type = 'task_overdue' and o.status = 'done'"));
        return sources;
    }

    /**
     * The list, newest first: each kind's open rows after the position (its own partial index, newest first, at most
     * the limit), then the newest of them all. The time, the kind and the ID order it, so a page never repeats or skips
     * an item.
     */
    private static final String ITEMS = SOURCES.values().stream()
                    .map(source -> "(select * from (" + source + ") x"
                            + " where not x.handled and not x.acknowledged"
                            + " and (cast(:afterAt as timestamptz) is null"
                            + " or (x.at, x.kind, x.id)"
                            + " < (cast(:afterAt as timestamptz), cast(:afterKind as text), cast(:afterId as uuid)))"
                            + " order by x.at desc, x.id desc limit :limit)")
                    .collect(Collectors.joining(" union all ", "select * from (", ") u"))
            + " order by u.at desc, u.kind desc, u.id desc limit :limit";

    private static final String INSERT_ACKNOWLEDGEMENT = """
            insert into northstar.attention_acknowledgements
              (id, tenant_id, kind, ref_id, changed_at, lead_id, membership_id)
            values (?, ?, ?, ?, ?, ?, ?)
            on conflict on constraint attention_acknowledgements_one_per_item do nothing
            returning created_at""";

    private static final String ACKNOWLEDGEMENT = """
            select kind, ref_id, membership_id, created_at from northstar.attention_acknowledgements
            where tenant_id = ? and id = ?""";

    private final JdbcClient jdbc;

    AttentionRows(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** A source's row: an item, open or not, with what its kind shows (null where it has none). */
    record Row(
            Kind kind,
            UUID id,
            Instant at,
            UUID leadId,
            boolean retryOrSkip,
            boolean handled,
            boolean acknowledged,
            Instant changedAt,
            String stage,
            UUID workflowVersionId,
            String type,
            String stepAction,
            Integer stepIndex,
            String stepType,
            UUID stageEntryId,
            String stepStage,
            Integer attempts,
            Integer attempt,
            Instant lastAttemptAt,
            String errorClass,
            String code,
            UUID messageId,
            UUID conversationId,
            String name,
            String language,
            String category,
            String previousCategory,
            Instant dueAt) {}

    /** Up to limit open items after the position (null: from the newest), newest first, as the caller may see them. */
    List<Row> items(UUID tenant, boolean admin, Attention.Position after, int limit) {
        return jdbc.sql(ITEMS)
                .param("tenant", tenant)
                .param("admin", admin)
                .param("afterAt", after == null ? null : OffsetDateTime.ofInstant(after.at(), ZoneOffset.UTC))
                .param("afterKind", after == null ? null : after.kind().code())
                .param("afterId", after == null ? null : after.id())
                .param("limit", limit)
                .query((row, n) -> row(row))
                .list();
    }

    /** One row of a kind, open or not, as the caller may see it; empty when there is none. */
    Optional<Row> probe(UUID tenant, boolean admin, Kind kind, UUID id) {
        return jdbc.sql("select * from (" + SOURCES.get(kind) + ") x where x.id = :id")
                .param("tenant", tenant)
                .param("admin", admin)
                .param("id", id)
                .query((row, n) -> row(row))
                .optional();
    }

    /**
     * Records the acknowledgement, unless the item already has one (unique per item: a second one, committed or not,
     * makes this a no-op); returns when it was stored, or empty.
     */
    Optional<Instant> acknowledge(UUID tenant, UUID acknowledgementId, Row item, UUID membershipId) {
        return jdbc.sql(INSERT_ACKNOWLEDGEMENT)
                .param(acknowledgementId)
                .param(tenant)
                .param(item.kind().code())
                .param(item.id())
                .param(item.changedAt() == null ? null : OffsetDateTime.ofInstant(item.changedAt(), ZoneOffset.UTC))
                .param(item.leadId())
                .param(membershipId)
                .query((row, n) ->
                        row.getObject("created_at", OffsetDateTime.class).toInstant())
                .optional();
    }

    /** An acknowledgement as the caller sees it (acknowledgements_staff_assigned), or empty. */
    Optional<Attention.Acknowledged> acknowledgement(UUID tenant, UUID acknowledgementId) {
        return jdbc.sql(ACKNOWLEDGEMENT)
                .param(tenant)
                .param(acknowledgementId)
                .query((row, n) -> new Attention.Acknowledged(
                        acknowledgementId,
                        Kind.of(row.getString("kind"))
                                .orElseThrow(() -> new IllegalStateException("An acknowledgement of an unknown kind")),
                        row.getObject("ref_id", UUID.class),
                        row.getObject("membership_id", UUID.class),
                        row.getObject("created_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    private static Row row(ResultSet row) throws SQLException {
        return new Row(
                Kind.of(row.getString("kind"))
                        .orElseThrow(() -> new IllegalStateException("An item of an unknown kind")),
                row.getObject("id", UUID.class),
                instant(row, "at"),
                row.getObject("lead_id", UUID.class),
                row.getBoolean("retry_or_skip"),
                row.getBoolean("handled"),
                row.getBoolean("acknowledged"),
                instant(row, "changed_at"),
                row.getString("stage"),
                row.getObject("workflow_version_id", UUID.class),
                row.getString("type"),
                row.getString("step_action"),
                row.getObject("step_index", Integer.class),
                row.getString("step_type"),
                row.getObject("stage_entry_id", UUID.class),
                row.getString("step_stage"),
                row.getObject("attempts", Integer.class),
                row.getObject("attempt", Integer.class),
                instant(row, "last_attempt_at"),
                row.getString("error_class"),
                row.getString("code"),
                row.getObject("message_id", UUID.class),
                row.getObject("conversation_id", UUID.class),
                row.getString("name"),
                row.getString("language"),
                row.getString("category"),
                row.getString("previous_category"),
                instant(row, "due_at"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime at = row.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }

    /** A source's select list: each column's expression, or a typed null, in COLUMNS' order. */
    private static String select(Map<String, String> expressions, String from, String where) {
        for (String column : expressions.keySet()) {
            if (!COLUMNS.containsKey(column)) throw new IllegalStateException("Not an item column: " + column);
        }
        String list = COLUMNS.entrySet().stream()
                .map(column -> "cast(" + expressions.getOrDefault(column.getKey(), "null") + " as " + column.getValue()
                        + ") as " + column.getKey())
                .collect(Collectors.joining(", "));
        return "select " + list + " from " + from + " where " + where;
    }

    private static Map<String, String> columns(String... definitions) {
        Map<String, String> columns = new LinkedHashMap<>();
        for (String definition : definitions) {
            String[] parts = definition.split(" ", 2);
            columns.put(parts[0], parts[1]);
        }
        return columns;
    }
}
