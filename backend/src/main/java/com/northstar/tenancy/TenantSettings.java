package com.northstar.tenancy;

import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

/**
 * The current tenant's settings that other modules act on (data-model.md section 3). Every method reads the tenant of
 * the caller's scope, inside the caller's transaction (none is opened here).
 */
public interface TenantSettings {

    /**
     * The business's own opt-out keywords (step 2.5), as stored: not normalised, possibly empty. The platform's keywords
     * are not included. Keywords are message text a business chose, so they are never logged.
     */
    List<String> optOutKeywords();

    /**
     * The business's timezone (step 3.6a, P22), in which its quiet hours and reminders are computed. A stored name Java
     * does not know is never replaced by a default: it throws {@link java.time.DateTimeException}, so the work that
     * needed it fails loudly.
     */
    ZoneId timezone();

    /** The business's quiet hours (step 3.6a, workflow-spec.md section 8): its own, or {@link QuietHours#DEFAULT}. */
    QuietHours quietHours();

    /**
     * Whether the business is in approval mode (step 3.7a, workflow-spec.md section 9): its own {@code approval_mode},
     * true for a new business. The one switch: a workflow config's {@code approval_mode} and stages' {@code approval}
     * are ignored at run time.
     */
    boolean approvalMode();

    /** How the business presents itself to its clients (step 4.3b, workflow-spec.md section 11). */
    BusinessVoice voice();

    /**
     * The business's own locale as stored (null: not set), for the language of the holding message on the AI's
     * hand-over (step 4.7, workflow-spec.md section 11). The business's text, so it is never logged.
     */
    String locale();

    /**
     * The business's name, and its own tone and locale as stored (null: not set). The business's text, so toString
     * leaves it out.
     */
    record BusinessVoice(String name, String tone, String locale) {

        public BusinessVoice {
            Objects.requireNonNull(name, "name");
        }

        @Override
        public String toString() {
            return "TenantSettings.BusinessVoice[redacted]";
        }
    }
}
