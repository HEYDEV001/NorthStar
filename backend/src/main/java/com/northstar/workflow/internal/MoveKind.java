package com.northstar.workflow.internal;

import java.util.Locale;

/**
 * The kinds of stage change (step 3.3, workflow-spec.md section 3), each a {@code stage_changed} timeline row's
 * summary: a lead's creation, an exit of its stage, a filter rule, the engine's own moves to and from Needs Human and to
 * Lost, a Junk lead restored, an admin's forced move, a returning contact's lead moved on from New (step 3.10), and an
 * admin's migration of a lead to its workflow's current version (step 3.11), which keeps the stage and starts a new entry.
 */
enum MoveKind {
    CREATED,
    EXIT,
    FILTER_RULE,
    NEEDS_HUMAN,
    HAND_BACK,
    LOST,
    RESTORE,
    FORCED,
    RETURNING,
    MIGRATED;

    String code() {
        return name().toLowerCase(Locale.ROOT);
    }
}
