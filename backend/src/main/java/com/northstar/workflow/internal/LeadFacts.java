package com.northstar.workflow.internal;

import com.northstar.workflow.ContactFacts;
import com.northstar.workflow.internal.StageChanges.Fields;
import com.northstar.workflow.internal.StageChanges.LeadRow;
import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.MissingNode;

/**
 * What a condition reads of a lead (step 3.4b, workflow-spec.md section 7), for the engine and for a member's move
 * alike, inside the caller's transaction and tenant scope. The lead's own fields come from the lead as the move read it
 * (so as of the version the move checks, P7); {@code is_repeat_customer} from
 * {@code northstar.lead_contact_is_repeat_customer}, which answers the same for every caller who can see the lead
 * (data-model.md section 12); {@code opt_out} from the contact, through {@link ContactFacts}. Each is read only when a
 * condition needs it, and once per reading of the lead.
 */
@Component
class LeadFacts {

    private static final String REPEAT_CUSTOMER = "select northstar.lead_contact_is_repeat_customer(?)";

    // The requirements as stored (jsonb text), read as they are: fractions as BigDecimal, so a number keeps its value.
    private static final JsonMapper REQUIREMENTS = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final JdbcClient jdbc;
    private final ContactFacts contacts;

    LeadFacts(JdbcClient jdbc, ContactFacts contacts) {
        this.jdbc = jdbc;
        this.contacts = contacts;
    }

    /** The facts of this lead as read. */
    Conditions.Facts of(LeadRow lead) {
        return new OfLead(Objects.requireNonNull(lead, "lead"));
    }

    private final class OfLead implements Conditions.Facts {

        private final LeadRow lead;
        private Conditions.Reading repeatCustomer;
        private Conditions.Reading optedOut;
        private JsonNode requirements;

        OfLead(LeadRow lead) {
            this.lead = lead;
        }

        @Override
        public Conditions.Reading read(String field) {
            Fields fields = lead.fields();
            return switch (field) {
                case "service" -> Conditions.text(fields.service());
                case "budget" -> Conditions.number(fields.budgetPaise());
                case "date" -> Conditions.date(fields.eventDate());
                case "time" -> Conditions.time(fields.eventTime());
                case "location" -> Conditions.text(fields.location());
                case "source" -> Conditions.text(fields.origin());
                case "score" -> Conditions.number(fields.score());
                case "band" -> Conditions.text(fields.band());
                case "is_repeat_customer" -> repeatCustomer();
                case "opt_out" -> optedOut();
                default -> requirement(field);
            };
        }

        private Conditions.Reading repeatCustomer() {
            if (repeatCustomer == null) {
                // Null only for a lead the caller can no longer see (deleted or reassigned meanwhile): its move fails
                // on the version check, so the condition counts it as missing.
                // One row always; its value may be null, which single() refuses.
                Boolean repeat = jdbc.sql(REPEAT_CUSTOMER)
                        .param(lead.id())
                        .query(Boolean.class)
                        .list()
                        .getFirst();
                repeatCustomer = Conditions.bool(repeat);
            }
            return repeatCustomer;
        }

        private Conditions.Reading optedOut() {
            if (optedOut == null) optedOut = Conditions.bool(contacts.optedOut(lead.contactId()));
            return optedOut;
        }

        private Conditions.Reading requirement(String field) {
            if (!field.startsWith(ConfigFormatV1.REQUIREMENTS)) {
                throw new IllegalArgumentException("Not a field a condition reads");
            }
            if (requirements == null) {
                String stored = lead.fields().requirements();
                requirements = stored == null ? MissingNode.getInstance() : REQUIREMENTS.readTree(stored);
            }
            if (!requirements.isObject()) return Conditions.Absent.MISSING;
            return Conditions.json(requirements.get(field.substring(ConfigFormatV1.REQUIREMENTS.length())));
        }
    }
}
