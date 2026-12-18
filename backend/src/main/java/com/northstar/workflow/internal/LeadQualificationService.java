package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadQualification;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link LeadQualification} (step 4.3b). Native SQL with bind parameters and an explicit tenant filter on top of RLS
 * (D7); a deleted lead is not found. Selects no score, band, source or contact. MANDATORY: it joins the caller's
 * transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadQualificationService implements LeadQualification {

    private static final String LEAD = """
            select workflow_version_id, created_at, service, event_date, event_time, location, budget_paise,
                   requirements::text as requirements
            from northstar.leads
            where tenant_id = ? and id = ? and deleted_at is null""";

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    // Fractions as BigDecimal, so a stored number keeps its value (as LeadFacts reads them).
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private record Row(UUID versionId, OffsetDateTime createdAt, Map<String, JsonNode> fields) {}

    private final JdbcClient jdbc;
    private final WorkflowGraphs graphs;

    LeadQualificationService(JdbcClient jdbc, WorkflowGraphs graphs) {
        this.jdbc = jdbc;
        this.graphs = graphs;
    }

    @Override
    public Optional<Qualification> read(UUID leadId, String stage) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(stage, "stage");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor reads a lead's qualification");
        UUID tenant = context.tenantId();
        return jdbc.sql(LEAD)
                .param(tenant)
                .param(leadId)
                .query((rs, n) -> new Row(
                        rs.getObject("workflow_version_id", UUID.class),
                        rs.getObject("created_at", OffsetDateTime.class),
                        fields(
                                rs.getString("service"),
                                rs.getObject("event_date", LocalDate.class),
                                rs.getObject("event_time", LocalTime.class),
                                rs.getString("location"),
                                rs.getObject("budget_paise", Long.class),
                                rs.getString("requirements"))))
                .optional()
                .map(row -> {
                    Optional<WorkflowGraph> graph = graphs.forLead(tenant, row.versionId(), leadId);
                    return new Qualification(
                            row.createdAt().toInstant(),
                            graph.isPresent(),
                            row.fields(),
                            graph.flatMap(found -> found.qualifyStep(stage))
                                    .map(LeadQualificationService::settings)
                                    .orElse(Settings.NONE));
                });
    }

    /** The fields that have a value, in the shapes workflow-spec.md section 11 gives the AI's fields. */
    private static Map<String, JsonNode> fields(
            String service, LocalDate date, LocalTime time, String location, Long budget, String requirements) {
        Map<String, JsonNode> fields = new LinkedHashMap<>();
        if (service != null) fields.put("service", text(service));
        if (date != null) fields.put("date", text(date.toString()));
        if (time != null) fields.put("time", text(TIME.format(time)));
        if (location != null) fields.put("location", text(location));
        if (budget != null) fields.put("budget", JSON.getNodeFactory().numberNode(budget));
        JsonNode stored = requirements == null ? null : JSON.readTree(requirements);
        if (stored != null && stored.isObject()) {
            for (Map.Entry<String, JsonNode> each : stored.properties()) {
                String name = ConfigFormatV1.REQUIREMENTS + each.getKey();
                if (!each.getValue().isNull() && ConfigFormatV1.isLeadField(name)) fields.put(name, each.getValue());
            }
        }
        return fields;
    }

    private static JsonNode text(String value) {
        return JSON.getNodeFactory().stringNode(value);
    }

    /** The step's settings, as publishing checked them (section 15); a member of another shape counts as not set. */
    private static Settings settings(WorkflowGraph.Step step) {
        JsonNode params = JSON.readTree(step.paramsJson());
        return new Settings(
                texts(params.get("questions")),
                texts(params.get("required_fields")),
                textOrNull(params.get("language")),
                textOrNull(params.get("tone")),
                maxTurns(params.get("max_turns")));
    }

    /** {@code max_turns} as publishing checked it (a whole number of 1 or more); anything else is not set. */
    private static int maxTurns(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) return DEFAULT_MAX_TURNS;
        int turns = value.intValue();
        return turns >= 1 ? turns : DEFAULT_MAX_TURNS;
    }

    private static List<String> texts(JsonNode list) {
        List<String> texts = new ArrayList<>();
        if (list != null && list.isArray()) {
            for (JsonNode each : list) {
                if (each.isString()) texts.add(each.stringValue());
            }
        }
        return texts;
    }

    private static String textOrNull(JsonNode value) {
        return value != null && value.isString() && !value.stringValue().isBlank() ? value.stringValue() : null;
    }
}
