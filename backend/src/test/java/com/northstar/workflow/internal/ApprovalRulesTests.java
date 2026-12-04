package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ApprovalRules;
import com.northstar.workflow.NewAction;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Section 9's table (step 3.7a): which actions wait for review in each of the business's modes, and for whom. Discount
 * above limit, refunds and promotional messages are rows nothing creates yet, so they are tested here and through a
 * test executor ({@code ApprovalModeTests}).
 */
class ApprovalRulesTests {

    @Test
    void everyStepActionNameWaitsForWhomSection9SaysInEachMode() {
        Map<String, String> table = new TreeMap<>();
        for (String name : ApprovalRules.stepActionNames()) {
            table.put(
                    name,
                    ApprovalRules.forStepAction(name, ActionMode.APPROVAL, true) + "/"
                            + ApprovalRules.forStepAction(name, ActionMode.AUTOMATIC, true));
        }

        assertThat(table)
                .containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                        Map.entry("send_lead_event", "NONE/NONE"),
                        Map.entry("book_call", "STAFF/NONE"),
                        Map.entry("book_visit", "STAFF/NONE"),
                        Map.entry("send_quote", "STAFF/NONE"),
                        Map.entry("send_payment_link", "STAFF/NONE"),
                        Map.entry("send_invoice", "NONE/NONE"),
                        Map.entry("hold_slot", "NONE/NONE"),
                        Map.entry("create_events", "NONE/NONE"),
                        Map.entry("assign_staff", "STAFF/NONE"),
                        Map.entry("open_tasks", "NONE/NONE"),
                        Map.entry("send_delivery", "STAFF/STAFF"),
                        Map.entry("send_review_request", "NONE/NONE"),
                        Map.entry("send_thank_you", "NONE/NONE"),
                        Map.entry("send_purchase_event", "NONE/NONE")));
    }

    @Test
    void theTableDecidesEveryActionNameAStepCanHaveAndNoOther() {
        assertThat(ApprovalRules.stepActionNames())
                .as("a new action name has to be decided before a step can create it")
                .containsExactlyInAnyOrderElementsOf(ConfigFormatV2.STEP_ACTIONS.values().stream()
                        .flatMap(Collection::stream)
                        .collect(Collectors.toSet()));
    }

    @Test
    void theKindsNoStepCreatesWaitForWhomSection9Says() {
        assertThat(ApprovalRules.kinds())
                .containsExactlyInAnyOrder(
                        ApprovalRules.FOLLOW_UP_SEND, ApprovalRules.REFUND, ApprovalRules.PROMOTIONAL_MESSAGE);
        assertThat(ApprovalRules.forKind(ApprovalRules.FOLLOW_UP_SEND).in(ActionMode.APPROVAL))
                .isEqualTo(ActionApproval.NONE);
        assertThat(ApprovalRules.forKind(ApprovalRules.FOLLOW_UP_SEND).in(ActionMode.AUTOMATIC))
                .isEqualTo(ActionApproval.NONE);
        assertThat(ApprovalRules.forKind(ApprovalRules.REFUND).in(ActionMode.APPROVAL))
                .isEqualTo(ActionApproval.ADMIN);
        assertThat(ApprovalRules.forKind(ApprovalRules.REFUND).in(ActionMode.AUTOMATIC))
                .isEqualTo(ActionApproval.ADMIN);
        assertThat(ApprovalRules.forKind(ApprovalRules.PROMOTIONAL_MESSAGE).in(ActionMode.APPROVAL))
                .isEqualTo(ActionApproval.STAFF);
        assertThat(ApprovalRules.forKind(ApprovalRules.PROMOTIONAL_MESSAGE).in(ActionMode.AUTOMATIC))
                .isEqualTo(ActionApproval.STAFF);
    }

    @Test
    void aDeliveryStepThatSaysNoApprovalRunsAtOnceInAutomaticModeOnly() {
        assertThat(ApprovalRules.forStepAction("send_delivery", ActionMode.AUTOMATIC, false))
                .isEqualTo(ActionApproval.NONE);
        assertThat(ApprovalRules.forStepAction("send_delivery", ActionMode.APPROVAL, false))
                .as("approval mode still reviews it")
                .isEqualTo(ActionApproval.STAFF);
        assertThat(ApprovalRules.forStepAction("send_quote", ActionMode.APPROVAL, false))
                .as("every other name ignores it")
                .isEqualTo(ActionApproval.STAFF);
        assertThat(ApprovalRules.forStepAction("send_thank_you", ActionMode.AUTOMATIC, true))
                .isEqualTo(ActionApproval.NONE);
    }

    @Test
    void aDiscountAboveItsLimitAsksForAnAdminAndAnExecutorCanRaiseApprovalButNeverLowerIt() {
        assertThat(ApprovalRules.forStepAction("send_quote", ActionMode.AUTOMATIC, true)
                        .atLeast(ActionApproval.ADMIN))
                .as("a quote above its discount limit, in either mode")
                .isEqualTo(ActionApproval.ADMIN);
        assertThat(ApprovalRules.forStepAction("send_quote", ActionMode.APPROVAL, true)
                        .atLeast(ActionApproval.ADMIN))
                .isEqualTo(ActionApproval.ADMIN);
        for (ActionApproval rule : ActionApproval.values()) {
            for (ActionApproval asked : ActionApproval.values()) {
                ActionApproval decided = rule.atLeast(asked);
                assertThat(decided.ordinal())
                        .as(rule + " at least " + asked)
                        .isEqualTo(Math.max(rule.ordinal(), asked.ordinal()));
            }
            assertThat(rule.atLeast(null)).isEqualTo(rule);
        }
    }

    @Test
    void theStoredValueAndWhetherItWaits() {
        assertThat(ActionApproval.NONE.databaseValue()).isNull();
        assertThat(ActionApproval.STAFF.databaseValue()).isEqualTo("staff");
        assertThat(ActionApproval.ADMIN.databaseValue()).isEqualTo("admin");
        assertThat(ActionApproval.NONE.needsReview()).isFalse();
        assertThat(ActionApproval.STAFF.needsReview()).isTrue();
        assertThat(ActionApproval.ADMIN.needsReview()).isTrue();
        assertThat(ApprovalRules.mode(true)).isEqualTo(ActionMode.APPROVAL);
        assertThat(ApprovalRules.mode(false)).isEqualTo(ActionMode.AUTOMATIC);
    }

    @Test
    void anActionStaffApproveNamesItsLead() {
        assertThatThrownBy(() -> new NewAction(
                        "whatsapp_send", "k", ActionMode.APPROVAL, ActionApproval.STAFF, "{}", null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        UUID lead = UUID.randomUUID();
        assertThat(new NewAction(
                                "whatsapp_send", "k", ActionMode.APPROVAL, ActionApproval.STAFF, "{}", lead, null, null)
                        .approval())
                .isEqualTo(ActionApproval.STAFF);
        assertThat(new NewAction(
                                "whatsapp_send", "k", ActionMode.APPROVAL, ActionApproval.ADMIN, "{}", null, null, null)
                        .approval())
                .as("one admins approve needs none")
                .isEqualTo(ActionApproval.ADMIN);
        assertThat(new NewAction("whatsapp_send", "k", ActionMode.APPROVAL, null, "{}", null, null, null).approval())
                .isEqualTo(ActionApproval.NONE);
    }

    @Test
    void anUnknownNameOrKindIsABug() {
        assertThatThrownBy(() -> ApprovalRules.forStepAction("send_gift")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ApprovalRules.forStepAction("send_gift", ActionMode.AUTOMATIC, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ApprovalRules.forKind("send_quote")).isInstanceOf(IllegalArgumentException.class);
    }
}
