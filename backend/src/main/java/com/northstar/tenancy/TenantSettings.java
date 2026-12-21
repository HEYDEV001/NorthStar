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
     * The business's working hours in its timezone (step 6.1b, workflow-spec.md section 5): its own, or
     * {@link WorkingHours#DEFAULT}.
     */
    WorkingHours workingHours();

    /**
     * Whether the business is in approval mode (step 3.7a, workflow-spec.md section 9): its own {@code approval_mode},
     * true for a new business. The one switch: a workflow config's {@code approval_mode} and stages' {@code approval}
     * are ignored at run time.
     */
    boolean approvalMode();

    /** How the business presents itself to its clients (steps 4.3b, 4.7 and 4.5c, workflow-spec.md section 11). */
    BusinessVoice voice();

    /**
     * The business's name, its own tone and locale as stored (null: not set; {@link Languages} reads the locale), and
     * whether it replies in the client's language (step 4.5c, W5). The business's text, so toString leaves it out.
     */
    record BusinessVoice(String name, String tone, String locale, boolean replyInClientLanguage) {

        public BusinessVoice {
            Objects.requireNonNull(name, "name");
        }

        @Override
        public String toString() {
            return "TenantSettings.BusinessVoice[redacted]";
        }
    }
}
