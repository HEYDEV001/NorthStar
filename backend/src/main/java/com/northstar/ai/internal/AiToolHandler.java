package com.northstar.ai.internal;

import com.northstar.workflow.LeadStates;
import tools.jackson.databind.JsonNode;

/**
 * One tool the AI may call (step 4.2, workflow-spec.md section 11): {@code check_availability} and {@code draft_quote}
 * in Scored, {@code create_callback_task} from Booked to Completed, each a Spring bean added by the step that builds its
 * effect (Phases 5 and 6). {@link StageTools} offers a tool only in the stages section 11 names for it, and only once
 * its handler exists, so until then the model is offered none.
 *
 * <p>Its arguments never name a lead, contact or business: the tool acts only on the turn's own lead, in its own
 * business. The arguments are checked against {@link #inputSchema} first, then by {@link #refusal}.
 */
interface AiToolHandler {

    /** The tool's name, as section 11 names it. */
    String name();

    /** What it does, for the model. */
    String description();

    /**
     * Its arguments' JSON Schema: an object schema in {@link ArgumentSchema}'s subset, sent to the model and checked
     * against as written.
     */
    JsonNode inputSchema();

    /**
     * Whether the call may run for this lead, its arguments already matching the schema: null when it may, otherwise a
     * fixed code of the tool's own (lowercase letters, digits and underscores). Reads only, inside the check's
     * transaction, as the system actor; never writes, sends or calls a provider.
     */
    String refusal(LeadStates.LeadState lead, JsonNode arguments);
}
