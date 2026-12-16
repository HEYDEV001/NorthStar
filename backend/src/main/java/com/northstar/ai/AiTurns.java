package com.northstar.ai;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The checks around every AI turn (step 4.2, workflow-spec.md section 11, How step 4.2 builds this). The AI gets a
 * narrow set of tools by its lead's stage, and anything outside that set is impossible for it, not merely discouraged.
 * {@link #guard} runs before the model is called, so a turn that may not happen costs nothing; {@link #check} runs on
 * the model's answer before anything in it is used, and records every part of it in {@code ai_tool_calls}.
 *
 * <p>Both run only inside the caller's transaction (none is opened here), as the system actor (the worker), in the
 * lead's tenant: anything else throws. Logs carry IDs, names and codes only.
 */
public interface AiTurns {

    // Why a turn is skipped: before the call (guard), or its answer dropped (check). Checked in this order.

    /** No such lead in the business, or a deleted one. */
    String NOT_FOUND = "not_found";

    /** The lead is in Junk, Lost, Cancelled or Completed. */
    String LEAD_CLOSED = "lead_closed";

    /** The lead's workflow version is one the engine cannot run. */
    String VERSION_UNSUPPORTED = "version_unsupported";

    /** The lead's stage is not one the AI acts in (Needs Human, Negotiating, or a key section 11 does not name). */
    String STAGE_WITHOUT_AI = "stage_without_ai";

    /** The lead entered its stage before step 3.5a, so it has no stage entry. */
    String NO_STAGE_ENTRY = "no_stage_entry";

    /** The lead has no conversation yet: entered by hand, and the client has not written. */
    String NO_CONVERSATION = "no_conversation";

    /** The conversation is taken over or in Needs Human (step 2.9c). */
    String AUTOMATION_PAUSED = "automation_paused";

    /** The client opted out (W32). */
    String CONTACT_OPTED_OUT = "contact_opted_out";

    /** The business's or the platform's automation is paused (steps 3.8c and 3.8d). */
    String AUTOMATION_HELD = "automation_held";

    /** The lead has left the stage entry the turn was made for (check only). */
    String STALE_ENTRY = "stale_entry";

    // Why a part of the answer is refused (check). One refused part makes the whole turn unusable.

    /** The reply states an amount (step 4.4b, workflow-spec.md section 11, How step 4.4b checks and sends a reply). */
    String REPLY_STATES_AMOUNT = "reply_states_amount";

    /** The reply holds U+0000, which Postgres cannot store. */
    String REPLY_INVALID = "reply_invalid";

    /** The index a refused reply has: it comes before the turn's parts, and has no {@code ai_tool_calls} row. */
    int REPLY_INDEX = -1;

    /** A tool call to a tool the stage does not offer. */
    String TOOL_NOT_OFFERED = "tool_not_offered";

    /** A tool call whose arguments do not match the tool's schema. */
    String ARGUMENTS_INVALID = "arguments_invalid";

    /** An extracted field in a stage without {@code update_allowed_fields}. */
    String FIELDS_NOT_ALLOWED = "fields_not_allowed";

    /** An extracted field the AI may not write. */
    String FIELD_NOT_ALLOWED = "field_not_allowed";

    /** The same field twice in one turn. */
    String FIELD_DUPLICATE = "field_duplicate";

    /** An extracted field's value of the wrong type, form or length. */
    String FIELD_VALUE_INVALID = "field_value_invalid";

    /** An extracted field whose source is not a client's message in the lead's own conversation. */
    String SOURCE_MESSAGE_UNKNOWN = "source_message_unknown";

    /** The code of a refused turn's {@link AiService.Unusable} result: one retry, then Needs Human. */
    String TOOL_REFUSED = "tool_refused";

    /** Why a part that passed was not used: another part of its turn was refused. */
    String TURN_REFUSED = "turn_refused";

    /**
     * Whether the lead may have an AI turn now, and if so what the model is offered. Read without a lock.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Guard guard(UUID leadId);

    /**
     * Checks the model's answer for the turn, after the caller has taken the engine's locks (the contact, the
     * conversation, the lead), and records each of its parts once for the context's attempt (P1): accepted when the
     * whole turn may be used, refused with the first refusal's code (the reply's before any part's), or skipped when
     * the turn no longer applies (the guard's codes, or {@link #STALE_ENTRY}). A skipped turn is dropped, not retried;
     * a refused one is the caller's {@link AiService.Unusable} with {@link #TOOL_REFUSED}.
     *
     * @throws IllegalStateException for any caller but the system actor
     */
    Check check(TurnContext context, AiService.Answered answered);

    /**
     * What the model is offered in the lead's stage: the stage and its entry, the lead's conversation, the tools it may
     * call (each with its arguments' JSON Schema), and whether it may extract fields ({@code update_allowed_fields}). A
     * reply and an escalation are allowed in every stage the AI acts in.
     */
    record Offer(String stage, UUID stageEntryId, UUID conversationId, List<AiService.Tool> tools, boolean fields) {

        public Offer {
            Objects.requireNonNull(stage, "stage");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            Objects.requireNonNull(conversationId, "conversationId");
            tools = List.copyOf(tools);
        }

        @Override
        public String toString() {
            return "AiTurns.Offer[stage=" + stage + ", stageEntryId=" + stageEntryId + ", tools="
                    + tools.stream().map(AiService.Tool::name).toList() + ", fields=" + fields + "]";
        }
    }

    /** Whether a turn may happen. */
    sealed interface Guard {}

    /** It may, with this offer. */
    record Proceed(Offer offer) implements Guard {

        public Proceed {
            Objects.requireNonNull(offer, "offer");
        }
    }

    /** It may not, for this reason (one of the skip codes above). */
    record Skip(String code) implements Guard {

        public Skip {
            Objects.requireNonNull(code, "code");
        }
    }

    /**
     * The turn an answer belongs to: the action that ran it (step 4.4) and its attempt (1 or more), the lead, the stage
     * and stage entry it was offered in (the guard's), and the prompt version it was made with (1 to 100 characters).
     */
    record TurnContext(UUID actionId, int attempt, UUID leadId, String stage, UUID stageEntryId, String promptVersion) {

        private static final Pattern STAGE = Pattern.compile("[a-z][a-z0-9_]{0,49}");

        public TurnContext {
            Objects.requireNonNull(actionId, "actionId");
            Objects.requireNonNull(leadId, "leadId");
            Objects.requireNonNull(stageEntryId, "stageEntryId");
            if (attempt < 1 || attempt > Short.MAX_VALUE)
                throw new IllegalArgumentException("An attempt counts from 1");
            if (stage == null || !STAGE.matcher(stage).matches()) {
                throw new IllegalArgumentException("A stage is a stage key");
            }
            if (promptVersion == null || promptVersion.isBlank() || promptVersion.length() > 100) {
                throw new IllegalArgumentException("A prompt version is 1 to 100 characters");
            }
        }
    }

    /** What the check found. */
    sealed interface Check {}

    /** The whole turn may be used. */
    record Accepted(AiService.Turn turn) implements Check {

        public Accepted {
            Objects.requireNonNull(turn, "turn");
        }
    }

    /**
     * The reply or a part was refused, so nothing in the turn is used: the first refusal's code and its index, the reply
     * first ({@link #REPLY_INDEX}), then the parts from 0 (fields, then tool calls, then the escalation).
     */
    record Refused(String code, int partIndex) implements Check {

        public Refused {
            Objects.requireNonNull(code, "code");
        }
    }

    /** The turn no longer applies (a skip code, or {@link #STALE_ENTRY}): dropped, not retried. */
    record Skipped(String code) implements Check {

        public Skipped {
            Objects.requireNonNull(code, "code");
        }
    }
}
