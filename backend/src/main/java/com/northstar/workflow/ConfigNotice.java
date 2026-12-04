package com.northstar.workflow;

import java.util.Objects;

/**
 * Something in a workflow config that publishing accepts but the admin should know about (step 3.6b, workflow-spec.md
 * section 15): where it is, as a path from {@code $}, and a fixed code, like a {@link ConfigProblem}. A notice never
 * refuses a save or a publish. Never the value found there: a config is the business's own text.
 */
public record ConfigNotice(String path, String code) {

    /** Format v2's {@code quiet_hours}: valid, and ignored at run time, as the business's own setting applies. */
    public static final String QUIET_HOURS_IGNORED = "quiet_hours_ignored";

    /**
     * Format v2's {@code approval_mode} and a stage's {@code approval} (step 3.7a): valid, and ignored at run time, as
     * the business's own approval mode and workflow-spec.md section 9's table decide.
     */
    public static final String APPROVAL_IGNORED = "approval_ignored";

    public ConfigNotice {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(code, "code");
    }
}
