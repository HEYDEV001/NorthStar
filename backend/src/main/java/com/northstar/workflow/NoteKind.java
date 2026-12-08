package com.northstar.workflow;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/** What a lead's note records (step 3.9b, workflow-spec.md section 3): a note, or a logged call. */
public enum NoteKind {
    NOTE,
    CALL;

    /** The code as stored and sent, e.g. {@code call}. */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The kind with this code, if there is one. */
    public static Optional<NoteKind> fromCode(String code) {
        return Arrays.stream(values()).filter(kind -> kind.code().equals(code)).findFirst();
    }
}
