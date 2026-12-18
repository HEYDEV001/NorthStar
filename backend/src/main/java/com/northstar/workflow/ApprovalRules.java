package com.northstar.workflow;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Which actions wait for review, and for whom (step 3.7a, workflow-spec.md section 9). The business's own mode is the
 * one switch ({@link com.northstar.tenancy.TenantSettings#approvalMode}); a workflow config's {@code approval_mode} and
 * stages' {@code approval} are ignored at run time. Each action's row is decided by its name (section 5), or by its kind
 * for the actions no step creates.
 *
 * <p>Every step action name has a row here, so a new name has to be decided before it runs. A step's executor may ask
 * for more than its row ({@link ActionApproval#atLeast}: a quote above its discount limit asks for an admin, step 5.3),
 * never less.
 */
public final class ApprovalRules {

    /** A row of section 9's table: who approves in approval mode and in automatic mode. */
    public enum Rule {
        /** Never waits. */
        NEVER(ActionApproval.NONE, ActionApproval.NONE),
        /** Staff approve in approval mode; it runs at once in automatic mode. */
        STAFF_IN_APPROVAL_MODE(ActionApproval.STAFF, ActionApproval.NONE),
        /** Staff approve in either mode. */
        STAFF_ALWAYS(ActionApproval.STAFF, ActionApproval.STAFF),
        /** Admins approve in either mode. */
        ADMIN_ALWAYS(ActionApproval.ADMIN, ActionApproval.ADMIN);

        private final ActionApproval inApprovalMode;
        private final ActionApproval inAutomaticMode;

        Rule(ActionApproval inApprovalMode, ActionApproval inAutomaticMode) {
            this.inApprovalMode = inApprovalMode;
            this.inAutomaticMode = inAutomaticMode;
        }

        /** Who approves an action of this row created in this mode. */
        public ActionApproval in(ActionMode mode) {
            return Objects.requireNonNull(mode, "mode") == ActionMode.APPROVAL ? inApprovalMode : inAutomaticMode;
        }
    }

    /** A delivery link to the client: staff approve it in either mode, unless its step says otherwise. */
    public static final String SEND_DELIVERY = "send_delivery";

    /** A follow-up attempt's send (step 3.6b, section 8): never waits. */
    public static final String FOLLOW_UP_SEND = "follow_up_send";

    /** A refund (step 5.9): admins approve it in either mode. */
    public static final String REFUND = "refund";

    /** A non-template promotional message (none is sent yet): staff approve it in either mode. */
    public static final String PROMOTIONAL_MESSAGE = "promotional_message";

    /** Section 5's action names, each with its row. */
    private static final Map<String, Rule> STEP_ACTIONS = Map.ofEntries(
            // Step 4.6b: the AI's score, which messages no one.
            Map.entry("score_lead", Rule.NEVER),
            Map.entry("send_lead_event", Rule.NEVER),
            Map.entry("book_call", Rule.STAFF_IN_APPROVAL_MODE),
            Map.entry("book_visit", Rule.STAFF_IN_APPROVAL_MODE),
            Map.entry("send_quote", Rule.STAFF_IN_APPROVAL_MODE),
            Map.entry("send_payment_link", Rule.STAFF_IN_APPROVAL_MODE),
            Map.entry("send_invoice", Rule.NEVER),
            Map.entry("hold_slot", Rule.NEVER),
            Map.entry("create_events", Rule.NEVER),
            Map.entry("assign_staff", Rule.STAFF_IN_APPROVAL_MODE),
            Map.entry(SEND_DELIVERY, Rule.STAFF_ALWAYS),
            Map.entry("send_review_request", Rule.NEVER),
            Map.entry("send_thank_you", Rule.NEVER),
            Map.entry("send_purchase_event", Rule.NEVER));

    /** The kinds of action no step creates. */
    private static final Map<String, Rule> KINDS =
            Map.of(FOLLOW_UP_SEND, Rule.NEVER, REFUND, Rule.ADMIN_ALWAYS, PROMOTIONAL_MESSAGE, Rule.STAFF_ALWAYS);

    private ApprovalRules() {}

    /** The step action names this table decides: every name of section 5. */
    public static Set<String> stepActionNames() {
        return STEP_ACTIONS.keySet();
    }

    /** The kinds of action no step creates that this table decides. */
    public static Set<String> kinds() {
        return KINDS.keySet();
    }

    /** A step action's row by its name; an unknown name is a bug. */
    public static Rule forStepAction(String name) {
        Rule rule = STEP_ACTIONS.get(Objects.requireNonNull(name, "name"));
        if (rule == null) throw new IllegalArgumentException("No approval rule for action name " + name);
        return rule;
    }

    /** The row of a kind of action no step creates; an unknown kind is a bug. */
    public static Rule forKind(String kind) {
        Rule rule = KINDS.get(Objects.requireNonNull(kind, "kind"));
        if (rule == null) throw new IllegalArgumentException("No approval rule for kind " + kind);
        return rule;
    }

    /**
     * Who approves a step's action of this name, created in this mode. {@code requiresApproval} is the step's
     * {@code delivery.requires_approval} (true when absent): false lets {@value #SEND_DELIVERY} run at once in automatic
     * mode, the table's "configurable to auto"; every other name ignores it.
     */
    public static ActionApproval forStepAction(String name, ActionMode mode, boolean requiresApproval) {
        Rule rule = forStepAction(name);
        if (SEND_DELIVERY.equals(name) && !requiresApproval) rule = Rule.STAFF_IN_APPROVAL_MODE;
        return rule.in(mode);
    }

    /** The mode for the business's setting: approval mode while it is true, automatic mode while it is false. */
    public static ActionMode mode(boolean approvalMode) {
        return approvalMode ? ActionMode.APPROVAL : ActionMode.AUTOMATIC;
    }
}
