package com.northstar.workflow.internal;

import com.northstar.workflow.AmountDue;
import com.northstar.workflow.ContactFacts;
import com.northstar.workflow.internal.StageChanges.Fields;
import com.northstar.workflow.internal.StageChanges.LeadRow;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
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
 * (data-model.md section 12); {@code opt_out} from the contact, through {@link ContactFacts}; format v2's
 * {@code amount_due} through {@link AmountDue} (unknown until Phase 5) and its {@code event.<field>} from the event the
 * engine is processing (step 3.4c), unknown in a member's move, which has none (so an exit that depends on its event is
 * not met by hand, and needs an admin's force). Each is read only when a condition needs it, and once per reading of the
 * lead.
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
    private final AmountDue amounts;

    LeadFacts(JdbcClient jdbc, ContactFacts contacts, AmountDue amounts) {
        this.jdbc = jdbc;
        this.contacts = contacts;
        this.amounts = amounts;
    }

    /** The facts of this lead as read, for a member's move: there is no event, so every event field is unknown. */
    Conditions.Facts of(LeadRow lead) {
        return new OfLead(Objects.requireNonNull(lead, "lead"), null);
    }

    /** The facts of this lead as read, with the fields of the event the engine is processing (fixed codes by name). */
    Conditions.Facts of(LeadRow lead, Map<String, String> eventFields) {
        return new OfLead(Objects.requireNonNull(lead, "lead"), Map.copyOf(eventFields));
    }

    private final class OfLead implements Conditions.Facts {

        private final LeadRow lead;
        /** The event's fields; null when there is no event (a member's move). */
        private final Map<String, String> eventFields;

        private Conditions.Reading repeatCustomer;
        private Conditions.Reading optedOut;
        private Conditions.Reading amountDue;
        private JsonNode requirements;

        OfLead(LeadRow lead, Map<String, String> eventFields) {
            this.lead = lead;
            this.eventFields = eventFields;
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
                case ConfigFormatV2.AMOUNT_DUE -> amountDue();
                default -> field.startsWith(ConfigFormatV2.EVENT) ? event(field) : requirement(field);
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

        /** The amount due in paise, or unknown while it cannot be known (until Phase 5, always). */
        private Conditions.Reading amountDue() {
            if (amountDue == null) {
                OptionalLong paise = amounts.paise(lead.id());
                amountDue = paise.isPresent() ? Conditions.number(paise.getAsLong()) : Conditions.Absent.UNKNOWN;
            }
            return amountDue;
        }

        /**
         * A field of the event being processed: a fixed code, missing when the event does not carry it; unknown when
         * there is no event at all (a member's move), so neither a comparison on it nor its {@code not} is ever met.
         */
        private Conditions.Reading event(String field) {
            if (eventFields == null) return Conditions.Absent.UNKNOWN;
            return Conditions.text(eventFields.get(field.substring(ConfigFormatV2.EVENT.length())));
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
