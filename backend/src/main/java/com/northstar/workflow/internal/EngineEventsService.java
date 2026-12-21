package com.northstar.workflow.internal;

import com.northstar.jobs.Jobs;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.LeadOrigin;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link EngineEvents} (steps 2.4b, 2.5, 2.7, 2.9c, 3.3, 3.4a and 4.4a): {@code insert ... on conflict (tenant_id, dedupe_key)
 * do nothing} (P1), native SQL with bind parameters and the tenant bound explicitly, inside the caller's transaction.
 * Every event stored queues its processing job ({@link ProcessEngineEvent}), created only once the caller's transaction
 * commits ({@link Jobs}); a duplicate queues nothing.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class EngineEventsService implements EngineEvents {

    static final String MESSAGE_RECEIVED = "message.received";
    static final String OPTOUT_RECEIVED = "optout.received";
    static final String MESSAGE_STATUS = "message.status";

    /** A client's voice note's or image's download has ended (step 4.5b). */
    static final String MESSAGE_MEDIA = "message.media";

    static final String STAFF_ACTION = "staff.action";
    static final String MOVE_STAGE = "move_stage";

    /** A member's rejection of an action waiting for review that moved its lead to Needs Human (step 3.7b). */
    static final String REJECT = "reject";

    /** A member's Retry and Skip of a stopped step (step 3.8b). */
    static final String RETRY_STEP = StepResolutionKind.RETRY_STEP.code();

    static final String SKIP_STEP = StepResolutionKind.SKIP_STEP.code();

    /** An admin's migration of a lead to its workflow's current version (step 3.11). */
    static final String MIGRATE = "migrate";

    static final String LEAD_CREATED = "lead.created";
    static final String ACTION_SUCCEEDED = ConfigFormatV2.ACTION_SUCCEEDED;
    static final String ACTION_FAILED = ConfigFormatV2.ACTION_FAILED;
    static final String TIMER_FIRED = "timer.fired";

    /** An AI turn's events (step 4.4a). */
    static final String FIELDS_EXTRACTED = "ai.fields_extracted";

    static final String ESCALATION = "ai.escalation";

    /** The events check allows 1 to 300 characters. */
    static final int MAX_DEDUPE_KEY_LENGTH = 300;

    private static final String INSERT_EVENT = """
            insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload)
            values (?, ?, ?, ?, cast(? as jsonb))
            on conflict on constraint events_dedupe_key do nothing
            returning id""";

    private static final String INSERT_EVENT_WITH_ID = """
            insert into northstar.events (id, tenant_id, lead_id, type, dedupe_key, payload)
            values (?, ?, ?, ?, ?, cast(? as jsonb))
            on conflict on constraint events_dedupe_key do nothing""";

    // The contact's open lead as the caller sees it: leads_staff_assigned shows a staff member only their own.
    private static final String OPEN_LEAD = """
            select id from northstar.leads
            where tenant_id = ? and contact_id = ? and closed_at is null and deleted_at is null""";

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Jobs jobs;

    EngineEventsService(JdbcClient jdbc, JsonMapper json, Jobs jobs) {
        this.jdbc = jdbc;
        this.json = json;
        this.jobs = jobs;
    }

    @Override
    public boolean recordMessageReceived(MessageReceived event) {
        Objects.requireNonNull(event, "event");
        String dedupeKey = MESSAGE_RECEIVED + ":" + event.providerMessageId();
        if (dedupeKey.length() > MAX_DEDUPE_KEY_LENGTH) throw new IllegalArgumentException("Dedupe key too long");

        // IDs, fixed codes and WhatsApp's timestamp only (the record has nothing else to give).
        ObjectNode payload = json.createObjectNode();
        payload.put("webhook_event_id", event.webhookEventId().toString());
        payload.put("contact_id", event.contactId().toString());
        payload.put("conversation_id", event.conversationId().toString());
        payload.put("message_id", event.messageId().toString());
        payload.put("message_type", event.messageType());
        payload.put("lead", event.lead().code());
        payload.put("sent_at", event.sentAt().toString());

        return insert(event.leadId(), MESSAGE_RECEIVED, dedupeKey, payload);
    }

    @Override
    public boolean recordOptOutReceived(OptOutReceived event) {
        Objects.requireNonNull(event, "event");
        String dedupeKey = OPTOUT_RECEIVED + ":" + event.providerMessageId();
        if (dedupeKey.length() > MAX_DEDUPE_KEY_LENGTH) throw new IllegalArgumentException("Dedupe key too long");

        // IDs, a fixed code and WhatsApp's timestamp only: never the text, and not the keyword it matched.
        ObjectNode payload = json.createObjectNode();
        payload.put("webhook_event_id", event.webhookEventId().toString());
        payload.put("contact_id", event.contactId().toString());
        payload.put("conversation_id", event.conversationId().toString());
        payload.put("message_id", event.messageId().toString());
        payload.put("lead", event.lead().code());
        payload.put("sent_at", event.sentAt().toString());

        return insert(event.leadId(), OPTOUT_RECEIVED, dedupeKey, payload);
    }

    @Override
    public boolean recordMessageStatus(MessageStatus event) {
        Objects.requireNonNull(event, "event");
        String dedupeKey = MESSAGE_STATUS + ":" + event.providerMessageId() + ":" + event.status();
        if (dedupeKey.length() > MAX_DEDUPE_KEY_LENGTH) throw new IllegalArgumentException("Dedupe key too long");

        // IDs, fixed codes and Meta's timestamp only: never Meta's error title, message or details.
        ObjectNode payload = json.createObjectNode();
        payload.put("webhook_event_id", event.webhookEventId().toString());
        payload.put("contact_id", event.contactId().toString());
        payload.put("conversation_id", event.conversationId().toString());
        payload.put("message_id", event.messageId().toString());
        payload.put("status", event.status());
        if (event.errorCode() != null) payload.put("error_code", event.errorCode());
        payload.put("status_at", event.statusAt().toString());

        // On the message's own lead (step 3.5b), so the engine processes it with the lead's events; none, no_lead.
        return insert(event.leadId(), MESSAGE_STATUS, dedupeKey, payload);
    }

    @Override
    public boolean recordStaffAction(StaffAction event) {
        Objects.requireNonNull(event, "event");
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Staff actions are recorded for admins and staff only");
        }
        UUID tenant = context.tenantId();
        Optional<UUID> lead = jdbc.sql(OPEN_LEAD)
                .param(tenant)
                .param(event.contactId())
                .query(UUID.class)
                .optional();
        if (lead.isEmpty()) return false;
        String dedupeKey = STAFF_ACTION + ":" + event.kind().code() + ":" + event.conversationId() + ":"
                + ChronoUnit.MICROS.between(Instant.EPOCH, event.takeOverAt());

        // IDs, fixed codes, a count and a time only.
        ObjectNode payload = json.createObjectNode();
        payload.put("action", event.kind().code());
        payload.put("reason", event.kind().reason());
        payload.put("conversation_id", event.conversationId().toString());
        payload.put("contact_id", event.contactId().toString());
        payload.put("membership_id", event.membershipId().toString());
        payload.put("cancelled_sends", event.cancelledSends());
        payload.put("at", event.at().toString());

        return insert(tenant, lead.get(), STAFF_ACTION, dedupeKey, payload);
    }

    @Override
    public UUID recordStageMove(StageMove event) {
        Objects.requireNonNull(event, "event");
        return recordMove(
                STAFF_ACTION + ":" + MOVE_STAGE + ":" + event.leadId() + ":" + event.leadVersion(),
                MOVE_STAGE,
                null,
                event);
    }

    @Override
    public UUID recordRejection(UUID actionId, StageMove move) {
        Objects.requireNonNull(actionId, "actionId");
        Objects.requireNonNull(move, "move");
        return recordMove(STAFF_ACTION + ":" + REJECT + ":" + actionId, REJECT, actionId, move);
    }

    /** A member's move already made, as staff.action with this action (and the action decided, for a rejection). */
    private UUID recordMove(String dedupeKey, String action, UUID actionId, StageMove event) {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Stage moves are recorded for admins and staff only");
        }

        // IDs, stage keys, fixed codes, a number and a time only.
        ObjectNode payload = json.createObjectNode();
        payload.put("action", action);
        if (actionId != null) payload.put("action_id", actionId.toString());
        payload.put("from", event.from());
        payload.put("to", event.to());
        payload.put("move", event.move());
        payload.put("reason", event.reason());
        payload.put("forced", event.forced());
        payload.put("membership_id", event.membershipId().toString());
        payload.put("lead_version", event.leadVersion());
        payload.put("at", event.at().toString());

        UUID id = UUID.randomUUID();
        UUID tenant = context.tenantId();
        int inserted = jdbc.sql(INSERT_EVENT_WITH_ID)
                .param(id)
                .param(tenant)
                .param(event.leadId())
                .param(STAFF_ACTION)
                .param(dedupeKey)
                .param(json.writeValueAsString(payload))
                .update();
        // The key names the lead's version after the move, or the action decided, which only this move made.
        if (inserted != 1) throw new IllegalStateException("A stage move was recorded twice");
        queue(tenant, id);
        return id;
    }

    @Override
    public void recordStepResolution(UUID eventId, StepResolution event) {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(event, "event");
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("A step's Retry or Skip is recorded for admins and staff only");
        }

        // IDs, fixed codes, a number and a time only.
        ObjectNode payload = json.createObjectNode();
        payload.put("action", event.kind().code());
        payload.put("item_kind", event.itemKind());
        payload.put("item_id", event.itemId().toString());
        payload.put("stage_entry_id", event.stageEntryId().toString());
        payload.put("step_index", event.stepIndex());
        payload.put("membership_id", event.membershipId().toString());
        payload.put("at", event.at().toString());
        if (event.actionId() != null) {
            payload.put("action_id", event.actionId().toString());
            if (event.replacesActionId() == null) payload.putNull("replaces_action_id");
            else payload.put("replaces_action_id", event.replacesActionId().toString());
            payload.put("action_status", event.actionStatus());
        }
        if (event.reason() != null) payload.put("reason", event.reason().code());

        UUID tenant = context.tenantId();
        int inserted = jdbc.sql(INSERT_EVENT_WITH_ID)
                .param(eventId)
                .param(tenant)
                .param(event.leadId())
                .param(STAFF_ACTION)
                .param(STAFF_ACTION + ":" + event.kind().code() + ":" + eventId)
                .param(json.writeValueAsString(payload))
                .update();
        // The key names the event's own new ID.
        if (inserted != 1) throw new IllegalStateException("A step's Retry or Skip was recorded twice");
        queue(tenant, eventId);
    }

    /**
     * Records {@code staff.action} for an admin's migration of a lead (step 3.11, workflow-spec.md section 16), already
     * made, on the lead, under the dedupe key {@code staff.action:migrate:<lead>:<the lead's version after it>}, unique
     * for each migration. The engine processes it as a move already made in the same stage: the new entry's steps are
     * already skipped, so it starts the entry's timers. Only an admin records one. Returns the event's ID.
     */
    UUID recordMigration(
            UUID leadId, UUID fromVersionId, UUID toVersionId, UUID membershipId, int leadVersion, Instant at) {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN) throw new IllegalStateException("Only an admin migrates a lead");

        // IDs, a fixed code, a number and a time only.
        ObjectNode payload = json.createObjectNode();
        payload.put("action", MIGRATE);
        payload.put("from_workflow_version_id", fromVersionId.toString());
        payload.put("to_workflow_version_id", toVersionId.toString());
        payload.put("membership_id", membershipId.toString());
        payload.put("lead_version", leadVersion);
        payload.put("at", at.toString());

        UUID id = UUID.randomUUID();
        UUID tenant = context.tenantId();
        int inserted = jdbc.sql(INSERT_EVENT_WITH_ID)
                .param(id)
                .param(tenant)
                .param(leadId)
                .param(STAFF_ACTION)
                .param(STAFF_ACTION + ":" + MIGRATE + ":" + leadId + ":" + leadVersion)
                .param(json.writeValueAsString(payload))
                .update();
        // The key names the lead's version after the migration, which only this migration made.
        if (inserted != 1) throw new IllegalStateException("A migration was recorded twice");
        queue(tenant, id);
        return id;
    }

    @Override
    public boolean recordLeadCreated(LeadCreated event) {
        Objects.requireNonNull(event, "event");
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("A lead entered by hand is recorded for admins and staff only");
        }
        String dedupeKey = LEAD_CREATED + ":" + event.leadId();

        // IDs, a fixed code and a time only.
        ObjectNode payload = json.createObjectNode();
        payload.put("origin", LeadOrigin.MANUAL.code());
        payload.put("membership_id", event.membershipId().toString());
        payload.put("at", event.at().toString());

        return insert(context.tenantId(), event.leadId(), LEAD_CREATED, dedupeKey, payload);
    }

    @Override
    public boolean recordFieldsExtracted(FieldsExtracted event) {
        Objects.requireNonNull(event, "event");
        return insertTurn(FIELDS_EXTRACTED, event.leadId(), event.stageEntryId(), event.actionId(), null);
    }

    @Override
    public boolean recordEscalation(Escalation event) {
        Objects.requireNonNull(event, "event");
        return insertTurn(ESCALATION, event.leadId(), event.stageEntryId(), event.actionId(), event.reason());
    }

    @Override
    public boolean recordMediaEnded(MediaEnded event) {
        Objects.requireNonNull(event, "event");
        UUID tenant = systemTenant();
        // The message's own event says which lead it opened or joined, as messages.lead_id is null on an inbound one.
        Optional<ReceivedOn> received = jdbc.sql("""
                        select lead_id, payload ->> 'contact_id' as contact_id,
                               payload ->> 'conversation_id' as conversation_id
                        from northstar.events where tenant_id = ? and dedupe_key = ?""")
                .param(tenant)
                .param(MESSAGE_RECEIVED + ":" + event.providerMessageId())
                .query((rs, n) -> new ReceivedOn(
                        rs.getObject("lead_id", UUID.class),
                        rs.getString("contact_id"),
                        rs.getString("conversation_id")))
                .optional();
        ObjectNode payload = json.createObjectNode();
        payload.put("message_id", event.messageId().toString());
        payload.put("message_type", event.messageType());
        payload.put("outcome", event.outcome().code());
        received.ifPresent(on -> {
            if (on.contactId() != null) payload.put("contact_id", on.contactId());
            if (on.conversationId() != null) payload.put("conversation_id", on.conversationId());
        });
        return insert(
                tenant,
                received.map(ReceivedOn::leadId).orElse(null),
                MESSAGE_MEDIA,
                MESSAGE_MEDIA + ":" + event.messageId(),
                payload);
    }

    private record ReceivedOn(UUID leadId, String contactId, String conversationId) {}

    @Override
    public boolean mediaPending(Collection<UUID> messageIds) {
        Objects.requireNonNull(messageIds, "messageIds");
        UUID tenant = systemTenant();
        if (messageIds.isEmpty()) return false;
        // Both by their unique keys. An ended download records its event no later than it closes, so an action that has
        // ended without one is from before step 4.5b, and nothing waits for it.
        return Boolean.TRUE.equals(jdbc.sql("""
                        select exists (
                          select from unnest(cast(? as uuid[])) as x(message_id)
                          join northstar.actions a
                            on a.tenant_id = ? and a.idempotency_key = ? || x.message_id::text
                          where a.status in ('pending', 'processing', 'needs_review', 'paused')
                            and not exists (
                              select from northstar.events e
                              where e.tenant_id = a.tenant_id
                                and e.dedupe_key = ? || ':' || x.message_id::text))""")
                .param(messageIds.stream().map(UUID::toString).toArray(String[]::new))
                .param(tenant)
                .param(MEDIA_DOWNLOAD_KEY)
                .param(MESSAGE_MEDIA)
                .query(Boolean.class)
                .single());
    }

    @Override
    public boolean turnRecorded(UUID leadId, UUID stageEntryId, String turnKey) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(stageEntryId, "stageEntryId");
        Objects.requireNonNull(turnKey, "turnKey");
        UUID tenant = systemTenant();
        // The stage entry's actions (actions_stage_entry), as turnsRecorded reads them.
        return Boolean.TRUE.equals(jdbc.sql("""
                        select exists (
                          select from northstar.actions a
                          where a.tenant_id = ? and a.stage_entry_id = ? and a.lead_id = ?
                            and (a.idempotency_key = ? or starts_with(a.idempotency_key, ? || ':'))
                            and exists (
                              select from northstar.events e
                              where e.tenant_id = a.tenant_id
                                and e.dedupe_key in (? || ':' || a.lead_id::text || ':' || a.id::text,
                                                     ? || ':' || a.lead_id::text || ':' || a.id::text)))""")
                .param(tenant)
                .param(stageEntryId)
                .param(leadId)
                .param(turnKey)
                .param(turnKey)
                .param(FIELDS_EXTRACTED)
                .param(ESCALATION)
                .query(Boolean.class)
                .single());
    }

    @Override
    public int turnsRecorded(UUID leadId, UUID stageEntryId) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(stageEntryId, "stageEntryId");
        UUID tenant = systemTenant();
        // The stage entry's actions (actions_stage_entry) that have an AI event (the dedupe keys' unique index): events
        // have no index by lead once processed.
        return jdbc.sql("""
                        select count(*) from northstar.actions a
                        where a.tenant_id = ? and a.stage_entry_id = ? and a.lead_id = ?
                          and exists (
                            select from northstar.events e
                            where e.tenant_id = a.tenant_id
                              and e.dedupe_key in (? || ':' || a.lead_id::text || ':' || a.id::text,
                                                   ? || ':' || a.lead_id::text || ':' || a.id::text))""")
                .param(tenant)
                .param(stageEntryId)
                .param(leadId)
                .param(FIELDS_EXTRACTED)
                .param(ESCALATION)
                .query(Long.class)
                .single()
                .intValue();
    }

    /** An AI turn's event: IDs and, for a hand-over, its fixed reason only; never a field's name or value. */
    private boolean insertTurn(String type, UUID leadId, UUID stageEntryId, UUID actionId, String reason) {
        ObjectNode payload = json.createObjectNode();
        payload.put("action_id", actionId.toString());
        payload.put("stage_entry_id", stageEntryId.toString());
        if (reason != null) payload.put("reason", reason);
        return insert(leadId, type, type + ":" + leadId + ":" + actionId, payload);
    }

    /**
     * Records {@code action.succeeded} or {@code action.failed} for a step's action (step 3.5a, workflow-spec.md section
     * 6) on its lead, under the dedupe key {@code <type>:<action>}, in the transaction that closes the action, in the
     * current tenant, whoever closes it: the worker, or a template's status change. errorCode is the failure's fixed
     * code, only on action.failed. Returns false if it was already recorded.
     */
    boolean recordStepActionClosed(
            String type,
            UUID leadId,
            UUID actionId,
            String action,
            int stepIndex,
            UUID stageEntryId,
            String errorCode) {
        if (!ACTION_SUCCEEDED.equals(type) && !ACTION_FAILED.equals(type)) {
            throw new IllegalArgumentException("A step action closes as succeeded or failed");
        }
        if (ACTION_FAILED.equals(type) != (errorCode != null)) {
            throw new IllegalArgumentException("A failed step action, and only one, carries its code");
        }
        // IDs, fixed codes and a number only.
        ObjectNode payload = json.createObjectNode();
        payload.put("action_id", actionId.toString());
        payload.put("action", action);
        payload.put("step_index", stepIndex);
        payload.put("stage_entry_id", stageEntryId.toString());
        if (errorCode != null) payload.put("error_code", errorCode);
        return insert(TenantScope.require().tenantId(), leadId, type, type + ":" + actionId, payload);
    }

    /**
     * Records {@code timer.fired} for a timer whose time came (step 3.6a, workflow-spec.md sections 6 and 8) on its lead,
     * under the dedupe key {@code timer.fired:<timer>}, in the transaction of the job that fires it, as the system actor.
     * The payload names the timer's type as the event field {@code timer}. Returns false if it was already recorded.
     */
    boolean recordTimerFired(UUID leadId, UUID timerId, String timer, UUID stageEntryId, int attempt) {
        ObjectNode payload = json.createObjectNode();
        payload.put("timer", timer);
        payload.put("timer_id", timerId.toString());
        payload.put("stage_entry_id", stageEntryId.toString());
        payload.put("attempt", attempt);
        return insert(leadId, TIMER_FIRED, TIMER_FIRED + ":" + timerId, payload);
    }

    private boolean insert(UUID leadId, String type, String dedupeKey, ObjectNode payload) {
        return insert(systemTenant(), leadId, type, dedupeKey, payload);
    }

    private boolean insert(UUID tenant, UUID leadId, String type, String dedupeKey, ObjectNode payload) {
        Optional<UUID> id = jdbc.sql(INSERT_EVENT)
                .param(tenant)
                .param(leadId)
                .param(type)
                .param(dedupeKey)
                .param(json.writeValueAsString(payload))
                .query(UUID.class)
                .optional();
        id.ifPresent(event -> queue(tenant, event));
        return id.isPresent();
    }

    /** The event's processing job, created after the caller's transaction commits (none if it rolls back). */
    private void queue(UUID tenant, UUID eventId) {
        jobs.enqueue(ProcessEngineEvent.jobIdFor(eventId), new ProcessEngineEvent(tenant, eventId));
    }

    private static UUID systemTenant() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Engine events are recorded by the system actor");
        return context.tenantId();
    }
}
