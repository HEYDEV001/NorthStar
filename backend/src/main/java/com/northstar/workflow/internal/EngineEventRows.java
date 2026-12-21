package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Engine events as the processor reads and closes them (step 3.4a, workflow-spec.md section 6, data-model.md section
 * 6). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7), inside the caller's transaction,
 * as the system actor. Every write names the state it read (unprocessed, and for a failure the attempts it read), so a
 * row is never closed twice.
 */
@Component
class EngineEventRows {

    // Serialises the processing of one lead's events. Only the engine takes it, and it takes it before any row lock, so
    // it never waits while holding a row another transaction needs. The same key form as the workflows' lock.
    private static final String LOCK_LEAD = """
            select pg_catalog.pg_advisory_xact_lock(
              pg_catalog.hashtext('northstar.engine_events'), pg_catalog.hashtext(cast(? as text)))""";

    private static final String FIND = """
            select lead_id, processed_at is not null as processed
            from northstar.events where tenant_id = ? and id = ?""";

    // The lead's oldest unprocessed event, the one the engine processes next (events_unprocessed).
    private static final String HEAD = """
            select id, type, payload::text as payload, attempts, next_attempt_at, received_at
            from northstar.events
            where tenant_id = ? and lead_id = ? and processed_at is null
            order by received_at, id
            limit 1""";

    private static final String FINISH = """
            update northstar.events
            set processed_at = now(), outcome = ?, error_code = null, next_attempt_at = null
            where tenant_id = ? and id = ? and processed_at is null""";

    private static final String CLOSE_LEADLESS = """
            update northstar.events
            set processed_at = now(), outcome = 'no_lead', error_code = null, next_attempt_at = null
            where tenant_id = ? and id = ? and lead_id is null and processed_at is null""";

    private static final String RECORD_RETRY = """
            update northstar.events
            set attempts = attempts + 1, error_code = ?, next_attempt_at = ?
            where tenant_id = ? and id = ? and processed_at is null and attempts = ?""";

    private static final String CLOSE_FAILED = """
            update northstar.events
            set attempts = attempts + 1, error_code = ?, next_attempt_at = null, processed_at = now(), outcome = 'failed'
            where tenant_id = ? and id = ? and processed_at is null and attempts = ?""";

    // The lead's contact, conversation (null while it has none: a manual lead before the client writes), stage and
    // stage
    // entry; no row for a deleted lead or one the caller cannot see.
    private static final String LEAD_REF = """
            select contact_id, conversation_id, workflow_version_id, stage, stage_entry_id
            from northstar.leads where tenant_id = ? and id = ? and deleted_at is null""";

    // Each lead's oldest unprocessed event (the lead-less ones share a queue) that is due: never attempted and stored
    // longer ago than the grace period, or waiting for a retry due longer ago than that. The database's clock, as the
    // tenant scan's (northstar.tenants_with_unprocessed_events).
    private static final String DUE_HEADS = """
            select h.id
            from (
              select distinct on (e.lead_id) e.id, e.received_at, e.next_attempt_at
              from northstar.events e
              where e.tenant_id = ? and e.processed_at is null
              order by e.lead_id, e.received_at, e.id
            ) h
            where (h.next_attempt_at is null and h.received_at < now() - cast(? as interval))
               or h.next_attempt_at < now() - cast(? as interval)
            order by h.received_at, h.id
            limit ?""";

    /** An event as the processor finds it: its lead (null for none) and whether it is processed. */
    record Found(UUID leadId, boolean processed) {}

    /**
     * A lead's next event: its ID, type, payload (IDs and codes only, data-model.md section 6), how many attempts have
     * failed, and when its retry is due (null if none failed).
     */
    record Head(UUID id, String type, String payloadJson, int attempts, Instant nextAttemptAt, Instant receivedAt) {

        /** The payload holds IDs and codes only, but it is left out so a log line never carries it. */
        @Override
        public String toString() {
            return "Head[id=" + id + ", type=" + type + ", attempts=" + attempts + "]";
        }
    }

    /**
     * What the engine reads of a lead around an event (step 3.5a): its contact, its conversation (null while it has
     * none), its version, its stage and its stage entry (null for one entered before step 3.5a).
     */
    record LeadRef(UUID contactId, UUID conversationId, UUID workflowVersionId, String stage, UUID stageEntryId) {}

    // A returning contact's lead (step 3.10) not entered by hand, that has never left New: its only stage change is its
    // creation, which started its stage entry. Whether, never which earlier lead.
    private static final String RETURNING_NEVER_MOVED = """
            select exists (
              select 1
              from northstar.leads l
              join northstar.timeline_events created
                on created.tenant_id = l.tenant_id and created.lead_id = l.id and created.id = l.stage_entry_id
               and created.type = 'stage_changed' and created.summary = 'created'
              where l.tenant_id = ? and l.id = ? and l.deleted_at is null
                and l.stage = 'new' and l.origin <> 'manual' and l.returning_from_lead_id is not null
                and not exists (
                  select 1 from northstar.timeline_events moved
                  where moved.tenant_id = l.tenant_id and moved.lead_id = l.id and moved.type = 'stage_changed'
                    and moved.summary <> 'created'))""";

    // When the lead last came back from Needs Human by a hand back (its stage_changed row's summary is the move's
    // kind).
    private static final String HANDED_BACK_AT = """
            select max(occurred_at) from northstar.timeline_events
            where tenant_id = ? and lead_id = ? and type = 'stage_changed' and summary = 'hand_back'""";

    private final JdbcClient jdbc;

    EngineEventRows(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Takes the lead's processing lock until the transaction ends. */
    void lockLead(UUID leadId) {
        jdbc.sql(LOCK_LEAD)
                .param(leadId.toString())
                .query((row, n) -> Boolean.TRUE)
                .single();
    }

    /** When the lead was last handed back (step 4.5b), or null if it never was. */
    Instant handedBackAt(UUID leadId) {
        OffsetDateTime at = jdbc.sql(HANDED_BACK_AT)
                .param(tenant())
                .param(leadId)
                .query((row, n) -> row.getObject(1, OffsetDateTime.class))
                .list()
                .getFirst();
        return at == null ? null : at.toInstant();
    }

    /** The current tenant's event: empty if it has none with this ID (another tenant's included, P9). */
    Optional<Found> find(UUID eventId) {
        return jdbc.sql(FIND)
                .param(tenant())
                .param(Objects.requireNonNull(eventId, "eventId"))
                .query((row, n) -> new Found(row.getObject("lead_id", UUID.class), row.getBoolean("processed")))
                .optional();
    }

    /** The lead's oldest unprocessed event, if any. */
    Optional<Head> head(UUID leadId) {
        return jdbc.sql(HEAD)
                .param(tenant())
                .param(leadId)
                .query((row, n) -> new Head(
                        row.getObject("id", UUID.class),
                        row.getString("type"),
                        row.getString("payload"),
                        row.getInt("attempts"),
                        instant(row.getObject("next_attempt_at", OffsetDateTime.class)),
                        instant(row.getObject("received_at", OffsetDateTime.class))))
                .optional();
    }

    /** Closes a processed event with its outcome, clearing a failed attempt's code. */
    void finish(UUID eventId, EventOutcome outcome) {
        int closed = jdbc.sql(FINISH)
                .param(outcome.code())
                .param(tenant())
                .param(eventId)
                .update();
        // The lead's lock is held, and only the engine closes events.
        if (closed != 1) throw new IllegalStateException("An event was processed twice");
    }

    /** Closes a lead-less event as {@code no_lead}; false if it is processed already. */
    boolean closeLeadless(UUID eventId) {
        return jdbc.sql(CLOSE_LEADLESS).param(tenant()).param(eventId).update() == 1;
    }

    /** Records a failed attempt that will be retried at {@code nextAttemptAt}; false if the row moved on meanwhile. */
    boolean recordRetry(UUID eventId, int attemptsRead, String errorCode, Instant nextAttemptAt) {
        return jdbc.sql(RECORD_RETRY)
                        .param(errorCode)
                        .param(OffsetDateTime.ofInstant(nextAttemptAt, ZoneOffset.UTC))
                        .param(tenant())
                        .param(eventId)
                        .param(attemptsRead)
                        .update()
                == 1;
    }

    /** Closes an event whose last attempt failed as {@code failed}; false if the row moved on meanwhile. */
    boolean closeFailed(UUID eventId, int attemptsRead, String errorCode) {
        return jdbc.sql(CLOSE_FAILED)
                        .param(errorCode)
                        .param(tenant())
                        .param(eventId)
                        .param(attemptsRead)
                        .update()
                == 1;
    }

    /** The lead as the engine reads it around an event; empty for a deleted lead. A plain read, with no lock. */
    Optional<LeadRef> lead(UUID leadId) {
        return lead(leadId, false);
    }

    /**
     * The lead, its row locked ({@code for no key update}, as its moves lock it) until the transaction ends (step 3.9c):
     * taken after its contact and conversation, for every event, so the engine reads its assignee and changes its tasks
     * and timers under it (workflow-spec.md section 6).
     */
    Optional<LeadRef> lockLeadRow(UUID leadId) {
        return lead(leadId, true);
    }

    private Optional<LeadRef> lead(UUID leadId, boolean lock) {
        return jdbc.sql(lock ? LEAD_REF + "\nfor no key update" : LEAD_REF)
                .param(tenant())
                .param(leadId)
                .query((row, n) -> new LeadRef(
                        row.getObject("contact_id", UUID.class),
                        row.getObject("conversation_id", UUID.class),
                        row.getObject("workflow_version_id", UUID.class),
                        row.getString("stage"),
                        row.getObject("stage_entry_id", UUID.class)))
                .optional();
    }

    /**
     * Whether the lead is a returning contact's (step 3.10, W2), not entered by hand, and has never left New since it
     * was created (a take over's Needs Human and its hand back included): the lead the engine moves on to Qualifying at
     * a client's message.
     */
    boolean returningNeverMoved(UUID leadId) {
        return jdbc.sql(RETURNING_NEVER_MOVED)
                .param(tenant())
                .param(leadId)
                .query(Boolean.class)
                .single();
    }

    /** The IDs of the tenant's due heads (see {@link #DUE_HEADS}), oldest first, at most {@code limit}. */
    List<UUID> dueHeads(Duration grace, int limit) {
        return jdbc.sql(DUE_HEADS)
                .param(tenant())
                .param(grace.toString())
                .param(grace.toString())
                .param(limit)
                .query(UUID.class)
                .list();
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }

    private static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }
}
