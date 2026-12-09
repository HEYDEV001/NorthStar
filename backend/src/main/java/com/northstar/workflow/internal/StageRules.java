package com.northstar.workflow.internal;

import static com.northstar.workflow.internal.ConfigFormatV1.JUNK;
import static com.northstar.workflow.internal.ConfigFormatV1.LOST;
import static com.northstar.workflow.internal.ConfigFormatV1.NEEDS_HUMAN;

import java.util.List;
import java.util.Set;

/**
 * Which stage moves a lead's own version allows (step 3.3, workflow-spec.md section 3), as plain decisions with no
 * database (an exit's condition reads the lead's facts, which the caller supplies): the state machine's table. The
 * engine's moves are each their own method ({@link EngineMovesService}); this is the members' side, which every member
 * move goes through before it is made (or forced).
 */
final class StageRules {

    /** Restoring a Junk lead sends it to Qualifying (workflow-spec.md section 4), when the version declares it. */
    static final String RESTORE_TO = "qualifying";

    /** A returning contact's lead moves on from New to Qualifying (step 3.10, W2), when the version declares it. */
    static final String RETURNING_TO = "qualifying";

    /**
     * Exits on these events only move on a verified event, never by a member's hand (decided 28 Nov 2026): a lead is
     * never booked, or its payment taken as failed, expired or refunded, because someone clicked. An admin's forced
     * move stays the audited override.
     */
    static final Set<String> ENGINE_ONLY_EVENTS =
            Set.of("payment.captured", "payment.failed", "payment.link_expired", "refund.processed");

    static final String TRANSITION_NOT_ALLOWED = "transition_not_allowed";
    static final String TRANSITION_ENGINE_ONLY = "transition_engine_only";
    static final String EXIT_CONDITION_NOT_MET = "exit_condition_not_met";

    private StageRules() {}

    /** A move allowed as this kind, or refused with this code. */
    sealed interface Decision {}

    record Allowed(MoveKind kind) implements Decision {}

    record Refused(String code) implements Decision {}

    /** Whether a stage is open: every stage but the four closing ones. */
    static boolean isOpen(String stage) {
        return !WorkflowGraph.isClosing(stage);
    }

    /**
     * A member's move from {@code from} (with {@code previousStage}, set only in Needs Human) to {@code to}, not forced.
     * The caller has checked that {@code to} is declared and differs from {@code from}. A lead whose own stage is not
     * declared moves only by force. Along an exit, one exit to {@code to} that a member may follow and whose {@code if}
     * is true or absent is enough (step 3.4b); an unknown counts as not met. {@code facts} are read only for that.
     */
    static Decision forMember(
            WorkflowGraph graph, String from, String previousStage, String to, Conditions.Facts facts) {
        if (!graph.declares(from)) return new Refused(TRANSITION_NOT_ALLOWED);
        if (NEEDS_HUMAN.equals(from) && to.equals(previousStage)) return new Allowed(MoveKind.HAND_BACK);
        if (NEEDS_HUMAN.equals(to) && isOpen(from)) return new Allowed(MoveKind.NEEDS_HUMAN);
        if (LOST.equals(to) && isOpen(from)) return new Allowed(MoveKind.LOST);
        if (JUNK.equals(from) && RESTORE_TO.equals(to)) return new Allowed(MoveKind.RESTORE);
        List<WorkflowGraph.Exit> exits =
                graph.exits(from).stream().filter(exit -> exit.to().equals(to)).toList();
        if (exits.isEmpty()) return new Refused(TRANSITION_NOT_ALLOWED);
        List<WorkflowGraph.Exit> followable = exits.stream()
                .filter(exit -> !ENGINE_ONLY_EVENTS.contains(exit.on()))
                .toList();
        if (followable.isEmpty()) return new Refused(TRANSITION_ENGINE_ONLY);
        // An exit with no if needs no facts, so it is looked for first.
        if (followable.stream().anyMatch(exit -> !exit.conditional())) return new Allowed(MoveKind.EXIT);
        for (WorkflowGraph.Exit exit : followable) {
            if (Conditions.evaluate(exit.condition(), facts) == Conditions.Truth.TRUE) {
                return new Allowed(MoveKind.EXIT);
            }
        }
        return new Refused(EXIT_CONDITION_NOT_MET);
    }
}
