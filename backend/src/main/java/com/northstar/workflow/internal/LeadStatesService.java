package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadStates;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link LeadStates} (step 4.2). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7); a
 * deleted lead is not found, as it is everywhere else (step 3.9a). MANDATORY: it joins the caller's transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadStatesService implements LeadStates {

    private static final String LEAD = """
            select contact_id, conversation_id, workflow_version_id, stage, stage_entry_id, closed_at is not null,
                   stage_entered_at
            from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null""";

    private record Row(
            UUID contactId,
            UUID conversationId,
            UUID versionId,
            String stage,
            UUID stageEntryId,
            boolean closed,
            Instant stageEnteredAt) {}

    private final JdbcClient jdbc;
    private final WorkflowGraphs graphs;

    LeadStatesService(JdbcClient jdbc, WorkflowGraphs graphs) {
        this.jdbc = jdbc;
        this.graphs = graphs;
    }

    @Override
    public Optional<LeadState> read(UUID leadId) {
        Objects.requireNonNull(leadId, "leadId");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor reads a lead's state");
        UUID tenant = context.tenantId();
        return jdbc.sql(LEAD)
                .param(tenant)
                .param(leadId)
                .query((rs, n) -> new Row(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class),
                        rs.getString(4),
                        rs.getObject(5, UUID.class),
                        rs.getBoolean(6),
                        rs.getObject(7, OffsetDateTime.class).toInstant()))
                .optional()
                .map(row -> new LeadState(
                        leadId,
                        row.contactId(),
                        row.conversationId(),
                        row.stage(),
                        row.stageEntryId(),
                        row.closed(),
                        graphs.forLead(tenant, row.versionId(), leadId).isPresent(),
                        row.stageEnteredAt()));
    }
}
