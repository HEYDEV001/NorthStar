package com.northstar.workflow.internal;

import com.northstar.api.ConflictException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadConversations;
import com.northstar.workflow.internal.StageChanges.Actor;
import com.northstar.workflow.internal.StageChanges.Applied;
import com.northstar.workflow.internal.StageChanges.Cause;
import com.northstar.workflow.internal.StageChanges.LeadRow;
import com.northstar.workflow.internal.WorkflowEditor.Written;
import com.northstar.workflow.internal.WorkflowResponses.MigratedLead;
import com.northstar.workflow.internal.WorkflowResponses.MigrationResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * An admin's migration of leads to the workflow's current version (step 3.11, W36; workflow-spec.md section 16,
 * decided 10 Dec 2026, the 3.11 plan).
 *
 * <p>The {@code Idempotency-Key} is looked at first: a repeat answers with the stored answer, a key reused for another
 * request is 422. Then each lead is migrated in its own transaction, under the engine's per-lead processing lock and
 * section 6's lock order (the lead's contact shared, its conversation, the lead, then its timers and actions), so one
 * lead's failure never undoes another's and the request never holds more than one lead's locks. Last, in one more
 * transaction, the key is claimed with the final answer ({@code workflow_migrations}); a request that stops midway
 * stores nothing, and sent again it answers {@code already_on_target} for the leads it moved.
 *
 * <p>Logs carry IDs, version numbers, outcome codes and counts only, never a key or a hash.
 */
@Service
class WorkflowMigrationService {

    static final int MAX_LEADS = 100;
    static final int MAX_STAGES = 20;

    /** The audit action of a migrated lead: from its old version's ID to the target's. */
    static final String LEAD_MIGRATED = "lead.migrated";

    /** The reason of a migrated lead's skipped steps (section 5) and its cancelled timers and actions. */
    static final String MIGRATED = "migrated";

    private static final Logger log = LoggerFactory.getLogger(WorkflowMigrationService.class);

    private static final String STAFF_ACTION = EngineEventsService.STAFF_ACTION;

    private static final String CURRENT = """
            select w.current_version_id, v.version
            from northstar.workflows w
            left join northstar.workflow_versions v on v.tenant_id = w.tenant_id and v.id = w.current_version_id
            where w.tenant_id = ? and w.id = ?""";

    // Shared, so a publish (which locks the workflow's row for update) waits until this lead's migration commits.
    private static final String CURRENT_LOCKED = """
            select current_version_id from northstar.workflows where tenant_id = ? and id = ? for share""";

    private static final String OF_WORKFLOW = """
            select exists (
              select 1 from northstar.workflow_versions where tenant_id = ? and id = ? and workflow_id = ?)""";

    // The open leads of this workflow in these stages not on the target, in ID order.
    private static final String IN_STAGES = """
            select l.id
            from northstar.leads l
            join northstar.workflow_versions v on v.tenant_id = l.tenant_id and v.id = l.workflow_version_id
            where l.tenant_id = ? and v.workflow_id = ? and l.workflow_version_id <> ?
              and l.stage = any (cast(? as text[])) and l.closed_at is null and l.deleted_at is null
            order by l.id
            limit ?""";

    private static final String COUNT_IN_STAGES = """
            select count(*)
            from northstar.leads l
            join northstar.workflow_versions v on v.tenant_id = l.tenant_id and v.id = l.workflow_version_id
            where l.tenant_id = ? and v.workflow_id = ? and l.workflow_version_id <> ?
              and l.stage = any (cast(? as text[])) and l.closed_at is null and l.deleted_at is null""";

    private static final String INSERT_MIGRATION = """
            insert into northstar.workflow_migrations
              (id, tenant_id, workflow_id, target_version_id, membership_id, answer)
            values (?, ?, ?, ?, ?, cast(? as jsonb))""";

    private static final String STORED = """
            select answer::text from northstar.workflow_migrations where tenant_id = ? and id = ?""";

    /** What happened to one lead (workflow-spec.md section 16). */
    enum Outcome {
        MIGRATED,
        ALREADY_ON_TARGET,
        NOT_FOUND,
        LEAD_CLOSED,
        IN_NEEDS_HUMAN,
        STAGE_MISSING,
        FAILED;

        String code() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** The workflow's current version, as the request named it. */
    private record Target(UUID workflowId, UUID versionId, int version) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final RequestKeys requestKeys;
    private final TenantDirectory tenants;
    private final AuditTrail audit;
    private final EngineEventRows rows;
    private final EngineEventsService events;
    private final LeadConversations conversations;
    private final StageChanges changes;
    private final WorkflowGraphs graphs;
    private final StageTimers timers;
    private final LeadActionCancellation actionCancellation;
    private final StepRunRows stepRows;
    private final TransactionTemplate transactions;

    WorkflowMigrationService(
            JdbcClient jdbc,
            JsonMapper json,
            RequestKeys requestKeys,
            TenantDirectory tenants,
            AuditTrail audit,
            EngineEventRows rows,
            EngineEventsService events,
            LeadConversations conversations,
            StageChanges changes,
            WorkflowGraphs graphs,
            StageTimers timers,
            LeadActionCancellation actionCancellation,
            StepRunRows stepRows,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.json = json;
        this.requestKeys = requestKeys;
        this.tenants = tenants;
        this.audit = audit;
        this.rows = rows;
        this.events = events;
        this.conversations = conversations;
        this.changes = changes;
        this.graphs = graphs;
        this.timers = timers;
        this.actionCancellation = actionCancellation;
        this.stepRows = stepRows;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Migrates the leads named (leadIds, in that order) or selected (the open leads in these stages not on the target,
     * in ID order, at most {@value #MAX_LEADS}) to the workflow's current version, which targetVersion must name (else
     * 409 {@code target_not_current}). Exactly one of leadIds and stages is given (the request checked it).
     */
    Written<MigrationResponse> migrate(
            UUID workflowId, int targetVersion, List<UUID> leadIds, List<String> stages, String idempotencyKey) {
        Objects.requireNonNull(workflowId, "workflowId");
        WorkflowEditor.requireAdmin();
        if ((leadIds == null) == (stages == null)) throw new IllegalArgumentException("Leads or stages, not both");
        UUID tenant = TenantScope.require().tenantId();
        String hash = leadIds != null
                ? WorkflowEditor.requestHash(
                        RequestKeys.WORKFLOW_MIGRATE,
                        workflowId.toString(),
                        Integer.toString(targetVersion),
                        "leadIds",
                        leadIds.stream().map(UUID::toString).collect(Collectors.joining(",")))
                : WorkflowEditor.requestHash(
                        RequestKeys.WORKFLOW_MIGRATE,
                        workflowId.toString(),
                        Integer.toString(targetVersion),
                        "stages",
                        String.join(",", stages));

        // The key first: a repeat answers with what it stored, without migrating anything again.
        Optional<Written<MigrationResponse>> earlier = transactions.execute(status -> requestKeys
                .find(RequestKeys.WORKFLOW_MIGRATE, idempotencyKey, hash)
                .map(found -> switch (found) {
                    case RequestKeys.Reused reused -> throw keyReused();
                    case RequestKeys.Repeat repeat -> new Written<>(stored(tenant, repeat.targetId()), false);
                    case RequestKeys.Claimed claimed -> throw new IllegalStateException("A lookup claims nothing");
                }));
        if (earlier.isPresent()) {
            log.info(
                    "workflow.migration_repeated workflow_id={} migration_id={}",
                    workflowId,
                    earlier.get().value().migrationId());
            return earlier.get();
        }

        UUID me = tenants.currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
        Target target = transactions.execute(status -> target(tenant, workflowId, targetVersion));
        List<UUID> selected = leadIds != null
                ? leadIds
                : transactions.execute(status -> jdbc.sql(IN_STAGES)
                        .param(tenant)
                        .param(workflowId)
                        .param(target.versionId())
                        .param(stages.toArray(String[]::new))
                        .param(MAX_LEADS)
                        .query(UUID.class)
                        .list());

        List<MigratedLead> results = new ArrayList<>(selected.size());
        for (UUID leadId : selected) {
            Outcome outcome;
            try {
                outcome = transactions.execute(status -> migrateLead(tenant, me, target, leadId));
            } catch (ConflictException | MissingTenantContextException stop) {
                throw stop;
            } catch (RuntimeException failure) {
                // That lead's transaction rolled back: the lead is untouched, and the next lead goes on.
                log.warn(
                        "workflow.migration_lead_failed workflow_id={} lead_id={} error={}",
                        workflowId,
                        leadId,
                        failure.getClass().getSimpleName());
                outcome = Outcome.FAILED;
            }
            results.add(new MigratedLead(leadId, outcome.code()));
        }

        int remaining = stages == null
                ? 0
                : transactions.execute(status -> jdbc.sql(COUNT_IN_STAGES)
                        .param(tenant)
                        .param(workflowId)
                        .param(target.versionId())
                        .param(stages.toArray(String[]::new))
                        .query(Integer.class)
                        .single());

        UUID migrationId = UUID.randomUUID();
        MigrationResponse answer =
                new MigrationResponse(migrationId, target.version(), List.copyOf(results), remaining);
        Written<MigrationResponse> written = transactions.execute(status -> switch (requestKeys.claim(
                RequestKeys.WORKFLOW_MIGRATE, idempotencyKey, hash, migrationId)) {
            case RequestKeys.Reused reused -> throw keyReused();
            // The same request finished meanwhile: its answer is the one the key keeps.
            case RequestKeys.Repeat repeat -> new Written<>(stored(tenant, repeat.targetId()), false);
            case RequestKeys.Claimed claimed -> {
                jdbc.sql(INSERT_MIGRATION)
                        .param(migrationId)
                        .param(tenant)
                        .param(workflowId)
                        .param(target.versionId())
                        .param(me)
                        .param(json.writeValueAsString(answer))
                        .update();
                yield new Written<>(answer, true);
            }
        });
        log.info(
                "workflow.migration_done workflow_id={} migration_id={} target_version={} leads={} migrated={}"
                        + " failed={} remaining={}",
                workflowId,
                written.value().migrationId(),
                target.version(),
                results.size(),
                count(results, Outcome.MIGRATED),
                count(results, Outcome.FAILED),
                remaining);
        return written;
    }

    /** The workflow's current version, which the request must name: 404 for no such workflow, else 409. */
    private Target target(UUID tenant, UUID workflowId, int targetVersion) {
        record Current(UUID versionId, Integer version) {}
        Current current = jdbc.sql(CURRENT)
                .param(tenant)
                .param(workflowId)
                .query((row, n) -> new Current(
                        row.getObject("current_version_id", UUID.class), row.getObject("version", Integer.class)))
                .optional()
                .orElseThrow(() -> new NotFoundException("workflow", workflowId));
        if (current.versionId() == null || current.version() != targetVersion) throw targetNotCurrent();
        return new Target(workflowId, current.versionId(), targetVersion);
    }

    /** One lead, in its own transaction (section 6's lock order). */
    private Outcome migrateLead(UUID tenant, UUID me, Target target, UUID leadId) {
        // The engine's processing lock first, as an event's, so no event of the lead runs halfway through this.
        rows.lockLead(leadId);
        // A publish meanwhile ends the request: the target never changes silently.
        UUID current = jdbc.sql(CURRENT_LOCKED)
                .param(tenant)
                .param(target.workflowId())
                .query(UUID.class)
                .optional()
                .orElse(null);
        if (!target.versionId().equals(current)) throw targetNotCurrent();

        EngineEventRows.LeadRef found = rows.lead(leadId).orElse(null);
        if (found == null) return Outcome.NOT_FOUND;
        conversations.lock(found.contactId(), found.conversationId());
        // Read again under the locks: the inbound job links a manual lead's conversation under its contact's lock.
        EngineEventRows.LeadRef again = rows.lead(leadId).orElse(null);
        if (again == null) return Outcome.NOT_FOUND;
        if (again.conversationId() != null && !again.conversationId().equals(found.conversationId())) {
            conversations.lock(again.contactId(), again.conversationId());
        }
        LeadRow lead = changes.lock(tenant, leadId).orElse(null);
        if (lead == null || !ofWorkflow(tenant, lead.workflowVersionId(), target.workflowId())) {
            return Outcome.NOT_FOUND;
        }
        if (lead.workflowVersionId().equals(target.versionId())) return Outcome.ALREADY_ON_TARGET;
        if (lead.closedAt() != null) return Outcome.LEAD_CLOSED;
        // Its hand back would restore a stage entry of the old version (decided 10 Dec 2026, the 3.11 plan).
        if (ConfigFormatV1.NEEDS_HUMAN.equals(lead.stage())) return Outcome.IN_NEEDS_HUMAN;
        WorkflowGraph graph = graphs.forLead(tenant, target.versionId(), leadId)
                .orElseThrow(() -> new IllegalStateException("The current version can be run"));
        // Never a guessed stage: the lead is left as it is.
        if (!graph.declares(lead.stage())) return Outcome.STAGE_MISSING;

        UUID entry = UUID.randomUUID();
        Applied change = changes.migrate(tenant, lead, target.versionId(), entry)
                .orElseThrow(() -> new IllegalStateException("A lead locked for migration changed"));
        LeadRow after = change.after();
        UUID eventId = events.recordMigration(
                leadId, lead.workflowVersionId(), target.versionId(), me, after.version(), after.stageEnteredAt());
        changes.recordMigrated(entry, tenant, change, Actor.staff(me), new Cause(STAFF_ACTION, "events", eventId));
        audit.recordIdChange(LEAD_MIGRATED, "leads", leadId, lead.workflowVersionId(), target.versionId(), null);

        // Its old entries' timers, then their actions waiting for review: timers come before actions (section 6). A
        // task's overdue timers belong to no stage entry, so they stay; sends already queued finish.
        timers.cancelOutsideEntry(leadId, entry, StageTimers.MIGRATED);
        int actionsCancelled =
                actionCancellation.cancelWaitingOutsideEntry(leadId, entry, LeadActionCancellation.MIGRATED);

        // The target stage's steps never run for the new entry (section 5), so a migration messages no one by itself.
        List<WorkflowGraph.Step> steps = graph.steps(lead.stage());
        for (int index = 0; index < steps.size(); index++) {
            String type = steps.get(index).type();
            if (!stepRows.insertRun(leadId, entry, lead.stage(), index, type, StepRunRows.SKIPPED, MIGRATED)) {
                throw new IllegalStateException("A new stage entry has no step runs");
            }
            stepRows.memberTimeline(
                    leadId,
                    lead.contactId(),
                    StepRunRows.SKIPPED,
                    new StepRunRows.Run(null, lead.stage(), type, StepRunRows.SKIPPED),
                    entry,
                    index,
                    MIGRATED,
                    Map.of(),
                    me,
                    eventId);
        }

        log.info(
                "lead.migrated lead_id={} from_version_id={} to_version_id={} stage={} lead_version={}"
                        + " steps_skipped={} actions_cancelled={} actor_membership_id={}",
                leadId,
                lead.workflowVersionId(),
                target.versionId(),
                lead.stage(),
                after.version(),
                steps.size(),
                actionsCancelled,
                me);
        return Outcome.MIGRATED;
    }

    private boolean ofWorkflow(UUID tenant, UUID versionId, UUID workflowId) {
        return Boolean.TRUE.equals(jdbc.sql(OF_WORKFLOW)
                .param(tenant)
                .param(versionId)
                .param(workflowId)
                .query(Boolean.class)
                .single());
    }

    private MigrationResponse stored(UUID tenant, UUID migrationId) {
        String answer = jdbc.sql(STORED)
                .param(tenant)
                .param(migrationId)
                .query(String.class)
                .optional()
                .orElseThrow(WorkflowMigrationService::keyReused);
        return json.readValue(answer, MigrationResponse.class);
    }

    private static long count(List<MigratedLead> results, Outcome outcome) {
        return results.stream()
                .filter(result -> result.outcome().equals(outcome.code()))
                .count();
    }

    private static ConflictException targetNotCurrent() {
        return new ConflictException(
                "target_not_current", "The target is not the workflow's current version; read the workflow again");
    }

    private static UnprocessableException keyReused() {
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }
}
