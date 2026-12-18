package com.northstar.workflow.internal;

import static com.northstar.workflow.internal.ConfigFormatV1.JUNK;
import static com.northstar.workflow.internal.ConfigFormatV1.LOST;
import static com.northstar.workflow.internal.ConfigFormatV1.NEEDS_HUMAN;

import com.northstar.workflow.LeadMoves.LeadStage;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The one writer of stage changes (step 3.3, workflow-spec.md section 3; data-model.md sections 6 and 10): it reads a
 * lead as the caller sees it, with the fields its exits' conditions read (step 3.4b), changes its stage in one update
 * that checks the version it read (P7), and writes the change's {@code stage_changed} timeline row. Native SQL with bind parameters and an explicit tenant filter on top of
 * RLS (D7), inside the caller's transaction.
 *
 * <p>The update locks only the lead's row, and as a no-key update (contact_id and id never change), so the foreign key
 * checks of rows referencing the lead never wait for it. A change's time is the database's clock at the update
 * ({@code clock_timestamp()}), so several changes in one transaction keep their order on the timeline; a lead's
 * creation row takes the lead's own creation time.
 */
@Component
class StageChanges {

    static final String STAGE_CHANGED = "stage_changed";

    private static final String LEAD = """
            select id, contact_id, workflow_version_id, stage, previous_stage, stage_entered_at, closed_at, version,
                   stage_entry_id, previous_stage_entry_id, service, budget_paise, event_date, event_time, location, origin, score, band,
                   requirements::text as requirements
            from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null""";

    // The contact's other open lead, as the caller sees it (a staff member only their own; the one-open-lead index is
    // the backstop for the rest).
    private static final String OTHER_OPEN_LEAD = """
            select exists (
              select 1 from northstar.leads
              where tenant_id = ? and contact_id = ? and id <> ? and closed_at is null and deleted_at is null)""";

    // A member's move out of Junk (a restore, or an admin's forced move, step 4.6a): the lead's stage_changed rows,
    // which
    // are insert-only, with a member as actor and from 'junk'.
    private static final String MEMBER_MOVED_OUT_OF_JUNK = """
            select exists (
              select 1 from northstar.timeline_events
              where tenant_id = ? and lead_id = ? and type = 'stage_changed' and actor_type = 'staff'
                and data->>'from' = 'junk')""";

    // closed_at is kept between two closing stages, set on entering one, and cleared on leaving one
    // (leads_closed_in_closing_stage). previous_stage is set exactly in Needs Human
    // (leads_previous_stage_in_needs_human), and with it the stage entry left for it (step 3.5a).
    private static final String MOVE = """
            update northstar.leads
            set stage = ?, previous_stage = ?, stage_entered_at = clock_timestamp(), version = version + 1,
                closed_at = case when cast(? as boolean) then coalesce(closed_at, clock_timestamp()) end,
                lost_reason = ?, junk_rule_id = ?, stage_entry_id = ?, previous_stage_entry_id = ?
            where tenant_id = ? and id = ? and version = ? and stage = ? and deleted_at is null
            returning stage_entered_at, closed_at, version""";

    // An admin's migration (step 3.11): the same stage, open and not deleted, in a new entry of the target version. The
    // database's NSL01 rule (leads_workflow_version_migrated_only) allows only this, to the workflow's current version.
    private static final String MIGRATE = """
            update northstar.leads
            set workflow_version_id = ?, stage_entry_id = ?, stage_entered_at = clock_timestamp(),
                version = version + 1
            where tenant_id = ? and id = ? and version = ? and stage = ? and closed_at is null and deleted_at is null
            returning stage_entered_at, closed_at, version""";

    private static final String INSERT_ROW = """
            insert into northstar.timeline_events
              (id, tenant_id, lead_id, contact_id, type, actor_type, actor_membership_id, ref_table, ref_id, summary,
               data, occurred_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), coalesce(cast(? as timestamptz), now()))""";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    StageChanges(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * A lead as a move reads it. previousStage is set only in Needs Human, closedAt only in a closing stage; fields are
     * what its exits' conditions read, as of the same version. stageEntryId is its current stage entry (step 3.5a; null
     * for one entered before it), and previousStageEntryId the entry it left for Needs Human, set only there.
     */
    record LeadRow(
            UUID id,
            UUID contactId,
            UUID workflowVersionId,
            String stage,
            String previousStage,
            Instant stageEnteredAt,
            Instant closedAt,
            int version,
            UUID stageEntryId,
            UUID previousStageEntryId,
            Fields fields) {

        LeadRow {
            Objects.requireNonNull(fields, "fields");
        }

        LeadStage view() {
            return new LeadStage(id, workflowVersionId, stage, previousStage, stageEnteredAt, closedAt, version);
        }
    }

    /**
     * The lead fields a condition reads (workflow-spec.md section 7): service, budget (paise), event date and time,
     * location, origin (a condition's {@code source}), score, band, and the requirements as stored JSON text. Their
     * values are the client's, so they never appear in a log or an exception.
     */
    record Fields(
            String service,
            Long budgetPaise,
            LocalDate eventDate,
            LocalTime eventTime,
            String location,
            String origin,
            Integer score,
            String band,
            String requirements) {

        @Override
        public String toString() {
            return "Fields[...]";
        }
    }

    /** A change made: the lead before it, and after it. */
    record Applied(LeadRow before, LeadRow after) {}

    /** Who a timeline row names: a staff actor (an admin or a staff member) by membership, any other by type only. */
    record Actor(String type, UUID membershipId) {

        Actor {
            Objects.requireNonNull(type, "type");
            if (type.equals("staff") != (membershipId != null)) {
                throw new IllegalArgumentException("A staff actor, and only one, names its membership");
            }
        }

        static Actor staff(UUID membershipId) {
            return new Actor("staff", Objects.requireNonNull(membershipId, "membershipId"));
        }

        static Actor of(String type) {
            return new Actor(type, null);
        }
    }

    /** What caused a change, for its timeline row: the section 6 event type (or null), and the row it references. */
    record Cause(String trigger, String refTable, UUID refId) {

        Cause {
            if ((refTable == null) != (refId == null))
                throw new IllegalArgumentException("A ref has a table and an ID");
        }
    }

    /** The lead as the caller sees it: empty for one they cannot see, a deleted one or none. */
    Optional<LeadRow> read(UUID tenant, UUID leadId) {
        return jdbc.sql(LEAD).param(tenant).param(leadId).query(LEAD_ROW).optional();
    }

    /**
     * {@link #read}, locking the lead's row as its own moves do (a no-key update lock), so the lead cannot move until the
     * caller's transaction ends (step 3.7b: an approval decision, which locks the lead before its action).
     */
    Optional<LeadRow> lock(UUID tenant, UUID leadId) {
        return jdbc.sql(LEAD + "\nfor no key update")
                .param(tenant)
                .param(leadId)
                .query(LEAD_ROW)
                .optional();
    }

    /**
     * Whether a member has ever moved this lead out of Junk (step 4.6a: a restore, or an admin's forced move), after
     * which its filter rules never run again (workflow-spec.md section 5).
     */
    boolean memberMovedOutOfJunk(UUID tenant, UUID leadId) {
        return Boolean.TRUE.equals(jdbc.sql(MEMBER_MOVED_OUT_OF_JUNK)
                .param(tenant)
                .param(leadId)
                .query(Boolean.class)
                .single());
    }

    /** Whether the contact has an open lead other than this one that the caller can see. */
    boolean otherOpenLead(UUID tenant, UUID contactId, UUID leadId) {
        return Boolean.TRUE.equals(jdbc.sql(OTHER_OPEN_LEAD)
                .param(tenant)
                .param(contactId)
                .param(leadId)
                .query(Boolean.class)
                .single());
    }

    /**
     * Moves the lead from the stage and version it was read at to {@code to}. Empty when it changed meanwhile (another
     * version or stage, or deleted): nothing is written. A re-opened lead whose contact has another open lead fails the
     * update and the caller's transaction (the one-open-lead index, a {@code DuplicateKeyException}).
     *
     * <p>rowId is the ID of the change's timeline row, which the caller writes with {@link #recordChange}: it is the new
     * stage entry (step 3.5a, workflow-spec.md section 2), except that a hand back restores the entry the lead left for
     * Needs Human, so the stage's steps do not run again.
     */
    Optional<Applied> move(
            UUID tenant, LeadRow lead, String to, MoveKind kind, String reason, String ruleId, UUID rowId) {
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(rowId, "rowId");
        if (to.equals(lead.stage())) throw new IllegalArgumentException("A move changes the stage");
        UUID entry =
                kind == MoveKind.HAND_BACK && lead.previousStageEntryId() != null ? lead.previousStageEntryId() : rowId;
        UUID previousEntry = NEEDS_HUMAN.equals(to) ? lead.stageEntryId() : null;
        return jdbc.sql(MOVE)
                .param(to)
                .param(NEEDS_HUMAN.equals(to) ? lead.stage() : null)
                .param(WorkflowGraph.isClosing(to))
                .param(LOST.equals(to) ? reason : null)
                .param(JUNK.equals(to) && kind == MoveKind.FILTER_RULE ? ruleId : null)
                .param(entry)
                .param(previousEntry)
                .param(tenant)
                .param(lead.id())
                .param(lead.version())
                .param(lead.stage())
                .query((row, n) -> new Applied(
                        lead,
                        new LeadRow(
                                lead.id(),
                                lead.contactId(),
                                lead.workflowVersionId(),
                                to,
                                NEEDS_HUMAN.equals(to) ? lead.stage() : null,
                                instant(row.getObject("stage_entered_at", OffsetDateTime.class)),
                                instant(row.getObject("closed_at", OffsetDateTime.class)),
                                row.getInt("version"),
                                entry,
                                previousEntry,
                                lead.fields())))
                .optional();
    }

    /**
     * Migrates the open lead, read at this version, to the target workflow version in the same stage (step 3.11): a new
     * stage entry, rowId, which is the ID of the {@link #recordMigrated} row the caller writes. Empty when it changed
     * meanwhile (another version or stage, closed or deleted): nothing is written.
     */
    Optional<Applied> migrate(UUID tenant, LeadRow lead, UUID targetVersionId, UUID rowId) {
        Objects.requireNonNull(targetVersionId, "targetVersionId");
        Objects.requireNonNull(rowId, "rowId");
        return jdbc.sql(MIGRATE)
                .param(targetVersionId)
                .param(rowId)
                .param(tenant)
                .param(lead.id())
                .param(lead.version())
                .param(lead.stage())
                .query((row, n) -> new Applied(
                        lead,
                        new LeadRow(
                                lead.id(),
                                lead.contactId(),
                                targetVersionId,
                                lead.stage(),
                                lead.previousStage(),
                                instant(row.getObject("stage_entered_at", OffsetDateTime.class)),
                                instant(row.getObject("closed_at", OffsetDateTime.class)),
                                row.getInt("version"),
                                rowId,
                                lead.previousStageEntryId(),
                                lead.fields())))
                .optional();
    }

    /**
     * A migration's {@code stage_changed} row (kind {@code migrated}, step 3.11) with this ID: from and to are the same
     * stage, workflow_version_id the target, and from_workflow_version_id the version the lead left. Returns it.
     */
    UUID recordMigrated(UUID id, UUID tenant, Applied change, Actor actor, Cause cause) {
        ObjectNode data = json.createObjectNode();
        data.put("from", change.before().stage());
        data.put("to", change.after().stage());
        data.put("trigger", cause.trigger());
        data.putNull("reason");
        data.put("forced", false);
        data.put("workflow_version_id", change.after().workflowVersionId().toString());
        data.put("from_workflow_version_id", change.before().workflowVersionId().toString());
        data.put("lead_version", change.after().version());
        return insert(
                id,
                tenant,
                change.after().id(),
                change.after().contactId(),
                actor,
                cause,
                MoveKind.MIGRATED,
                data,
                change.after().stageEnteredAt());
    }

    /** The change's timeline row (data-model.md section 10), with this ID. Returns it. */
    UUID recordChange(
            UUID id,
            UUID tenant,
            Applied change,
            MoveKind kind,
            Actor actor,
            Cause cause,
            String reason,
            String ruleId) {
        ObjectNode data = json.createObjectNode();
        data.put("from", change.before().stage());
        data.put("to", change.after().stage());
        data.put("trigger", cause.trigger());
        data.put("reason", reason);
        if (kind == MoveKind.FILTER_RULE) data.put("rule_id", ruleId);
        data.put("forced", kind == MoveKind.FORCED);
        data.put("workflow_version_id", change.after().workflowVersionId().toString());
        data.put("lead_version", change.after().version());
        return insert(
                id,
                tenant,
                change.after().id(),
                change.after().contactId(),
                actor,
                cause,
                kind,
                data,
                change.after().stageEnteredAt());
    }

    /**
     * A new lead's first row (— → New, kind {@code created}), in the transaction that creates it, at the lead's own
     * creation time, with this ID: the lead's first stage entry (step 3.5a), which the caller inserted it with. A
     * returning contact's lead (step 3.10, W2) adds {@code returning: true}, never naming the earlier lead. Returns it.
     */
    UUID recordCreated(
            UUID id,
            UUID tenant,
            UUID leadId,
            UUID contactId,
            UUID workflowVersionId,
            String stage,
            boolean returning,
            Actor actor,
            Cause cause) {
        ObjectNode data = json.createObjectNode();
        data.putNull("from");
        data.put("to", stage);
        data.put("trigger", cause.trigger());
        data.putNull("reason");
        data.put("forced", false);
        data.put("workflow_version_id", workflowVersionId.toString());
        data.put("lead_version", 0);
        if (returning) data.put("returning", true);
        return insert(id, tenant, leadId, contactId, actor, cause, MoveKind.CREATED, data, null);
    }

    private UUID insert(
            UUID id,
            UUID tenant,
            UUID leadId,
            UUID contactId,
            Actor actor,
            Cause cause,
            MoveKind kind,
            ObjectNode data,
            Instant occurredAt) {
        Objects.requireNonNull(id, "id");
        jdbc.sql(INSERT_ROW)
                .param(id)
                .param(tenant)
                .param(leadId)
                .param(contactId)
                .param(STAGE_CHANGED)
                .param(actor.type())
                .param(actor.membershipId())
                .param(cause.refTable())
                .param(cause.refId())
                .param(kind.code())
                .param(json.writeValueAsString(data))
                .param(occurredAt == null ? null : OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC))
                .update();
        return id;
    }

    private static final RowMapper<LeadRow> LEAD_ROW = (row, n) -> new LeadRow(
            row.getObject("id", UUID.class),
            row.getObject("contact_id", UUID.class),
            row.getObject("workflow_version_id", UUID.class),
            row.getString("stage"),
            row.getString("previous_stage"),
            instant(row.getObject("stage_entered_at", OffsetDateTime.class)),
            instant(row.getObject("closed_at", OffsetDateTime.class)),
            row.getInt("version"),
            row.getObject("stage_entry_id", UUID.class),
            row.getObject("previous_stage_entry_id", UUID.class),
            new Fields(
                    row.getString("service"),
                    row.getObject("budget_paise", Long.class),
                    row.getObject("event_date", LocalDate.class),
                    row.getObject("event_time", LocalTime.class),
                    row.getString("location"),
                    row.getString("origin"),
                    row.getObject("score", Integer.class),
                    row.getString("band"),
                    row.getString("requirements")));

    private static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }
}
