package com.northstar.workflow.internal;

import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * The workflow config formats Northstar knows (workflow-spec.md section 15): v1 (step 3.1) and v2 (step 3.4c). Every
 * document is checked by the format its own {@code schema_version} names, and every published version run by it, so a
 * version in format v1 stays valid and runnable after the business publishes one in format v2, and its leads keep its
 * rules (W36).
 */
enum ConfigFormat {
    V1(ConfigFormatV1.SCHEMA_VERSION),
    V2(ConfigFormatV2.SCHEMA_VERSION);

    private final int schemaVersion;

    ConfigFormat(int schemaVersion) {
        this.schemaVersion = schemaVersion;
    }

    int schemaVersion() {
        return schemaVersion;
    }

    /** The format a document's {@code schema_version} names; empty when it is missing or names none Northstar knows. */
    static Optional<ConfigFormat> of(JsonNode schemaVersion) {
        if (schemaVersion == null || !schemaVersion.isIntegralNumber() || !schemaVersion.canConvertToInt()) {
            return Optional.empty();
        }
        for (ConfigFormat format : values()) {
            if (format.schemaVersion == schemaVersion.intValue()) return Optional.of(format);
        }
        return Optional.empty();
    }

    /** Whether a stage holds an ordered list of steps (v2) rather than one step and its parameters (v1). */
    boolean stepLists() {
        return this == V2;
    }

    /** The events an exit may wait for: v1 has no exit on lead.created. */
    Set<String> exitEvents() {
        return this == V1 ? ConfigFormatV1.EVENTS : ConfigFormatV2.EVENTS;
    }

    /**
     * Whether a condition may read {@code field}: section 7's fields, and in v2 also amount_due and, in an exit on
     * {@code exitEvent} (null: not in an exit, or one whose on is not an event), the fields that event carries.
     */
    boolean isConditionField(String field, String exitEvent) {
        if (ConfigFormatV1.isConditionField(field)) return true;
        if (this == V1) return false;
        return ConfigFormatV2.AMOUNT_DUE.equals(field) || ConfigFormatV2.eventFieldValues(exitEvent, field) != null;
    }

    /** Fields whose values are integers: budget and amount_due in paise, like every amount, and the score. */
    static boolean isIntegerField(String field) {
        return ConfigFormatV1.INTEGER_FIELDS.contains(field) || ConfigFormatV2.AMOUNT_DUE.equals(field);
    }
}
