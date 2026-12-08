package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.internal.StageChanges.Actor;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A lead's timeline rows written outside a stage change (step 3.9b: notes and tasks; data-model.md section 10). data
 * holds IDs, codes and times only, never a note's text or a task's title. Native SQL with bind parameters, inside the
 * caller's transaction and tenant scope; each row takes the database's clock at the insert, so rows written in one
 * transaction keep their order.
 */
@Component
class TimelineRows {

    private static final String INSERT = """
            insert into northstar.timeline_events
              (tenant_id, lead_id, contact_id, type, actor_type, actor_membership_id, ref_table, ref_id, summary, data,
               occurred_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), clock_timestamp())""";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    TimelineRows(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** A new, empty data object. */
    ObjectNode data() {
        return json.createObjectNode();
    }

    /** Writes the lead's row of this type and summary, referencing the row it is about. */
    void insert(
            UUID leadId,
            UUID contactId,
            String type,
            Actor actor,
            String refTable,
            UUID refId,
            String summary,
            ObjectNode data) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(contactId, "contactId");
        jdbc.sql(INSERT)
                .param(TenantScope.require().tenantId())
                .param(leadId)
                .param(contactId)
                .param(Objects.requireNonNull(type, "type"))
                .param(actor.type())
                .param(actor.membershipId())
                .param(refTable)
                .param(refId)
                .param(Objects.requireNonNull(summary, "summary"))
                .param(json.writeValueAsString(data))
                .update();
    }
}
