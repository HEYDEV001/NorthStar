package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.ApiException;
import com.northstar.fakes.FakeCall;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.Attention;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Retry and Skip of a stopped step (step 3.8b, workflow-spec.md section 10; integration-specs.md section 2, A retried
 * send) from the needs-attention item to Meta, against Postgres with RLS on, the real engine, the worker's credential
 * store and the fake Cloud API: a failed send retried as a new send in its place, which the step waits for and finishes
 * with, and a retry of that retry; the step's message chosen by the window now; a failed edited send resent as the edit
 * from its editor, never the draft (decided 6 Dec 2026); a step stopped with no conversation, and a review request whose
 * timer was cancelled, sent now; W32; a paused lead; Skip ending the step so the run goes on, with its open actions
 * skipped through the closing hook. The engine processes each Retry's and Skip's event as {@code member_step}. Texts are
 * neutral test values.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
class AttentionRetryTests {

    private static final String THANKS = "Test thank-you text";
    private static final String DRAFT = "Test draft text";
    private static final String EDITED = "Test edited text";

    // Work's steps: close, whose message has a text and the business's template, then qualify, which is not built.
    private static final String CLOSE_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work",
                "steps": [{"type": "close", "params": {"message": {"text": "%s",
                            "template": {"name": "%s", "language": "en", "values": ["Test value"]}}}},
                          {"type": "qualify"}]},
               {"key": "needs_human"}
             ]}""";

    // Work's one step is a review request, sent a day after it starts.
    private static final String REVIEW_CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work",
                "steps": [{"type": "review_request",
                           "params": {"message": {"text": "Test review text"}, "delay_hours": 24}}]},
               {"key": "needs_human"}
             ]}""";

    private final Attention attention;
    private final Approvals approvals;
    private final ClientMessages clients;
    private final ExecuteActionHandler executeAction;
    private final ProcessEngineEventHandler engine;
    private final FakeWhatsAppSender whatsApp;
    private final CredentialStore credentials;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    AttentionRetryTests(
            @Autowired Attention attention,
            @Autowired Approvals approvals,
            @Autowired ClientMessages clients,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired CredentialStore credentials,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.attention = attention;
        this.approvals = approvals;
        this.clients = clients;
        this.executeAction = executeAction;
        this.engine = engine;
        this.whatsApp = whatsApp;
        this.credentials = credentials;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    // Retry

    @Test
    void aFailedSendIsRetriedAsANewSendInItsPlaceWhichTheStepWaitsForAndFinishesWith() {
        Shop shop = shop(CLOSE, true, true);
        startSteps(shop);
        UUID failed = stepSend(shop, "send_thank_you");
        UUID failedMessage = messageOf(failed);
        fail(shop, failed);
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");

        UUID resolutionId = UUID.randomUUID();
        Attention.Resolved resolved =
                asAdmin(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, failed, resolutionId));

        assertThat(resolved.outcome()).isEqualTo(Attention.Outcome.RETRIED);
        assertThat(resolved.resolutionId()).isEqualTo(resolutionId);
        assertThat(resolved.replacesActionId()).isEqualTo(failed);
        assertThat(resolved.actionStatus()).isEqualTo("pending");
        assertThat(resolved.membershipId()).isEqualTo(shop.adminMembership());
        UUID retried = resolved.actionId();
        assertThat(actionRow(retried))
                .as("pending, no review (the thank-you never waits), the business's mode, keyed by what it replaces")
                .isEqualTo("whatsapp.send|pending|none|automatic|retry:" + failed + "|" + shop.lead() + "|"
                        + shop.entry() + "|0|send_thank_you|" + failed);
        UUID message = messageOf(retried);
        assertThat(message).isNotEqualTo(failedMessage);
        assertThat(messageRow(message))
                .as("the step's own message again: an automated text, inside the window")
                .isEqualTo("text|" + THANKS + "|system|none|queued|");
        assertThat(runs(shop)).as("started again").containsExactly("0|close|started|");
        assertThat(audit(shop))
                .containsExactly("step.retried|stopped|started|" + shop.adminUser() + "|" + runId(shop, 0));
        assertThat(memberTimeline(shop))
                .containsExactly(
                        "retried|" + shop.adminMembership() + "|" + resolutionId + "||" + retried + "|" + failed + "|");
        assertThat(eventPayload(
                        resolutionId,
                        "action",
                        "item_kind",
                        "item_id",
                        "action_id",
                        "replaces_action_id",
                        "action_status",
                        "membership_id"))
                .isEqualTo("retry_step|failed_action|" + failed + "|" + retried + "|" + failed + "|pending|"
                        + shop.adminMembership());
        assertThat(listed(shop)).as("replaced in its step: no longer listed").doesNotContain(failed);

        process(shop, resolutionId);
        assertThat(outcome(resolutionId)).isEqualTo("member_step");
        assertThat(runs(shop)).as("the step waits for its new send").containsExactly("0|close|started|");

        executeAction.run(new ExecuteAction(shop.tenant(), retried));
        assertThat(whatsApp.sent(message)).hasSize(1);
        process(shop, eventByKey("action.succeeded:" + retried));
        assertThat(runs(shop))
                .as("the failed send no longer counts: the step finished, and the run went on")
                .containsExactly("0|close|finished|", "1|qualify|skipped|not_built");
    }

    @Test
    void aRetriedSendThatFailsAgainIsRetriedInItsTurn() {
        Shop shop = shop(CLOSE, true, true);
        startSteps(shop);
        UUID first = stepSend(shop, "send_thank_you");
        fail(shop, first);
        UUID second = asStaff(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, first, UUID.randomUUID()))
                .actionId();
        fail(shop, second);
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");

        assertThatThrownBy(() ->
                        asStaff(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, first, UUID.randomUUID())))
                .as("the first is replaced already")
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("already_handled"));
        UUID third = asStaff(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, second, UUID.randomUUID()))
                .actionId();

        assertThat(actionRow(third))
                .isEqualTo("whatsapp.send|pending|none|automatic|retry:" + second + "|" + shop.lead() + "|"
                        + shop.entry() + "|0|send_thank_you|" + second);
        assertThat(runs(shop)).containsExactly("0|close|started|");
    }

    @Test
    void aRetryChoosesTheStepsMessageByTheWindowNow() {
        Shop shop = shop(CLOSE, true, true);
        startSteps(shop);
        UUID failed = stepSend(shop, "send_thank_you");
        assertThat(messageRow(messageOf(failed))).startsWith("text|");
        fail(shop, failed);
        window(shop, false);

        UUID retried = asAdmin(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, failed, UUID.randomUUID()))
                .actionId();

        assertThat(messageRow(messageOf(retried)))
                .as("outside the window now: the step's template")
                .isEqualTo("template|Thank you Test value|system|none|queued|");
    }

    @Test
    void aFailedEditedSendIsResentAsTheEditFromItsEditorAndNeverAsTheDraft() {
        Shop shop = shop(CLOSE, true, true);
        startedRun(shop, 0, "close");
        UUID draft = waitingText(shop);
        UUID edit = asStaff(shop, () -> approvals.edit(draft, new ClientMessages.Edit.Text(EDITED)))
                .replacement()
                .id();
        fail(shop, edit);
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");

        window(shop, false);
        long outbound = outbound(shop);
        assertThatThrownBy(() ->
                        asAdmin(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, edit, UUID.randomUUID())))
                .as("a text outside the window, as for the edit itself")
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("window_closed"));
        assertThat(outbound(shop)).as("nothing stored").isEqualTo(outbound);
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");

        window(shop, true);
        Attention.Resolved resolved =
                asAdmin(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, edit, UUID.randomUUID()));

        UUID resent = resolved.actionId();
        assertThat(actionRow(resent))
                .isEqualTo("whatsapp.send|pending|none|automatic|retry:" + edit + "|" + shop.lead() + "|" + shop.entry()
                        + "|0|send_thank_you|" + edit);
        UUID message = messageOf(resent);
        assertThat(messageRow(message))
                .as("the edited text, from the member who edited it (not the admin retrying), never the draft")
                .isEqualTo("text|" + EDITED + "|staff|" + shop.staff() + "|queued|");
        assertThat(messageLeadAndConversation(message)).isEqualTo(shop.lead() + "|" + shop.conversation());

        executeAction.run(new ExecuteAction(shop.tenant(), resent));
        assertThat(whatsApp.sent(message))
                .singleElement()
                .satisfies(sent -> assertThat(sent.body()).isEqualTo(new WhatsAppSender.Text(EDITED)));
        assertThat(whatsApp.sent().stream().filter(sent -> sent.body().equals(new WhatsAppSender.Text(DRAFT))))
                .as("the draft was never sent")
                .isEmpty();
    }

    @Test
    void aStepStoppedWithNoConversationIsRefusedUntilTheLeadHasOneThenSendsUnderTheStepsKey() {
        Shop shop = shop(CLOSE, true, false);
        startSteps(shop);
        assertThat(runs(shop)).containsExactly("0|close|stopped|no_conversation");
        UUID run = runId(shop, 0);

        assertThatThrownBy(
                        () -> asAdmin(shop, () -> attention.retry(Attention.Kind.STOPPED_STEP, run, UUID.randomUUID())))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    assertThat(((ApiException) e).code()).isEqualTo("step_refused");
                    assertThat(((ApiException) e).details()).containsEntry("reason", "no_conversation");
                });
        assertThat(runs(shop)).containsExactly("0|close|stopped|no_conversation");

        admin.sql("update northstar.leads set conversation_id = :c where id = :id")
                .param("c", shop.conversation())
                .param("id", shop.lead())
                .update();
        Attention.Resolved resolved =
                asAdmin(shop, () -> attention.retry(Attention.Kind.STOPPED_STEP, run, UUID.randomUUID()));

        assertThat(resolved.replacesActionId()).isNull();
        assertThat(actionRow(resolved.actionId()))
                .isEqualTo("whatsapp.send|pending|none|automatic|step:" + shop.entry() + ":0:send_thank_you|"
                        + shop.lead() + "|" + shop.entry() + "|0|send_thank_you|");
        assertThat(runs(shop)).containsExactly("0|close|started|");
    }

    @Test
    void aReviewRequestWhoseTimerWasCancelledSendsNowAndWaitsForItsSendNotTheTimer() {
        Shop shop = shop(REVIEW_CONFIG, true, true);
        startSteps(shop);
        admin.sql("update northstar.timers set status = 'cancelled', reason = 'taken_over' where lead_id = :lead")
                .param("lead", shop.lead())
                .update();
        process(shop, event(shop, "message.received"));
        assertThat(runs(shop)).containsExactly("0|review_request|stopped|timer_cancelled");

        Attention.Resolved resolved =
                asAdmin(shop, () -> attention.retry(Attention.Kind.STOPPED_STEP, runId(shop, 0), UUID.randomUUID()));

        assertThat(actionRow(resolved.actionId()))
                .as("sent now, under the step's key")
                .isEqualTo("whatsapp.send|pending|none|automatic|step:" + shop.entry() + ":0:send_review_request|"
                        + shop.lead() + "|" + shop.entry() + "|0|send_review_request|");
        process(shop, resolved.resolutionId());
        assertThat(runs(shop))
                .as("the cancelled timer no longer stops it: its send decides")
                .containsExactly("0|review_request|started|");
        executeAction.run(new ExecuteAction(shop.tenant(), resolved.actionId()));
        process(shop, eventByKey("action.succeeded:" + resolved.actionId()));
        assertThat(runs(shop)).containsExactly("0|review_request|finished|");
    }

    @Test
    void W32_aRetryToAnOptedOutClientIsRefusedAndStoresNothing() {
        Shop shop = shop(CLOSE, true, true);
        startSteps(shop);
        UUID failed = stepSend(shop, "send_thank_you");
        fail(shop, failed);
        admin.sql("""
                        update northstar.contacts set consent_state = 'opted_out', opt_out_at = now(),
                          last_opt_out_at = now()
                        where id = :id""").param("id", shop.contact()).update();
        long outbound = outbound(shop);
        long actions = actions(shop);

        assertThatThrownBy(() ->
                        asAdmin(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, failed, UUID.randomUUID())))
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("contact_opted_out"));

        assertThat(outbound(shop)).isEqualTo(outbound);
        assertThat(actions(shop)).isEqualTo(actions);
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");
        assertThat(audit(shop)).isEmpty();
    }

    // Skip

    @Test
    void skipEndsTheStepWithTheMembersReasonAndTheRunGoesOn() {
        Shop shop = shop(CLOSE, true, true);
        startSteps(shop);
        UUID failed = stepSend(shop, "send_thank_you");
        fail(shop, failed);

        UUID resolutionId = UUID.randomUUID();
        Attention.Resolved resolved = asStaff(
                shop,
                () -> attention.skip(Attention.Kind.FAILED_ACTION, failed, MoveReason.HANDLED_OFFLINE, resolutionId));

        assertThat(resolved.outcome()).isEqualTo(Attention.Outcome.SKIPPED);
        assertThat(resolved.reason()).isEqualTo(MoveReason.HANDLED_OFFLINE);
        assertThat(resolved.actionId()).isNull();
        assertThat(runs(shop)).containsExactly("0|close|skipped|staff_skipped");
        assertThat(actionState(failed)).as("a failed action stays as it is").isEqualTo("failed|");
        assertThat(audit(shop))
                .containsExactly("step.skipped|stopped|skipped|" + shop.staffUser() + "|" + runId(shop, 0));
        assertThat(memberTimeline(shop))
                .containsExactly("skipped|" + shop.staff() + "|" + resolutionId + "|staff_skipped|||handled_offline");
        assertThat(eventPayload(resolutionId, "action", "item_kind", "item_id", "reason", "membership_id"))
                .isEqualTo("skip_step|failed_action|" + failed + "|handled_offline|" + shop.staff());
        assertThat(listed(shop)).as("its step skipped: no longer listed").doesNotContain(failed);

        process(shop, resolutionId);
        assertThat(outcome(resolutionId)).isEqualTo("member_step");
        assertThat(runs(shop))
                .as("the next step ran")
                .containsExactly("0|close|skipped|staff_skipped", "1|qualify|skipped|not_built");
    }

    @Test
    void skipSkipsTheStepsOpenActionsThroughTheClosingHook() {
        Shop shop = shop(CLOSE, true, true);
        startedRun(shop, 0, "close");
        UUID draft = waitingText(shop);
        UUID draftMessage = messageOf(draft);
        admin.sql("update northstar.step_runs set status = 'stopped', reason = 'action_cancelled' where lead_id = :l")
                .param("l", shop.lead())
                .update();

        asAdmin(
                shop,
                () -> attention.skip(Attention.Kind.STOPPED_STEP, runId(shop, 0), MoveReason.OTHER, UUID.randomUUID()));

        assertThat(actionState(draft)).as("skipped, with no cancel reason").isEqualTo("skipped|");
        assertThat(messageRow(draftMessage)).isEqualTo("text|" + DRAFT + "|system|none|failed|step_skipped");
        assertThat(reminders(draft)).isEqualTo("1|cancelled|action_closed,2|cancelled|action_closed");
        assertThat(runs(shop)).containsExactly("0|close|skipped|staff_skipped");
    }

    @Test
    void whileTheLeadIsPausedRetryIsRefusedAndASkippedStepsRunGoesOnOnlyAfterTheHandBack() {
        Shop shop = shop(CLOSE, true, true);
        startSteps(shop);
        UUID failed = stepSend(shop, "send_thank_you");
        fail(shop, failed);
        paused(shop, true);

        assertThatThrownBy(() ->
                        asAdmin(shop, () -> attention.retry(Attention.Kind.FAILED_ACTION, failed, UUID.randomUUID())))
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("automation_paused"));
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");

        UUID skip = asAdmin(
                        shop,
                        () -> attention.skip(
                                Attention.Kind.FAILED_ACTION, failed, MoveReason.CLIENT_REQUEST, UUID.randomUUID()))
                .resolutionId();
        process(shop, skip);
        assertThat(outcome(skip)).isEqualTo("member_step");
        assertThat(runs(shop)).as("nothing starts while paused").containsExactly("0|close|skipped|staff_skipped");

        paused(shop, false);
        process(shop, event(shop, "message.received"));
        assertThat(runs(shop)).containsExactly("0|close|skipped|staff_skipped", "1|qualify|skipped|not_built");
    }

    // Helpers

    private static final String CLOSE = "close";

    /**
     * A business with WhatsApp connected and its template, a lead in Work (with no step run yet) assigned to a staff
     * member, its conversation assigned to them too (or no conversation on the lead), the window open or closed, in
     * automatic mode.
     */
    private record Shop(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID contact,
            UUID conversation,
            String template,
            UUID lead,
            UUID entry) {}

    private Shop shop(String config, boolean windowOpen, boolean leadHasConversation) {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        data.approvalMode(tenant, false);
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        connect(tenant);
        String template = "test_thanks_" + UUID.randomUUID().toString().replace("-", "");
        admin.sql("""
                        insert into northstar.message_templates
                          (tenant_id, name, language, category, body, variables, status)
                        values (:t, :name, 'en', 'UTILITY', 'Thank you {{1}}',
                                '{"format": "positional", "names": ["1"]}', 'approved')""").param("t", tenant).param("name", template).update();
        String document = CLOSE.equals(config) ? CLOSE_CONFIG.formatted(THANKS, template) : config;
        UUID version = data.workflow(tenant, document).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, staff);
        UUID entry = UUID.randomUUID();
        UUID lead = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           assigned_membership_id)
                        values (:t, :contact, :conversation, :version, 'work', 'direct', :entry, :staff)
                        returning id""")
                .param("t", tenant)
                .param("contact", contact)
                .param("conversation", leadHasConversation ? conversation : null)
                .param("version", version)
                .param("entry", entry)
                .param("staff", staff)
                .query(UUID.class)
                .single();
        Shop shop = new Shop(
                tenant,
                owner.userId(),
                owner.membershipId(),
                staffUser,
                staff,
                contact,
                conversation,
                template,
                lead,
                entry);
        window(shop, windowOpen);
        return shop;
    }

    private void connect(UUID tenant) {
        UUID credential = UUID.randomUUID();
        SystemScope.call(tenant, () -> {
            try (Secret secret = Secret.ofUtf8("EAAG-test-token-" + UUID.randomUUID())) {
                return credentials.insertIfAbsent(credential, "whatsapp", secret, null);
            }
        });
        admin.sql("""
                        insert into northstar.integrations (tenant_id, provider, status, credential_id)
                        values (:t, 'whatsapp', 'connected', :c)""").param("t", tenant).param("c", credential).update();
    }

    private void window(Shop shop, boolean open) {
        String inbound = open ? "now() - interval '1 hour'" : "now() - interval '25 hours'";
        admin.sql("update northstar.conversations set last_inbound_at = " + inbound + ", last_contact_message_at = "
                        + inbound + " where id = :id")
                .param("id", shop.conversation())
                .update();
    }

    private void paused(Shop shop, boolean paused) {
        admin.sql("update northstar.conversations set automation_paused = :p where id = :id")
                .param("p", paused)
                .param("id", shop.conversation())
                .update();
    }

    /** The lead's steps run, as after any event the engine processes for it. */
    private void startSteps(Shop shop) {
        process(shop, event(shop, "message.received"));
    }

    /** A step run of the lead's entry, started, as the engine starts one. */
    private void startedRun(Shop shop, int index, String type) {
        admin.sql("""
                        insert into northstar.step_runs
                          (tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status)
                        values (:t, :lead, :entry, 'work', :index, :type, 'started')""")
                .param("t", shop.tenant())
                .param("lead", shop.lead())
                .param("entry", shop.entry())
                .param("index", index)
                .param("type", type)
                .update();
    }

    /** The close step's text send, queued as the engine queues one that staff approve; it waits for review. */
    private UUID waitingText(Shop shop) {
        ClientMessages.Result result = SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> clients.queue(
                        new ClientMessages.Send(
                                shop.lead(),
                                shop.conversation(),
                                shop.entry(),
                                new NewAction.Step(0, "send_thank_you"),
                                "step:" + shop.entry() + ":0:send_thank_you",
                                ActionMode.APPROVAL,
                                ActionApproval.STAFF),
                        new ClientMessages.Message(DRAFT, null),
                        ClientMessages.Choice.BY_WINDOW)));
        ActionView action = ((ClientMessages.Queued) result).action();
        assertThat(action.status()).isEqualTo("needs_review");
        return action.id();
    }

    /** Meta refuses the send for good; the engine then hears of it, and the step stops. */
    private void fail(Shop shop, UUID action) {
        whatsApp.provider().script(FakeWhatsAppSender.key(messageOf(action)), FakeCall.rejected("invalid_parameter"));
        executeAction.run(new ExecuteAction(shop.tenant(), action));
        assertThat(actionState(action)).startsWith("failed|");
        process(shop, eventByKey("action.failed:" + action));
    }

    private <T> T asAdmin(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.adminUser(), Role.ADMIN), work::get);
    }

    private <T> T asStaff(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.staffUser(), Role.STAFF), work::get);
    }

    private List<UUID> listed(Shop shop) {
        return asAdmin(shop, () -> attention.items(null, 100)).items().stream()
                .map(Attention.Item::id)
                .toList();
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private UUID event(Shop shop, String type) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", shop.lead())
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private UUID eventByKey(String key) {
        return admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private String outcome(UUID event) {
        return admin.sql("select outcome from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    /** These members of the event's payload, joined by '|' (empty for one it lacks). */
    private String eventPayload(UUID event, String... members) {
        StringBuilder sql = new StringBuilder("select ''");
        for (int i = 0; i < members.length; i++) {
            sql.append(i == 0 ? " || " : " || '|' || ")
                    .append("coalesce(payload ->> '")
                    .append(members[i])
                    .append("', '')");
        }
        return admin.sql(sql + " from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    /** The step's send of this name, as the step created it. */
    private UUID stepSend(Shop shop, String name) {
        return admin.sql("select id from northstar.actions where idempotency_key = :key")
                .param("key", "step:" + shop.entry() + ":0:" + name)
                .query(UUID.class)
                .single();
    }

    private UUID runId(Shop shop, int index) {
        return admin.sql("select id from northstar.step_runs where lead_id = :lead and step_index = :index")
                .param("lead", shop.lead())
                .param("index", index)
                .query(UUID.class)
                .single();
    }

    /** type|status|approval|mode|key|lead|entry|step index|step action|replaces (empty: none) */
    private String actionRow(UUID action) {
        return admin.sql("""
                        select type || '|' || status || '|' || coalesce(approval, 'none') || '|' || mode || '|'
                               || idempotency_key || '|' || lead_id || '|' || stage_entry_id || '|' || step_index
                               || '|' || step_action || '|' || coalesce(cast(replaces_action_id as text), '')
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** status|cancel reason */
    private String actionState(UUID action) {
        return admin.sql("select status || '|' || coalesce(cancel_reason, '') from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    private UUID messageOf(UUID action) {
        return admin.sql("select cast(payload ->> 'messageId' as uuid) from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
                .single();
    }

    /** type|body|sender type|sender membership or none|status|error code */
    private String messageRow(UUID message) {
        return admin.sql("""
                        select type || '|' || coalesce(body, '') || '|' || sender_type || '|'
                               || coalesce(cast(sender_membership_id as text), 'none') || '|' || status || '|'
                               || coalesce(error_code, '')
                        from northstar.messages where id = :id""").param("id", message).query(String.class).single();
    }

    private String messageLeadAndConversation(UUID message) {
        return admin.sql("select lead_id || '|' || conversation_id from northstar.messages where id = :id")
                .param("id", message)
                .query(String.class)
                .single();
    }

    /** attempt|status|reason of the action's approval reminders, by attempt (empty: none). */
    private String reminders(UUID action) {
        return admin.sql("""
                        select coalesce(string_agg(attempt || '|' || status || '|' || coalesce(reason, ''), ','
                                                   order by attempt), '')
                        from northstar.timers where action_id = :id""").param("id", action).query(String.class).single();
    }

    private long outbound(Shop shop) {
        return admin.sql("select count(*) from northstar.messages where conversation_id = :id and direction = 'out'")
                .param("id", shop.conversation())
                .query(Long.class)
                .single();
    }

    private long actions(Shop shop) {
        return admin.sql("select count(*) from northstar.actions where lead_id = :id")
                .param("id", shop.lead())
                .query(Long.class)
                .single();
    }

    /** action|from|to|actor|target of the business's step audit entries. */
    private List<String> audit(Shop shop) {
        return admin.sql("""
                        select action || '|' || (metadata ->> 'from') || '|' || (metadata ->> 'to') || '|'
                               || actor_user_id || '|' || target_id
                        from northstar.audit_log
                        where tenant_id = :t and action like 'step.%' order by created_at""").param("t", shop.tenant()).query(String.class).list();
    }

    /** summary|actor|ref|reason|action_id|replaces_action_id|move_reason of the lead's step rows a member wrote. */
    private List<String> memberTimeline(Shop shop) {
        return admin.sql("""
                        select summary || '|' || actor_membership_id || '|' || ref_id || '|'
                               || coalesce(data ->> 'reason', '') || '|' || coalesce(data ->> 'action_id', '') || '|'
                               || coalesce(data ->> 'replaces_action_id', '') || '|'
                               || coalesce(data ->> 'move_reason', '')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'step' and actor_type = 'staff' and ref_table = 'events'
                        order by occurred_at""").param("lead", shop.lead()).query(String.class).list();
    }

    /** index|type|status|reason of the lead's step runs. */
    private List<String> runs(Shop shop) {
        return admin.sql("""
                        select step_index || '|' || step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where lead_id = :lead order by step_index""").param("lead", shop.lead()).query(String.class).list();
    }
}
