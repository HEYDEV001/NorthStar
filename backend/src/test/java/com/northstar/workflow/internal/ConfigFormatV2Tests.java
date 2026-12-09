package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.contacts.InboundMessageType;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.ConfigNotice;
import com.northstar.workflow.ConfigProblem;
import com.northstar.workflow.EngineEvents;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Format v2 of a workflow config (workflow-spec.md sections 5, 6, 7 and 15; step 3.4c): a stage's ordered steps (at most
 * 10, each type once), exits on lead.created, and conditions that read the amount due and, in an exit, its own event's
 * fields with their declared values; and each document checked by its own schema_version, so format v1 stays as it was.
 * Since step 3.5b a thank-you's and a review request's message: its shape, and its template looked up among the
 * business's (a stand-in lookup here). Pure: no database. The configs here are neutral test values, never a business's.
 */
class ConfigFormatV2Tests {

    /**
     * Every member format v2 adds: several steps in a stage (every step type somewhere, each with its parameters), exits
     * on lead.created and on every event that carries fields, each field read with its values, amount_due in exits, a
     * filter rule and a step condition, a filter rule from a score step to Junk and a payment step condition.
     */
    private static final String FULL = json("""
            {
              'schema_version': 2,
              'template': 'shoot_production',
              'approval_mode': true,
              'meta_conversion_stage': 'paying',
              'stages': [
                {'key': 'new', 'name': 'Start', 'exits': [
                  {'to': 'asking', 'on': 'lead.created'},
                  {'to': 'asking', 'on': 'message.received', 'if': {'all': [
                    {'eq': ['event.lead', 'opened']}, {'in': ['event.message_type', ['text', 'interactive', 'image',
                     'document', 'audio', 'location', 'unsupported']]}]}},
                  {'to': 'needs_human', 'on': 'message.received', 'if': {'eq': ['event.lead', 'joined']}}]},
                {
                  'key': 'asking', 'name': 'Asking',
                  'steps': [{'type': 'qualify', 'params': {'required_fields': ['service', 'budget'], 'max_turns': 5}}],
                  'timers': [{'type': 'follow_up', 'after_hours': [2, 6], 'max_attempts': 2}],
                  'exits': [
                    {'to': 'scoring', 'on': 'ai.fields_extracted', 'if': {'all_required_fields': true}},
                    {'to': 'lost', 'on': 'timer.fired', 'if': {'eq': ['event.timer', 'follow_up']}}]
                },
                {
                  'key': 'scoring', 'name': 'Scoring',
                  'steps': [{'type': 'score', 'params': {'band_thresholds': {'hot': 80, 'warm': 40}}}, {'type': 'call'},
                            {'type': 'site_visit', 'params': {'duration_min': 45}}],
                  'exits': [{'to': 'quoting', 'on': 'staff.action', 'if': {'eq': ['event.action', 'approve']}}]
                },
                {
                  'key': 'quoting', 'name': 'Quoting',
                  'steps': [{'type': 'schedule'}, {'type': 'quote', 'params': {'validity_days': 3}}],
                  'exits': [
                    {'to': 'paying', 'on': 'button.clicked', 'if': {'eq': ['event.button', 'accept']}},
                    {'to': 'negotiating', 'on': 'button.clicked',
                     'if': {'in': ['event.button', ['request_changes', 'reschedule', 'confirm']]}}]
                },
                {
                  'key': 'paying', 'name': 'Paying',
                  'steps': [{'type': 'payment', 'params': {'kind': 'advance', 'advance_pct': 25}}],
                  'exits': [{'to': 'working', 'on': 'payment.captured'}]
                },
                {
                  'key': 'working', 'name': 'Working',
                  'steps': [{'type': 'invoice', 'params': {'on': 'payment_captured'}}, {'type': 'assign'},
                            {'type': 'job', 'params': {'overdue_after_hours': 4}}, {'type': 'batch_assign'},
                            {'type': 'delivery'}],
                  'exits': [
                    {'to': 'settling', 'on': 'staff.action',
                     'if': {'all': [{'eq': ['event.action', 'mark_done']}, {'gt': ['amount_due', 0]}]}},
                    {'to': 'completed', 'on': 'staff.action',
                     'if': {'all': [{'eq': ['event.action', 'mark_done']}, {'eq': ['amount_due', 0]}]}},
                    {'to': 'needs_human', 'on': 'staff.action',
                     'if': {'in': ['event.action', ['mark_started', 'reject', 'reassign', 'cancel']]}}]
                },
                {
                  'key': 'settling', 'name': 'Settling',
                  'steps': [{'type': 'payment', 'params': {'kind': 'balance'}}],
                  'exits': [{'to': 'completed', 'on': 'payment.captured', 'if': {'lte': ['amount_due', 0]}}]
                },
                {'key': 'completed', 'name': 'Done',
                 'steps': [{'type': 'invoice'},
                           {'type': 'review_request', 'params': {'message': {'text': 'Test text', 'template': {
                              'name': 'test_review', 'language': 'en_US', 'named_values': {'first_name': 'Test'}}}}},
                           {'type': 'close', 'params': {'send_purchase_event': true, 'message': {'template': {
                              'name': 'test_thanks', 'language': 'en', 'values': ['Test']}}}}]},
                {'key': 'negotiating', 'exits': [{'to': 'quoting', 'on': 'staff.action'}]},
                {'key': 'junk', 'steps': []},
                {'key': 'lost'},
                {'key': 'needs_human'}
              ],
              'filter_rules': [{'id': 'owes', 'if': {'exists': ['amount_due']}, 'then': 'junk', 'reason': 'Test only'}],
              'step_conditions': [
                {'step': 'site_visit', 'enabled_if': {'gt': ['amount_due', 5000000]}},
                {'step': 'payment.advance', 'skip_if': {'eq': ['is_repeat_customer', true]}},
                {'step': 'payment.balance', 'skip_if': {'eq': ['amount_due', 0]}}
              ]
            }""");

    @Test
    void aConfigUsingEveryAdditionPasses() {
        assertThat(problems(FULL)).isEmpty();
    }

    @Test
    void eachDocumentIsCheckedByItsOwnSchemaVersion() {
        String stepsInV1 = v1("{'key': 'new', 'name': 'New', 'steps': [{'type': 'score'}]}, {'key': 'needs_human'}");
        String stepInV2 = v2("{'key': 'new', 'name': 'New', 'step': 'score', 'params': {'meta_lead_event': true}},"
                + " {'key': 'needs_human'}");

        assertThat(problems(stepsInV1)).containsExactly("$.stages[0].steps field_unknown");
        assertThat(problems(stepInV2))
                .as("v2 replaces a stage's step and params with its steps")
                .containsExactly("$.stages[0].step field_unknown", "$.stages[0].params field_unknown");
        assertThat(problems(stepsInV1.replace("\"schema_version\": 1", "\"schema_version\": 3")))
                .as("a schema_version no format has: reported, and the rest checked as format v1")
                .containsExactly("$.schema_version schema_version_unsupported", "$.stages[0].steps field_unknown");
        assertThat(problems(stepsInV1.replace("\"schema_version\": 1", "\"schema_version\": \"2\"")))
                .containsExactly("$.schema_version type_invalid", "$.stages[0].steps field_unknown");
    }

    @Test
    void formatV1KeepsRefusingWhatOnlyFormatV2Has() {
        assertThat(problems(v1Exit("'on': 'lead.created'"))).containsExactly("$.stages[0].exits[0].on event_unknown");
        assertThat(problems(v1Exit("'on': 'staff.action', 'if': {'gt': ['amount_due', 0]}")))
                .containsExactly("$.stages[0].exits[0].if.gt[0] condition_field_unknown");
        assertThat(problems(v1Exit("'on': 'button.clicked', 'if': {'eq': ['event.button', 'accept']}")))
                .containsExactly("$.stages[0].exits[0].if.eq[0] condition_field_unknown");
        assertThat(problems(v2Exit("'on': 'lead.created'"))).isEmpty();
    }

    @Test
    void aStageRunsAtMostTenStepsEachTypeOnceInOrder() {
        String ten = IntStream.range(0, 10)
                .mapToObj(i -> "{'type': '" + STEP_TYPES.get(i) + "'}")
                .collect(Collectors.joining(", "));
        String eleven = ten + ", {'type': '" + STEP_TYPES.get(10) + "'}";

        assertThat(problems(v2Steps(ten))).isEmpty();
        assertThat(problems(v2Steps(eleven))).containsExactly("$.stages[0].steps value_invalid");
        assertThat(problems(v2Steps("")).isEmpty())
                .as("a stage may have no steps")
                .isTrue();
        assertThat(problems(v2Steps("{'type': 'quote'}, {'type': 'dance'}, {'type': 'quote'}, {'params': {}}")))
                .containsExactly(
                        "$.stages[0].steps[1].type step_unknown",
                        "$.stages[0].steps[2].type step_duplicate",
                        "$.stages[0].steps[3].type field_required");
        assertThat(problems(v2Steps("{'type': 3}, 'quote', {'type': 'quote', 'colour': 'red'}")))
                .containsExactly(
                        "$.stages[0].steps[0].type type_invalid",
                        "$.stages[0].steps[1] type_invalid",
                        "$.stages[0].steps[2].colour field_unknown");
        assertThat(problems(v2("{'key': 'new', 'name': 'New', 'steps': {'type': 'quote'}}, {'key': 'needs_human'}")))
                .containsExactly("$.stages[0].steps type_invalid");
    }

    @Test
    void eachStepsParametersAreItsTypesAsInFormatV1() {
        assertThat(
                        problems(
                                v2Steps(
                                        "{'type': 'qualify', 'params': {'max_turns': 0, 'colour': 'red'}},"
                                                + " {'type': 'quote', 'params': {'discount_limit_pct': 101}}, {'type': 'close', 'params': []}")))
                .containsExactly(
                        "$.stages[0].steps[0].params.max_turns value_invalid",
                        "$.stages[0].steps[0].params.colour field_unknown",
                        "$.stages[0].steps[1].params.discount_limit_pct value_invalid",
                        "$.stages[0].steps[2].params type_invalid");
        assertThat(problems(v2Steps("{'type': 'payment'}, {'type': 'dance', 'params': {'anything': 1}}")))
                .as("a payment names its kind; an unknown step's parameters are not checked")
                .containsExactly(
                        "$.stages[0].steps[0].params.kind field_required", "$.stages[0].steps[1].type step_unknown");
        assertThat(problems(v2Steps("{'type': 'payment', 'params': {'kind': 'advance'}}")))
                .containsExactly("$.stages[0].steps[0].params.advance_pct field_required");
        assertThat(problems(v2Steps("{'type': 'payment', 'params': {'kind': 'full', 'advance_pct': 10}}")))
                .containsExactly("$.stages[0].steps[0].params.advance_pct value_invalid");
    }

    @Test
    void whatReadsAStagesStepReadsItsSteps() {
        String rule = "'filter_rules': [{'id': 'low', 'if': {'lt': ['budget', 100]}, 'then': 'junk', 'reason': 'Low'}]";
        String noScore = v2With(
                "{'key': 'new', 'name': 'New', 'steps': [{'type': 'call'}]}, {'key': 'needs_human'}, {'key': 'junk'}",
                rule);
        String scoreSecond = v2With(
                "{'key': 'new', 'name': 'New', 'steps': [{'type': 'call'}, {'type': 'score'}]}, {'key': 'needs_human'},"
                        + " {'key': 'junk'}",
                rule);

        assertThat(problems(noScore))
                .as("filter rules run in a score step, and none leads to Junk")
                .containsExactly("$.stages[2] stage_unreachable", "$.filter_rules value_invalid");
        assertThat(problems(scoreSecond))
                .as("a score step anywhere in the list")
                .isEmpty();

        String required = "{'to': 'needs_human', 'on': 'ai.fields_extracted', 'if': {'all_required_fields': true}}";
        assertThat(problems(v2("{'key': 'new', 'name': 'New', 'steps': [{'type': 'call'},"
                        + " {'type': 'qualify', 'params': {'required_fields': ['service']}}], 'exits': [" + required
                        + "]}, {'key': 'needs_human'}")))
                .isEmpty();
        assertThat(problems(v2("{'key': 'new', 'name': 'New', 'steps': [{'type': 'qualify'}], 'exits': [" + required
                        + "]}, {'key': 'needs_human'}")))
                .containsExactly("$.stages[0].exits[0].if.all_required_fields condition_invalid");

        String conditions = v2With(
                "{'key': 'new', 'name': 'New', 'steps': [{'type': 'call'},"
                        + " {'type': 'payment', 'params': {'kind': 'balance'}}]}, {'key': 'needs_human'}",
                "'step_conditions': [{'step': 'call', 'skip_if': {'exists': ['band']}},"
                        + " {'step': 'payment.balance', 'skip_if': {'exists': ['band']}},"
                        + " {'step': 'payment.advance', 'skip_if': {'exists': ['band']}}]");
        assertThat(problems(conditions)).containsExactly("$.step_conditions[2].step step_unknown");
    }

    @Test
    void anExitReadsOnlyTheFieldsItsOwnEventCarriesWithTheirDeclaredValues() {
        assertThat(problems(v2Exit("'on': 'staff.action', 'if': {'eq': ['event.action', 'mark_started']}")))
                .isEmpty();
        assertThat(problems(v2Exit("'on': 'timer.fired', 'if': {'exists': ['event.timer']}")))
                .isEmpty();
        assertThat(problems(v2Exit("'on': 'staff.action', 'if': {'eq': ['event.button', 'accept']}")))
                .as("a field of another event")
                .containsExactly("$.stages[0].exits[0].if.eq[0] condition_field_unknown");
        assertThat(problems(v2Exit("'on': 'payment.captured', 'if': {'exists': ['event.payment']}")))
                .as("an event that carries no field")
                .containsExactly("$.stages[0].exits[0].if.exists[0] condition_field_unknown");
        assertThat(problems(v2Exit("'on': 'message.status', 'if': {'eq': ['event.lead', 'opened']}")))
                .containsExactly("$.stages[0].exits[0].if.eq[0] condition_field_unknown");
        assertThat(problems(v2Exit("'if': {'eq': ['event.button', 'accept']}, 'on': 'button.clicked'")))
                .as("whichever member comes first")
                .isEmpty();
        assertThat(problems(v2Exit("'on': 'opened.never', 'if': {'eq': ['event.lead', 'opened']}")))
                .containsExactly(
                        "$.stages[0].exits[0].on event_unknown",
                        "$.stages[0].exits[0].if.eq[0] condition_field_unknown");

        assertThat(
                        problems(
                                v2Exit(
                                        "'on': 'staff.action', 'if': {'any': [{'eq': ['event.action', 'take_over']},"
                                                + " {'in': ['event.action', ['mark_done', 'Mark_done', 3]]}, {'neq': ['event.action', true]}]}")))
                .as("global triggers' actions, a value spelled otherwise, and values that are not texts")
                .containsExactly(
                        "$.stages[0].exits[0].if.any[0].eq[1] condition_invalid",
                        "$.stages[0].exits[0].if.any[1].in[1][1] condition_invalid",
                        "$.stages[0].exits[0].if.any[1].in[1][2] condition_invalid",
                        "$.stages[0].exits[0].if.any[2].neq[1] condition_invalid");
        assertThat(problems(v2Exit("'on': 'message.received', 'if': {'any': [{'eq': ['event.lead', 'none']},"
                        + " {'eq': ['event.message_type', 'video']}]}")))
                .containsExactly(
                        "$.stages[0].exits[0].if.any[0].eq[1] condition_invalid",
                        "$.stages[0].exits[0].if.any[1].eq[1] condition_invalid");
    }

    @Test
    void eventFieldsAreReadInExitsOnly() {
        String elsewhere = v2With(
                "{'key': 'new', 'name': 'New', 'steps': [{'type': 'score'}]}, {'key': 'needs_human'}, {'key': 'junk'}",
                "'filter_rules': [{'id': 'tap', 'if': {'eq': ['event.button', 'accept']}, 'then': 'junk',"
                        + " 'reason': 'Tap'}], 'step_conditions': [{'step': 'score',"
                        + " 'skip_if': {'eq': ['event.action', 'approve']}}]");

        assertThat(problems(elsewhere))
                .containsExactly(
                        "$.filter_rules[0].if.eq[0] condition_field_unknown",
                        "$.step_conditions[0].skip_if.eq[0] condition_field_unknown");
    }

    @Test
    void theAmountDueIsAnIntegerInPaise() {
        assertThat(problems(v2Exit("'on': 'staff.action', 'if': {'all': [{'gte': ['amount_due', 0]},"
                        + " {'not_in': ['amount_due', [100, 250000]]}, {'exists': ['amount_due']}]}")))
                .isEmpty();
        assertThat(problems(v2Exit("'on': 'staff.action', 'if': {'any': [{'gt': ['amount_due', 0.5]},"
                        + " {'eq': ['amount_due', '0']}, {'eq': ['amount_due', false]}]}")))
                .containsExactly(
                        "$.stages[0].exits[0].if.any[0].gt[1] condition_invalid",
                        "$.stages[0].exits[0].if.any[1].eq[1] condition_invalid",
                        "$.stages[0].exits[0].if.any[2].eq[1] condition_invalid");
    }

    @Test
    void anExitWaitsForAnActionOfAStepInItsOwnStage() {
        String quoting = "{'key': 'new', 'name': 'New', 'steps': [{'type': 'score'}, {'type': 'quote'}],"
                + " 'exits': [{'to': 'needs_human', 'on': 'action.succeeded', 'action': %s}]}, {'key': 'needs_human'}";

        assertThat(problems(v2(quoting.formatted("'send_quote'")))).isEmpty();
        assertThat(problems(v2(quoting.formatted("'send_lead_event'")))).isEmpty();
        assertThat(problems(v2(quoting.formatted("'send_payment_link'"))))
                .as("an action no step of the stage creates")
                .containsExactly("$.stages[0].exits[0].action action_unknown");
        assertThat(problems(v2(quoting.formatted("7")))).containsExactly("$.stages[0].exits[0].action type_invalid");
        assertThat(problems(v2Exit("'on': 'action.succeeded'")))
                .as("action.succeeded names the action it waits for")
                .containsExactly("$.stages[0].exits[0].action field_required");
        assertThat(problems(v2Exit("'on': 'staff.action', 'action': 'send_quote'")))
                .as("only with action.succeeded")
                .containsExactly("$.stages[0].exits[0].action value_invalid");
        assertThat(problems(v2Exit("'on': 'action.failed'")))
                .as("no exit waits for a failure")
                .containsExactly("$.stages[0].exits[0].on event_not_allowed");
        assertThat(problems(v1Exit("'on': 'action.succeeded', 'action': 'send_quote'")))
                .as("format v1 has neither")
                .containsExactly("$.stages[0].exits[0].on event_unknown", "$.stages[0].exits[0].action action_unknown");
        assertThat(problems(v1Exit("'on': 'action.failed'"))).containsExactly("$.stages[0].exits[0].on event_unknown");
    }

    // A step's message (step 3.5b)

    @Test
    void aStepsMessageIsItsTextItsTemplateOrBoth() {
        String text = closing("{'text': 'Test text'}");
        String template = closing("{'template': {'name': 'test_thanks', 'language': 'en'}}");
        String both = closing("{'text': 'Test text', 'template': {'name': 'test_thanks', 'language': 'en',"
                + " 'values': ['One', 'Two']}}");
        String named = closing("{'template': {'name': 'test_thanks', 'language': 'en', 'named_values':"
                + " {'first_name': 'Test', 'shoot_date': 'Test'}}}");

        assertThat(problems(text)).isEmpty();
        assertThat(problems(template)).isEmpty();
        assertThat(problems(both)).isEmpty();
        assertThat(problems(named)).isEmpty();

        assertThat(message(text)).isEqualTo(new ClientMessages.Message("Test text", null));
        assertThat(message(both).template().values()).containsExactly("One", "Two");
        assertThat(message(both).template().namedValues()).isNull();
        assertThat(message(named).template().namedValues())
                .containsExactly(Map.entry("first_name", "Test"), Map.entry("shoot_date", "Test"));
        assertThat(message(template).template())
                .isEqualTo(new ClientMessages.Template("test_thanks", "en", null, null));
        assertThat(WorkflowGraph.parse(v2Steps("{'type': 'close'}"))
                        .graph()
                        .steps("new")
                        .getFirst()
                        .message())
                .as("no message")
                .isNull();
    }

    @Test
    void aMessagesShapeIsChecked() {
        String at = "$.stages[0].steps[0].params.message";
        assertThat(problems(closing("{}"))).as("text or a template").containsExactly(at + ".text field_required");
        assertThat(problems(closing("'Test text'"))).containsExactly(at + " type_invalid");
        assertThat(problems(closing("{'text': '  '}"))).containsExactly(at + ".text value_invalid");
        assertThat(problems(closing("{'text': '" + "a".repeat(4097) + "'}")))
                .as("Meta's limit for a text message")
                .containsExactly(at + ".text value_invalid");
        assertThat(problems(closing("{'text': '" + "a".repeat(4096) + "'}"))).isEmpty();
        assertThat(problems(closing("{'text': 'Test', 'buttons': []}"))).containsExactly(at + ".buttons field_unknown");
        assertThat(problems(closing("{'template': {}}")))
                .containsExactly(at + ".template.name field_required", at + ".template.language field_required");
        assertThat(problems(closing(
                        "{'template': {'name': 'test_thanks', 'language': '" + "x".repeat(17) + "', 'header': 'x'}}")))
                .as("a language as message_templates stores one, and nothing else")
                .containsExactly(at + ".template.language value_invalid", at + ".template.header field_unknown");
        assertThat(problems(closing("{'template': {'name': '" + "x".repeat(513) + "', 'language': 'en'}}")))
                .containsExactly(at + ".template.name value_invalid");
        assertThat(problems(closing("{'template': {'name': 'test_thanks', 'language': 'en', 'values': ['One'],"
                        + " 'named_values': {'one': 'One'}}}")))
                .as("positional or named values, not both")
                .containsExactly(at + ".template value_invalid");
        assertThat(problems(closing(
                        "{'template': {'name': 'test_thanks', 'language': 'en'," + " 'values': ['One', '', 2]}}")))
                .containsExactly(at + ".template.values[1] value_invalid", at + ".template.values[2] type_invalid");
        assertThat(problems(closing("{'template': {'name': 'test_thanks', 'language': 'en',"
                        + " 'named_values': {'first_name': 'Test', 'Name2': 'Test', 'last_name': 3}}}")))
                .as("named parameters are lowercase letters and underscores, Meta's rule")
                .containsExactly(
                        at + ".template.named_values.Name2 value_invalid",
                        at + ".template.named_values.last_name type_invalid");
        String hundredAndOne = IntStream.range(0, 101).mapToObj(i -> "'v'").collect(Collectors.joining(", "));
        assertThat(problems(closing(
                        "{'template': {'name': 'test_thanks', 'language': 'en', 'values': [" + hundredAndOne + "]}}")))
                .containsExactly(at + ".template.values value_invalid");
    }

    @Test
    void aReviewRequestTakesItsDelayAndMessageButNoReviewUrlAndAnExitMayTellItsTimerApart() {
        assertThat(problems(v2Steps(
                        "{'type': 'review_request', 'params': {'delay_hours': 0, 'message': {'text': 'Test text'}}}")))
                .isEmpty();
        assertThat(problems(v2Steps("{'type': 'review_request', 'params': {'delay_hours': -1}}")))
                .containsExactly("$.stages[0].steps[0].params.delay_hours value_invalid");
        assertThat(problems(v2Steps("{'type': 'review_request', 'params': {'review_url': 'https://example.com'}}")))
                .as("a review link is part of the business's own message (step 3.6c)")
                .containsExactly("$.stages[0].steps[0].params.review_url field_unknown");
        assertThat(problems(v2Exit("'on': 'timer.fired', 'if': {'eq': ['event.timer', 'review_request']}")))
                .isEmpty();
        assertThat(problems(v2Exit("'on': 'timer.fired', 'if': {'eq': ['event.timer', 'reminder']}")))
                .as("not a timer type yet")
                .singleElement()
                .asString()
                .endsWith(" condition_invalid");
    }

    @Test
    void onlyTheThankYouAndTheReviewRequestTakeAMessageAndOnlyInFormatV2() {
        String message = "'message': {'text': 'Test text'}";
        assertThat(problems(v2Steps("{'type': 'review_request', 'params': {" + message + "}}")))
                .isEmpty();
        assertThat(problems(v2Steps("{'type': 'quote', 'params': {" + message + "}}")))
                .as("a quote's message waits for Phase 5's quote")
                .containsExactly("$.stages[0].steps[0].params.message field_unknown");
        assertThat(problems(v1("{'key': 'new', 'name': 'New', 'step': 'close', 'params': {" + message + "}},"
                        + " {'key': 'needs_human'}")))
                .as("format v1 stays as it was")
                .containsExactly("$.stages[0].params.message field_unknown");
    }

    @Test
    void aTemplateTheBusinessDoesNotHaveIsReportedAtItsTemplate() {
        String at = "$.stages[0].steps[0].params.message.template";
        assertThat(problems(closing("{'template': {'name': 'test_thanks', 'language': 'hi'}}")))
                .as("another language is another template")
                .containsExactly(at + " message_template_unknown");
        assertThat(problems(closing("{'text': 'Test', 'template': {'name': 'other', 'language': 'en'}}")))
                .containsExactly(at + " message_template_unknown");
        assertThat(problems(closing("{'template': {'name': '', 'language': 'en'}}")))
                .as("looked up only once its name and language are valid")
                .containsExactly(at + ".name value_invalid");
        ConfigJson.Parsed parsed = ConfigJson.parse(closing("{'template': {'name': 'other', 'language': 'en'}}"));
        assertThat(ConfigValidator.validate(parsed.document(), "shoot_production"))
                .as("not looked up without a lookup (Northstar's own templates)")
                .isEmpty();
    }

    // A follow-up's message and what follows its last attempt (step 3.6b)

    @Test
    void aFollowUpsMessageHasAStepMessagesShapeAndItsTemplateIsLookedUp() {
        String at = "$.stages[0].timers[0].message";
        assertThat(problems(following("'message': {'text': 'Test nudge'}"))).isEmpty();
        assertThat(problems(following(
                        "'message': {'template': {'name': 'test_thanks', 'language': 'en', 'values': ['Test']}}")))
                .isEmpty();
        assertThat(problems(following("'message': {}"))).containsExactly(at + ".text field_required");
        assertThat(problems(following("'message': 'Test nudge'"))).containsExactly(at + " type_invalid");
        assertThat(problems(following("'message': {'template': {'name': 'other', 'language': 'en'}}")))
                .containsExactly(at + ".template message_template_unknown");

        WorkflowGraph.FollowUp read = WorkflowGraph.parse(following("'message': {'text': 'Test nudge'}"))
                .graph()
                .followUp("new")
                .orElseThrow();
        assertThat(read.message()).isEqualTo(new ClientMessages.Message("Test nudge", null));
        assertThat(read.afterLast()).isEqualTo("none");
        assertThat(read.hasFinalFiring()).isFalse();
    }

    @Test
    void whatFollowsTheLastAttemptHasItsHoursExactlyWhenItMovesTheLeadLaterThanTheLastAttempt() {
        String at = "$.stages[0].timers[0]";
        assertThat(problems(following("'after_last': 'none'"))).isEmpty();
        assertThat(problems(following("'after_last': 'lost', 'after_last_hours': 48")))
                .isEmpty();
        assertThat(problems(following("'after_last': 'needs_human', 'after_last_hours': 25")))
                .isEmpty();

        assertThat(problems(following("'after_last': 'lost'")))
                .containsExactly(at + ".after_last_hours field_required");
        assertThat(problems(following("'after_last_hours': 48")))
                .as("none, the default, takes no hours")
                .containsExactly(at + ".after_last_hours value_invalid");
        assertThat(problems(following("'after_last': 'none', 'after_last_hours': 48")))
                .containsExactly(at + ".after_last_hours value_invalid");
        assertThat(problems(following("'after_last': 'lost', 'after_last_hours': 24")))
                .as("no later than the last attempt")
                .containsExactly(at + ".after_last_hours value_invalid");
        assertThat(problems(following(
                        "'after_hours': [4, 24], 'max_attempts': 1",
                        "'after_last': 'lost', 'after_last_hours': 6",
                        true)))
                .as("the last attempt is the first here")
                .isEmpty();
        assertThat(problems(following("'after_last': 'later'"))).containsExactly(at + ".after_last value_invalid");
        assertThat(problems(following("'after_last': 'lost', 'after_last_hours': 'two days'")))
                .containsExactly(at + ".after_last_hours type_invalid");
        assertThat(problems(following(
                        "'after_hours': [4, 24], 'max_attempts': 2",
                        "'after_last': 'lost', 'after_last_hours': 48",
                        false)))
                .as("lost needs the config's lost stage")
                .containsExactly(at + ".after_last stage_unknown");

        WorkflowGraph.FollowUp read = WorkflowGraph.parse(
                        following("'after_last': 'needs_human', 'after_last_hours': 48"))
                .graph()
                .followUp("new")
                .orElseThrow();
        assertThat(read.afterLast()).isEqualTo("needs_human");
        assertThat(read.afterLastHours()).isEqualTo(48);
        assertThat(read.hasFinalFiring()).isTrue();
    }

    // A job's tasks and a follow-up's task (step 3.9c)

    @Test
    void aJobsTasksAreOneToTwentyEachWithAOneLineTitleAndAnOptionalDueTime() {
        String at = "$.stages[0].steps[0].params.tasks";
        assertThat(problems(jobTasks(
                        "[{'title': 'Prepare the kit', 'due_after_hours': 24}, {'title': 'Book the crew'}]",
                        "'overdue_after_hours': 2")))
                .isEmpty();
        assertThat(problems(jobTasks("[{'title': '" + "é".repeat(200) + "', 'due_after_hours': 8760},"
                        + " {'title': 'Now', 'due_after_hours': 0}]")))
                .as("200 characters, a year, and at once")
                .isEmpty();
        String twenty = IntStream.range(0, 20)
                .mapToObj(n -> "{'title': 'Task " + n + "'}")
                .collect(Collectors.joining(", ", "[", "]"));
        assertThat(problems(jobTasks(twenty))).isEmpty();

        assertThat(problems(jobTasks("[]"))).containsExactly(at + " value_invalid");
        assertThat(problems(jobTasks(twenty.replace("]", ", {'title': 'One too many'}]"))))
                .containsExactly(at + " value_invalid");
        assertThat(problems(jobTasks("[{'title': 'Kit'}, {'title': ''}, 7]")))
                .as("an empty title and a task that is no object, each at its place")
                .containsExactly(at + "[1].title value_invalid", at + "[2] type_invalid");
        assertThat(problems(jobTasks("{'title': 'Kit'}"))).containsExactly(at + " type_invalid");
        assertThat(problems(jobTasks("[{'due_after_hours': 4}]"))).containsExactly(at + "[0].title field_required");
        assertThat(problems(jobTasks("[{'title': '   '}]"))).containsExactly(at + "[0].title value_invalid");
        assertThat(problems(jobTasks("[{'title': '" + "x".repeat(201) + "'}]")))
                .containsExactly(at + "[0].title value_invalid");
        assertThat(problems(jobTasks("[{'title': 'Two\\nlines'}]")))
                .as("one line, as a member's task title")
                .containsExactly(at + "[0].title value_invalid");
        assertThat(problems(jobTasks("[{'title': 'Tab\\there'}]"))).containsExactly(at + "[0].title value_invalid");
        assertThat(problems(jobTasks("[{'title': 7}]"))).containsExactly(at + "[0].title type_invalid");
        assertThat(problems(jobTasks("[{'title': 'Kit', 'due_after_hours': -1}]")))
                .containsExactly(at + "[0].due_after_hours value_invalid");
        assertThat(problems(jobTasks("[{'title': 'Kit', 'due_after_hours': 8761}]")))
                .containsExactly(at + "[0].due_after_hours value_invalid");
        assertThat(problems(jobTasks("[{'title': 'Kit', 'due_after_hours': 2.5}]")))
                .containsExactly(at + "[0].due_after_hours type_invalid");
        assertThat(problems(jobTasks("[{'title': 'Kit', 'owner': 'admin'}]")))
                .containsExactly(at + "[0].owner field_unknown");
        assertThat(problems(v2Steps("{'type': 'close', 'params': {'tasks': [{'title': 'Kit'}]}}")))
                .as("only a job step has tasks")
                .containsExactly(at + " field_unknown");
        assertThat(problems(v1("{'key': 'new', 'name': 'New', 'step': 'job', 'params': {'tasks': [{'title': 'Kit'}]}},"
                        + " {'key': 'needs_human'}")))
                .as("format v1 has none")
                .containsExactly("$.stages[0].params.tasks field_unknown");

        WorkflowGraph.Step job = WorkflowGraph.parse(jobTasks("[{'title': 'Kit', 'due_after_hours': 24}]"))
                .graph()
                .steps("new")
                .getFirst();
        assertThat(job.type()).isEqualTo("job");
    }

    @Test
    void aJobStepCreatesNoActionSoNoExitWaitsForOpenTasks() {
        assertThat(ConfigFormatV2.STEP_ACTIONS.get("job")).isEmpty();
        assertThat(problems(v2("{'key': 'new', 'name': 'New', 'steps': [{'type': 'job'}],"
                        + " 'exits': [{'to': 'needs_human', 'on': 'action.succeeded', 'action': 'open_tasks'}]},"
                        + " {'key': 'needs_human'}")))
                .containsExactly("$.stages[0].exits[0].action action_unknown");
    }

    @Test
    void aFollowUpsTaskIsRequiredWithTaskAndAllowedOnlyWithIt() {
        String at = "$.stages[0].timers[0]";
        String task = "'after_last_task': {'title': 'Call the client', 'due_after_hours': 4}";
        assertThat(problems(following("'after_last': 'task', 'after_last_hours': 48, " + task)))
                .isEmpty();
        assertThat(problems(following("'after_last': 'task', 'after_last_hours': 48,"
                        + " 'after_last_task': {'title': 'Call the client'}")))
                .as("with no due time")
                .isEmpty();

        assertThat(problems(following("'after_last': 'task', 'after_last_hours': 48")))
                .containsExactly(at + ".after_last_task field_required");
        assertThat(problems(following("'after_last': 'task', " + task)))
                .as("its hours, as lost's")
                .containsExactly(at + ".after_last_hours field_required");
        assertThat(problems(following("'after_last': 'lost', 'after_last_hours': 48, " + task)))
                .containsExactly(at + ".after_last_task value_invalid");
        assertThat(problems(following(task)))
                .as("none, the default")
                .containsExactly(at + ".after_last_task value_invalid");
        assertThat(problems(following("'after_last': 'task', 'after_last_hours': 48, 'after_last_task': 'Call'")))
                .containsExactly(at + ".after_last_task type_invalid");
        assertThat(problems(following("'after_last': 'task', 'after_last_hours': 48,"
                        + " 'after_last_task': {'title': 'Call', 'due_after_hours': 9000, 'to': 'admins'}")))
                .containsExactlyInAnyOrder(
                        at + ".after_last_task.due_after_hours value_invalid",
                        at + ".after_last_task.to field_unknown");
        assertThat(problems(json("{'schema_version': 1, 'stages': [{'key': 'new', 'name': 'New', 'timers': [{'type':"
                        + " 'follow_up', 'after_hours': [4, 24], 'max_attempts': 2,"
                        + " 'after_last_task': {'title': 'Call'}}]}, {'key': 'needs_human'}]}")))
                .as("format v1 has none")
                .containsExactly(at + ".after_last_task field_unknown");

        WorkflowGraph.FollowUp read = WorkflowGraph.parse(
                        following("'after_last': 'task', 'after_last_hours': 48, " + task))
                .graph()
                .followUp("new")
                .orElseThrow();
        assertThat(read.afterLast()).isEqualTo("task");
        assertThat(read.hasFinalFiring()).isTrue();
        assertThat(read.afterLastTask()).isEqualTo(new WorkflowGraph.TaskDefinition("Call the client", 4));
        assertThat(StageTimers.finalFiringMoves(
                        "new",
                        WorkflowGraph.parse(following("'after_last': 'task', 'after_last_hours': 48, " + task))
                                .graph()))
                .as("a task's final firing moves no lead")
                .isFalse();
        assertThat(StageTimers.finalFiringMoves(
                        "new",
                        WorkflowGraph.parse(following("'after_last': 'lost', 'after_last_hours': 48"))
                                .graph()))
                .isTrue();
    }

    @Test
    void formatV1HasNoneOfAFollowUpsNewMembers() {
        assertThat(
                        problems(
                                json(
                                        "{'schema_version': 1, 'stages': [{'key': 'new', 'name': 'New', 'timers': [{'type':"
                                                + " 'follow_up', 'after_hours': [4, 24], 'max_attempts': 2, 'message': {'text': 'Test'},"
                                                + " 'after_last': 'lost', 'after_last_hours': 48}]}, {'key': 'needs_human'}, {'key': 'lost'}]}")))
                .containsExactlyInAnyOrder(
                        "$.stages[0].timers[0].message field_unknown",
                        "$.stages[0].timers[0].after_last field_unknown",
                        "$.stages[0].timers[0].after_last_hours field_unknown");
    }

    @Test
    void formatV2sQuietHoursAreANoticeThatRefusesNothing() {
        String withQuietHours = v2With(
                "{'key': 'new', 'name': 'New'}, {'key': 'needs_human'}",
                "'quiet_hours': {'start': '21:00', 'end': '09:00'}");
        assertThat(problems(withQuietHours)).isEmpty();
        assertThat(ConfigValidator.notices(ConfigJson.stored(withQuietHours)))
                .containsExactly(new ConfigNotice("$.quiet_hours", "quiet_hours_ignored"));
        assertThat(ConfigValidator.notices(ConfigJson.stored(json(
                        "{'schema_version': 1, 'quiet_hours': {'start': '21:00', 'end': '09:00'}, 'stages': []}"))))
                .as("format v1, the default template's revision 1 included, reports none")
                .isEmpty();
        assertThat(ConfigValidator.notices(ConfigJson.stored(v2("{'key': 'new', 'name': 'New'}"))))
                .isEmpty();
    }

    @Test
    void formatV2sApprovalSettingsAreNoticesInDocumentOrderThatRefuseNothing() {
        String withApproval = json("{'schema_version': 2, 'approval_mode': true,"
                + " 'stages': [{'key': 'new', 'name': 'New', 'approval': true,"
                + " 'exits': [{'to': 'quoted', 'on': 'message.received'}]},"
                + " {'key': 'quoted', 'name': 'Quoted', 'exits': [{'to': 'won', 'on': 'message.received'}]},"
                + " {'key': 'won', 'name': 'Won', 'approval': false}, {'key': 'needs_human'}],"
                + " 'quiet_hours': {'start': '21:00', 'end': '09:00'}}");
        assertThat(problems(withApproval)).isEmpty();
        assertThat(ConfigValidator.notices(ConfigJson.stored(withApproval)))
                .as("the business's approval_mode decides (step 3.7a): each is reported, none refused")
                .containsExactly(
                        new ConfigNotice("$.approval_mode", "approval_ignored"),
                        new ConfigNotice("$.stages[0].approval", "approval_ignored"),
                        new ConfigNotice("$.stages[2].approval", "approval_ignored"),
                        new ConfigNotice("$.quiet_hours", "quiet_hours_ignored"));
        assertThat(ConfigValidator.notices(ConfigJson.stored(json("{'schema_version': 1, 'approval_mode': true,"
                        + " 'stages': [{'key': 'new', 'name': 'New', 'approval': true}]}"))))
                .as("format v1 reports none")
                .isEmpty();
    }

    @Test
    void everyStepTypeHasItsActionNames() {
        assertThat(ConfigFormatV2.STEP_ACTIONS).containsOnlyKeys(ConfigFormatV1.STEPS.keySet());
        assertThat(ConfigFormatV2.STEP_ACTIONS.get("quote")).containsExactly("send_quote");
        assertThat(ConfigFormatV2.STEP_ACTIONS.get("schedule")).containsExactlyInAnyOrder("hold_slot", "create_events");
        assertThat(ConfigFormatV2.STEP_ACTIONS.get("close"))
                .containsExactlyInAnyOrder("send_thank_you", "send_purchase_event");
        assertThat(ConfigFormatV2.STEP_ACTIONS.get("qualify")).isEmpty();
    }

    @Test
    void theDeclaredValuesAreTheCodesTheirEventsCarry() {
        assertThat(ConfigFormatV2.EVENT_FIELDS.get("message.received").get("message_type"))
                .as("2.4b's stored message types")
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(InboundMessageType.values())
                        .map(InboundMessageType::code)
                        .toList());
        assertThat(ConfigFormatV2.EVENT_FIELDS.get("message.received").get("lead"))
                .as("a message without a lead (none) never reaches an exit")
                .containsExactlyInAnyOrder(
                        EngineEvents.LeadOutcome.OPENED.code(), EngineEvents.LeadOutcome.JOINED.code());
        assertThat(ConfigFormatV2.EVENT_FIELDS.get("staff.action").get("action"))
                .as("take over, hand back and a stage move are global triggers")
                .doesNotContain(
                        EngineEvents.StaffActionKind.TAKE_OVER.code(),
                        EngineEvents.StaffActionKind.HAND_BACK.code(),
                        EngineEventsService.MOVE_STAGE)
                .contains("mark_started", "mark_done");
        assertThat(ConfigFormatV2.EVENTS)
                .containsAll(ConfigFormatV1.EVENTS)
                .contains("lead.created")
                .containsAll(ConfigFormatV2.EVENT_FIELDS.keySet())
                .doesNotContain("optout.received");
    }

    // Helpers.

    private static final List<String> STEP_TYPES =
            List.copyOf(new java.util.TreeSet<>(ConfigFormatV1.STEPS.keySet())).stream()
                    .filter(type -> !type.equals("payment"))
                    .toList();

    /** JSON written with ' for " (none of these configs needs an apostrophe). */
    private static String json(String singleQuoted) {
        return singleQuoted.replace('\'', '"');
    }

    private static String v1(String stages) {
        return json("{'schema_version': 1, 'stages': [" + stages + "]}");
    }

    private static String v2(String stages) {
        return json("{'schema_version': 2, 'stages': [" + stages + "]}");
    }

    /** A v2 config with these stages and these members after them. */
    private static String v2With(String stages, String members) {
        return json("{'schema_version': 2, 'stages': [" + stages + "], " + members + "}");
    }

    /** The smallest v2 config, with these steps in the stage new. */
    private static String v2Steps(String steps) {
        return v2("{'key': 'new', 'name': 'New', 'steps': [" + steps + "]}, {'key': 'needs_human'}");
    }

    /** The smallest v2 config, with a job step in new with these tasks and these other params. */
    private static String jobTasks(String tasks, String... params) {
        String others = params.length == 0 ? "" : ", " + String.join(", ", params);
        return v2Steps("{'type': 'job', 'params': {'tasks': " + tasks + others + "}}");
    }

    /** The smallest v2 config, with an exit from new to Needs Human with these members. */
    private static String v2Exit(String members) {
        return v2("{'key': 'new', 'name': 'New', 'exits': [{'to': 'needs_human', " + members + "}]},"
                + " {'key': 'needs_human'}");
    }

    /** The smallest v2 config with a lost stage, whose new follows up 4 h and 24 h after with these members too. */
    private static String following(String members) {
        return following("'after_hours': [4, 24], 'max_attempts': 2", members, true);
    }

    private static String following(String timing, String members, boolean lost) {
        return v2("{'key': 'new', 'name': 'New', 'timers': [{'type': 'follow_up', " + timing + ", " + members + "}]},"
                + " {'key': 'needs_human'}" + (lost ? ", {'key': 'lost'}" : ""));
    }

    /** The smallest v2 config, with a close step in new whose message is this. */
    private static String closing(String message) {
        return v2Steps("{'type': 'close', 'params': {'message': " + message + "}}");
    }

    private static ClientMessages.Message message(String config) {
        return WorkflowGraph.parse(config).graph().steps("new").getFirst().message();
    }

    /** The same exit in the smallest v1 config. */
    private static String v1Exit(String members) {
        return v1("{'key': 'new', 'name': 'New', 'exits': [{'to': 'needs_human', " + members + "}]},"
                + " {'key': 'needs_human'}");
    }

    /** The business's templates here: test_thanks in English and test_review in US English. */
    private static final ConfigValidator.TemplateLookup TEMPLATES =
            (name, language) -> ("test_thanks".equals(name) && "en".equals(language))
                    || ("test_review".equals(name) && "en_US".equals(language));

    private static List<String> problems(String text) {
        ConfigJson.Parsed parsed = ConfigJson.parse(text);
        List<ConfigProblem> found = parsed.isStorable()
                ? ConfigValidator.validate(parsed.document(), "shoot_production", TEMPLATES)
                : parsed.refused();
        return found.stream()
                .map(problem -> problem.path() + " " + problem.code())
                .toList();
    }
}
