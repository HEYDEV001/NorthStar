package com.northstar.workflow.internal;

import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.LeadEntry;
import com.northstar.workflow.LeadIntake;
import com.northstar.workflow.LeadOrigin;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link LeadEntry} (step 2.10; a new lead's first timeline row since step 3.3, and its {@code lead.created} event since
 * step 3.4a). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7). MANDATORY: each call
 * joins the entry's transaction, so a lead is stored with its contact, its timeline row and its event, or not at all.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadEntryService implements LeadEntry {

    // The one-open-lead-per-contact index (data-model.md section 13) is the conflict target. On conflict checks the new
    // row against the select policy, which a staff member's own lead passes (leads_staff_assigned).
    private static final JsonMapper REASONS_JSON = JsonMapper.builder().build();

    private static final String INSERT_LEAD = """
            insert into northstar.leads
              (id, tenant_id, contact_id, workflow_version_id, stage, origin, assigned_membership_id, stage_entry_id)
            values (?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (tenant_id, contact_id) where closed_at is null and deleted_at is null do nothing
            returning created_at, returning_from_lead_id is not null as returning""";

    private static final String OPEN_LEAD = """
            select id from northstar.leads
            where tenant_id = ? and contact_id = ? and closed_at is null and deleted_at is null""";

    // Whether the lead is a returning contact's (step 3.10), never the earlier lead's ID.
    private static final String LEAD = """
            select id, contact_id, conversation_id, workflow_version_id, stage, previous_stage, stage_entered_at,
                   closed_at, version, origin, assigned_membership_id, created_at,
                   returning_from_lead_id is not null as returning, junk_rule_id, score, band, score_reasons::text as score_reasons
            from northstar.leads where tenant_id = ? and id = ? and deleted_at is null""";

    // The contact's other leads (step 3.10): RLS applies to both sides, so a staff member reads only their own.
    private static final String EARLIER_LEADS = """
            select e.id, e.workflow_version_id, e.stage, e.created_at, e.closed_at
            from northstar.leads l
            join northstar.leads e on e.tenant_id = l.tenant_id and e.contact_id = l.contact_id and e.id <> l.id
            where l.tenant_id = ? and l.id = ? and l.deleted_at is null and e.deleted_at is null
            order by e.created_at desc, e.id desc
            limit ?""";

    private final JdbcClient jdbc;
    private final StageChanges changes;
    private final WorkflowGraphs graphs;
    private final TenantDirectory tenants;
    private final EngineEvents events;

    LeadEntryService(
            JdbcClient jdbc,
            StageChanges changes,
            WorkflowGraphs graphs,
            TenantDirectory tenants,
            EngineEvents events) {
        this.jdbc = jdbc;
        this.changes = changes;
        this.graphs = graphs;
        this.tenants = tenants;
        this.events = events;
    }

    @Override
    public Optional<UUID> publishedWorkflowVersion() {
        List<UUID> versions = jdbc.sql(LeadIntakeService.PUBLISHED_VERSIONS)
                .param(memberTenant())
                .query(UUID.class)
                .list();
        return versions.size() == 1 ? Optional.of(versions.getFirst()) : Optional.empty();
    }

    @Override
    public boolean open(UUID leadId, UUID contactId, UUID workflowVersionId, UUID assignedMembershipId) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(contactId, "contactId");
        Objects.requireNonNull(workflowVersionId, "workflowVersionId");
        Objects.requireNonNull(assignedMembershipId, "assignedMembershipId");
        UUID tenant = memberTenant();
        // Its first timeline row's ID is its first stage entry (step 3.5a).
        UUID entry = UUID.randomUUID();
        Optional<Created> created = jdbc.sql(INSERT_LEAD)
                .param(leadId)
                .param(tenant)
                .param(contactId)
                .param(workflowVersionId)
                .param(LeadIntake.FIRST_STAGE)
                .param(LeadOrigin.MANUAL.code())
                .param(assignedMembershipId)
                .param(entry)
                .query((row, n) ->
                        new Created(row.getObject("created_at", OffsetDateTime.class), row.getBoolean("returning")))
                .optional();
        boolean opened = created.isPresent();
        if (opened) {
            // Its first timeline row (step 3.3): the member who entered it, with no event behind it.
            UUID me = tenants.currentMembershipId()
                    .orElseThrow(() -> new IllegalStateException("A lead is entered by a member with a membership"));
            changes.recordCreated(
                    entry,
                    tenant,
                    leadId,
                    contactId,
                    workflowVersionId,
                    LeadIntake.FIRST_STAGE,
                    // A returning contact's lead is marked by the database (step 3.10), whatever the member may see.
                    created.get().returning(),
                    StageChanges.Actor.staff(me),
                    new StageChanges.Cause(null, null, null));
            // So the engine sees it (step 3.4a): an inbound lead's first message.received says the same.
            events.recordLeadCreated(
                    new EngineEvents.LeadCreated(leadId, me, created.get().at().toInstant()));
        }
        return opened;
    }

    @Override
    public Optional<UUID> visibleOpenLead(UUID contactId) {
        Objects.requireNonNull(contactId, "contactId");
        return jdbc.sql(OPEN_LEAD)
                .param(memberTenant())
                .param(contactId)
                .query(UUID.class)
                .optional();
    }

    @Override
    public Optional<LeadView> lead(UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        UUID tenant = memberTenant();
        return jdbc.sql(LEAD)
                .param(tenant)
                .param(leadId)
                .query((row, n) -> new StoredLead(
                        row.getObject("id", UUID.class),
                        row.getObject("contact_id", UUID.class),
                        row.getObject("conversation_id", UUID.class),
                        row.getObject("workflow_version_id", UUID.class),
                        row.getString("stage"),
                        row.getString("previous_stage"),
                        instant(row.getObject("stage_entered_at", OffsetDateTime.class)),
                        instant(row.getObject("closed_at", OffsetDateTime.class)),
                        row.getInt("version"),
                        row.getString("origin"),
                        row.getObject("assigned_membership_id", UUID.class),
                        instant(row.getObject("created_at", OffsetDateTime.class)),
                        row.getBoolean("returning"),
                        row.getString("junk_rule_id"),
                        row.getObject("score", Integer.class),
                        row.getString("band"),
                        reasons(row.getString("score_reasons"))))
                .optional()
                .map(lead -> {
                    // The stage names and a Junk rule's reason (step 4.6a) from the lead's own version.
                    Optional<WorkflowGraph> graph = graphs.forLead(tenant, lead.workflowVersionId(), lead.id());
                    return lead.view(
                            graph.map(WorkflowGraph::names).orElse(Map.of()),
                            graph.flatMap(found -> found.filterRule(lead.junkRuleId()))
                                    .map(WorkflowGraph.FilterRule::reason)
                                    .orElse(null));
                });
    }

    @Override
    public List<EarlierLead> earlierLeads(UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        UUID tenant = memberTenant();
        List<StoredEarlierLead> stored = jdbc.sql(EARLIER_LEADS)
                .param(tenant)
                .param(leadId)
                .param(MAX_EARLIER_LEADS)
                .query((row, n) -> new StoredEarlierLead(
                        row.getObject("id", UUID.class),
                        row.getObject("workflow_version_id", UUID.class),
                        row.getString("stage"),
                        instant(row.getObject("created_at", OffsetDateTime.class)),
                        instant(row.getObject("closed_at", OffsetDateTime.class))))
                .list();
        // Each lead's stage name from its own version, read once per version.
        Map<UUID, Map<String, String>> names = new HashMap<>();
        return stored.stream()
                .map(lead -> new EarlierLead(
                        lead.id(),
                        lead.stage(),
                        names.computeIfAbsent(
                                        lead.workflowVersionId(),
                                        version -> graphs.stageNames(tenant, version, lead.id()))
                                .get(lead.stage()),
                        lead.createdAt(),
                        lead.closedAt()))
                .toList();
    }

    private record StoredEarlierLead(
            UUID id, UUID workflowVersionId, String stage, Instant createdAt, Instant closedAt) {}

    /** A lead just inserted: when, and whether the database marked it as a returning contact's (step 3.10). */
    private record Created(OffsetDateTime at, boolean returning) {}

    /** A lead as stored, before its stage names are read from its version. */
    private record StoredLead(
            UUID id,
            UUID contactId,
            UUID conversationId,
            UUID workflowVersionId,
            String stage,
            String previousStage,
            Instant stageEnteredAt,
            Instant closedAt,
            int version,
            String origin,
            UUID assignedMembershipId,
            Instant createdAt,
            boolean returning,
            String junkRuleId,
            Integer score,
            String band,
            List<String> scoreReasons) {

        LeadView view(Map<String, String> names, String junkReason) {
            return new LeadView(
                    id,
                    contactId,
                    conversationId,
                    workflowVersionId,
                    stage,
                    names.get(stage),
                    previousStage,
                    previousStage == null ? null : names.get(previousStage),
                    stageEnteredAt,
                    closedAt,
                    version,
                    origin,
                    assignedMembershipId,
                    createdAt,
                    returning,
                    junkRuleId,
                    junkReason,
                    score,
                    band,
                    scoreReasons);
        }
    }

    /** A lead's score_reasons (step 4.6b): its codes in order; null for none, or for anything but an array of texts. */
    private static List<String> reasons(String json) {
        if (json == null) return null;
        JsonNode reasons = REASONS_JSON.readTree(json);
        if (!reasons.isArray()) return null;
        List<String> codes = new ArrayList<>();
        for (JsonNode reason : reasons) {
            if (!reason.isString()) return null;
            codes.add(reason.stringValue());
        }
        return codes;
    }

    private static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }

    private static UUID memberTenant() {
        TenantContext context = TenantScope.require();
        if (context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("Manual leads are entered by admins and staff only");
        }
        return context.tenantId();
    }
}
