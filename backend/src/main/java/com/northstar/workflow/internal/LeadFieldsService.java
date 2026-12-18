package com.northstar.workflow.internal;

import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadFields;
import com.northstar.workflow.internal.StageChanges.Fields;
import com.northstar.workflow.internal.StageChanges.LeadRow;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link LeadFields} (step 4.4a). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7).
 * MANDATORY: it joins the caller's transaction. The lead's row is locked before anything about its fields is read, so a
 * member's change committed while the model was answering is seen, and two turns of one lead save one after the other.
 * Logs carry IDs and counts only, never a field's value.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class LeadFieldsService implements LeadFields {

    private static final Logger log = LoggerFactory.getLogger(LeadFieldsService.class);

    private static final String AI = "ai";

    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("uuuu-MM-dd", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

    private static final String RECORDED = """
            select field, outcome from northstar.lead_fields
            where tenant_id = ? and lead_id = ? and action_id = ?
            order by created_at, id""";

    // Who set each field's current value: its latest accepted row (lead_fields_by_lead).
    private static final String SET_BY = """
            select distinct on (field) field, set_by from northstar.lead_fields
            where tenant_id = ? and lead_id = ? and outcome = 'accepted'
            order by field, created_at desc, id desc""";

    private static final String VERSION = """
            select version from northstar.leads where tenant_id = ? and id = ? and deleted_at is null""";

    private static final String INSERT = """
            insert into northstar.lead_fields
              (tenant_id, lead_id, field, value, confidence, source_message_id, set_by, outcome, action_id,
               stage_entry_id)
            values (?, ?, ?, cast(? as jsonb), ?, ?, 'ai', ?, ?, ?)""";

    // Every accepted value at once; a null keeps what the lead has. Requirements that are not an object (the engine
    // writes none) count as none, as a condition reads them.
    private static final String UPDATE_LEAD = """
            update northstar.leads
            set service = coalesce(cast(? as text), service),
                event_date = coalesce(cast(? as date), event_date),
                event_time = coalesce(cast(? as time), event_time),
                location = coalesce(cast(? as text), location),
                budget_paise = coalesce(cast(? as bigint), budget_paise),
                requirements = case
                  when cast(? as jsonb) is null then requirements
                  else (case when jsonb_typeof(requirements) = 'object' then requirements else '{}'::jsonb end)
                       || cast(? as jsonb)
                end,
                version = version + 1
            where tenant_id = ? and id = ? and version = ? and deleted_at is null""";

    // Fractions as BigDecimal, so a stored number keeps its value (as LeadFacts reads them).
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final JdbcClient jdbc;
    private final StageChanges changes;

    LeadFieldsService(JdbcClient jdbc, StageChanges changes) {
        this.jdbc = jdbc;
        this.changes = changes;
    }

    // W6 (step 4.4c): the AI's unclear answers per field in the stage entry since the lead last entered its stage (a
    // hand back returns it to the entry it left and sets stage_entered_at again) and since the field was last accepted
    // by anyone. created_at is clock_timestamp(), so rows written under the lead's lock are in order; the ID breaks a
    // tie.
    private static final String UNCLEAR_COUNTS = """
            select f.field, count(*) as unclear
            from northstar.lead_fields f
            where f.tenant_id = ? and f.lead_id = ? and f.stage_entry_id = ? and f.set_by = 'ai' and f.outcome = 'unclear'
              and f.created_at > (
                select l.stage_entered_at from northstar.leads l where l.tenant_id = f.tenant_id and l.id = f.lead_id)
              and not exists (
                select from northstar.lead_fields a
                where a.tenant_id = f.tenant_id and a.lead_id = f.lead_id and a.field = f.field
                  and a.outcome = 'accepted' and (a.created_at, a.id) > (f.created_at, f.id))
            group by f.field""";

    /** The new values of the lead's columns; null for one that stays. Client's words: never logged. */
    private static final class Values {
        private String service;
        private LocalDate date;
        private LocalTime time;
        private String location;
        private Long budget;
        private ObjectNode requirements;
        private boolean changed;
    }

    @Override
    public Map<String, Integer> unclearCounts(UUID leadId, UUID stageEntryId) {
        Objects.requireNonNull(leadId, "leadId");
        Objects.requireNonNull(stageEntryId, "stageEntryId");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor reads a turn's fields");
        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.sql(UNCLEAR_COUNTS)
                .param(context.tenantId())
                .param(leadId)
                .param(stageEntryId)
                .query(rs -> {
                    counts.put(rs.getString("field"), rs.getInt("unclear"));
                });
        return counts;
    }

    @Override
    public Optional<Saved> save(Turn turn) {
        Objects.requireNonNull(turn, "turn");
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor saves a turn's fields");
        UUID tenant = context.tenantId();
        Optional<LeadRow> locked = changes.lock(tenant, turn.leadId());
        if (locked.isEmpty()) {
            log.info("lead.fields_not_saved lead_id={} action_id={} reason=not_found", turn.leadId(), turn.actionId());
            return Optional.empty();
        }
        LeadRow lead = locked.get();

        Map<String, Outcome> recorded = recorded(tenant, turn);
        if (!recorded.isEmpty()) return Optional.of(new Saved(lead.version(), recorded));
        if (!turn.stageEntryId().equals(lead.stageEntryId())) {
            log.info(
                    "lead.fields_not_saved lead_id={} action_id={} reason=stale_entry", turn.leadId(), turn.actionId());
            return Optional.empty();
        }

        Map<String, String> setBy = setBy(tenant, turn.leadId());
        JsonNode requirements = requirements(lead.fields());
        Values values = new Values();
        Map<String, Outcome> outcomes = new LinkedHashMap<>();
        for (Extracted each : turn.fields()) {
            boolean held = held(each.field(), lead.fields(), requirements);
            String setter = setBy.get(each.field());
            Outcome outcome = outcome(each, held, setter);
            // Read whatever the outcome, so a value that is not its field's is refused rather than recorded.
            Values used = outcome == Outcome.ACCEPTED ? values : new Values();
            put(used, each.field(), each.value(), lead.fields(), requirements);
            outcomes.put(each.field(), outcome);
        }
        turn.fields().forEach(each -> insert(tenant, turn, each, outcomes.get(each.field())));
        int version = lead.version();
        if (values.changed) {
            update(tenant, lead, values);
            version++;
        }
        log.info(
                "lead.fields_saved lead_id={} action_id={} accepted={} unclear={} staff_value_kept={} lead_version={}",
                turn.leadId(),
                turn.actionId(),
                count(outcomes, Outcome.ACCEPTED),
                count(outcomes, Outcome.UNCLEAR),
                count(outcomes, Outcome.STAFF_VALUE_KEPT),
                version);
        return Optional.of(new Saved(version, outcomes));
    }

    /**
     * A member's value is never replaced, whatever the confidence: one a member's row says they set, and one the lead
     * holds with no row, which nothing shows to be the AI's.
     */
    private static Outcome outcome(Extracted field, boolean held, String setter) {
        boolean staffs = setter == null ? held : !AI.equals(setter);
        if (staffs) return Outcome.STAFF_VALUE_KEPT;
        return field.confidence().compareTo(CONFIDENCE_THRESHOLD) >= 0 ? Outcome.ACCEPTED : Outcome.UNCLEAR;
    }

    private Map<String, Outcome> recorded(UUID tenant, Turn turn) {
        Map<String, Outcome> recorded = new LinkedHashMap<>();
        jdbc.sql(RECORDED)
                .param(tenant)
                .param(turn.leadId())
                .param(turn.actionId())
                .query((row, n) -> recorded.put(
                        row.getString("field"),
                        Outcome.valueOf(row.getString("outcome").toUpperCase(Locale.ROOT))))
                .list();
        return recorded;
    }

    private Map<String, String> setBy(UUID tenant, UUID leadId) {
        Map<String, String> setBy = new HashMap<>();
        jdbc.sql(SET_BY)
                .param(tenant)
                .param(leadId)
                .query((row, n) -> setBy.put(row.getString("field"), row.getString("set_by")))
                .list();
        return setBy;
    }

    private void insert(UUID tenant, Turn turn, Extracted field, Outcome outcome) {
        jdbc.sql(INSERT)
                .param(tenant)
                .param(turn.leadId())
                .param(field.field())
                .param(JSON.writeValueAsString(field.value()))
                .param(field.confidence())
                .param(field.sourceMessageId())
                .param(outcome.code())
                .param(turn.actionId())
                .param(turn.stageEntryId())
                .update();
    }

    private void update(UUID tenant, LeadRow lead, Values values) {
        String requirements = values.requirements == null ? null : JSON.writeValueAsString(values.requirements);
        int updated = jdbc.sql(UPDATE_LEAD)
                .param(values.service)
                .param(values.date)
                .param(values.time)
                .param(values.location)
                .param(values.budget)
                .param(requirements)
                .param(requirements)
                .param(tenant)
                .param(lead.id())
                .param(lead.version())
                .update();
        // The row is locked at the version read, so nothing can have changed it (P7).
        if (updated != 1) throw new IllegalStateException("A locked lead changed while its fields were saved");
    }

    /** The lead's requirements; an empty object for none, or for something that is not an object. */
    private static JsonNode requirements(Fields fields) {
        JsonNode stored = fields.requirements() == null ? null : JSON.readTree(fields.requirements());
        return stored != null && stored.isObject() ? stored : JSON.createObjectNode();
    }

    private static boolean held(String field, Fields fields, JsonNode requirements) {
        return switch (field) {
            case "service" -> fields.service() != null;
            case "date" -> fields.eventDate() != null;
            case "time" -> fields.eventTime() != null;
            case "location" -> fields.location() != null;
            case "budget" -> fields.budgetPaise() != null;
            default -> requirements.hasNonNull(key(field));
        };
    }

    /** Sets the field's value among these, and whether it differs from the lead's. */
    private static void put(Values values, String field, JsonNode value, Fields now, JsonNode requirements) {
        Object before;
        Object after;
        switch (field) {
            case "service" -> {
                before = now.service();
                after = values.service = text(value);
            }
            case "date" -> {
                before = now.eventDate();
                after = values.date = date(value);
            }
            case "time" -> {
                before = now.eventTime();
                after = values.time = time(value);
            }
            case "location" -> {
                before = now.location();
                after = values.location = text(value);
            }
            case "budget" -> {
                before = now.budgetPaise();
                after = values.budget = paise(value);
            }
            default -> {
                JsonNode stored = requirements.get(key(field));
                before = stored != null && stored.isString() ? stored.stringValue() : null;
                after = text(value);
                if (values.requirements == null) values.requirements = JSON.createObjectNode();
                values.requirements.put(key(field), text(value));
            }
        }
        values.changed |= !after.equals(before);
    }

    private static String key(String field) {
        return field.substring(ConfigFormatV1.REQUIREMENTS.length());
    }

    private static String text(JsonNode value) {
        if (!value.isString()) throw notItsFields();
        String text = value.stringValue();
        // Postgres stores no U+0000, in text or in jsonb.
        if (text.isBlank() || text.indexOf(0) >= 0) throw notItsFields();
        return text;
    }

    private static LocalDate date(JsonNode value) {
        try {
            return LocalDate.parse(text(value), DATE);
        } catch (DateTimeParseException e) {
            throw notItsFields();
        }
    }

    private static LocalTime time(JsonNode value) {
        try {
            return LocalTime.parse(text(value), TIME);
        } catch (DateTimeParseException e) {
            throw notItsFields();
        }
    }

    private static Long paise(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) throw notItsFields();
        return value.longValue();
    }

    /** Never names the value, and keeps no cause that would: a parse failure quotes it. */
    private static IllegalArgumentException notItsFields() {
        return new IllegalArgumentException("A value is not its field's");
    }

    private static long count(Map<String, Outcome> outcomes, Outcome outcome) {
        return outcomes.values().stream().filter(outcome::equals).count();
    }
}
