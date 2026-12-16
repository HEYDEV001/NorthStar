package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.contacts.OutboundMessages;
import com.northstar.fakes.WhatsAppPayloads;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.ConfigProblem;
import com.northstar.workflow.MessageTemplateNames;
import com.northstar.workflow.WorkflowConfigInvalidException;
import com.northstar.workflow.Workflows;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * A step's message to the client (step 3.5b, workflow-spec.md sections 5, 6, 12 and 15; integration-specs.md section 2)
 * from the engine's event to Meta, against Postgres with RLS on, the worker's real credential store and the fake Cloud
 * API, through the app's own {@code close} executor (step 3.5c), which sends the step's thank-you
 * ({@code send_thank_you}) when it has one: with none it sends nothing and finishes, and its Purchase event waits for
 * step 7.3. Covers the window and template choice (all four cases), a text alone outside the window failing visibly, W33 (the template sent
 * after a text the window refused, once), W34 (a template not approved when the send runs), nothing queued for a lead
 * with no conversation, an unknown template or values that do not fit, a paused conversation, a
 * thank-you that never waits for review whatever the config's approval says (step 3.7a), message.status recorded on the send's lead, the publish check ({@code message_template_unknown}),
 * P1, P9 and P10. And the AI's sends through the same port (step 4.4b): stored as the AI's, once, never waiting for
 * review, refused and cancelled as the system's are. The texts and templates are neutral test values, never a business's.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
@ExtendWith(OutputCaptureExtension.class)
class StepSendTests {

    private static final String TEXT = "Test thank-you text";

    private final ProcessEngineEventHandler engine;
    private final ExecuteActionHandler executeAction;
    private final ProcessWhatsAppWebhookHandler inboundJob;
    private final WhatsAppWebhookIntake intake;
    private final ClientMessages clients;
    private final MessageTemplateNames templateNames;
    private final Workflows workflows;
    private final FakeWhatsAppSender whatsApp;
    private final CredentialStore credentials;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    StepSendTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired ProcessWhatsAppWebhookHandler inboundJob,
            @Autowired WhatsAppWebhookIntake intake,
            @Autowired ClientMessages clients,
            @Autowired MessageTemplateNames templateNames,
            @Autowired Workflows workflows,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired CredentialStore credentials,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.executeAction = executeAction;
        this.inboundJob = inboundJob;
        this.intake = intake;
        this.clients = clients;
        this.templateNames = templateNames;
        this.workflows = workflows;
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

    // Text or template, by the window when the message is queued

    @Test
    void insideTheWindowTheTextGoesOutForTheLeadAndTheStepFinishes() {
        Shop shop = shop(both(), true);

        UUID send = enterCompleted(shop);

        assertThat(sendRow(send))
                .as("one of the step's actions: its key, lead, stage entry, step and recipient")
                .isEqualTo("whatsapp.send|step:" + entry(shop) + ":0:send_thank_you|" + shop.lead() + "|0"
                        + "|send_thank_you|pending|contact");
        UUID message = messageOf(send);
        assertThat(messageRow(message)).isEqualTo("text|" + TEXT + "|" + shop.lead() + "|queued");

        process(shop, succeed(shop, send));

        assertThat(whatsApp.sent(message))
                .singleElement()
                .satisfies(sent -> assertThat(sent.body()).isEqualTo(new WhatsAppSender.Text(TEXT)));
        assertThat(runs(shop)).containsExactly("0|close|finished|");
    }

    @Test
    void outsideTheWindowTheTemplateGoesOutWithItsValues() {
        Shop shop = shop(both(), false);

        UUID send = enterCompleted(shop);
        UUID message = messageOf(send);

        assertThat(messageRow(message))
                .as("the template's text as it is sent, for the inbox")
                .isEqualTo("template|Thank you Test value|" + shop.lead() + "|queued");
        process(shop, succeed(shop, send));
        assertThat(whatsApp.sent(message))
                .singleElement()
                .satisfies(sent -> assertThat(sent.body())
                        .isInstanceOfSatisfying(WhatsAppSender.Template.class, template -> {
                            assertThat(template.name()).isEqualTo(shop.template());
                            assertThat(template.language()).isEqualTo("en");
                        }));
        assertThat(runs(shop)).containsExactly("0|close|finished|");
    }

    @Test
    void aMessageWithOnlyATemplateSendsItInsideTheWindowToo() {
        Shop shop = shop(templateOnly(), true);

        UUID send = enterCompleted(shop);

        assertThat(messageRow(messageOf(send))).startsWith("template|");
    }

    @Test
    void W33_aTextAloneOutsideTheWindowFailsVisiblyAndStopsTheStep() {
        Shop shop = shop(textOnly(), false);

        UUID send = enterCompleted(shop);
        UUID message = messageOf(send);
        assertThat(messageRow(message)).as("no template to choose").startsWith("text|");

        UUID failed = fail(shop, send);
        process(shop, failed);

        assertThat(action(send)).isEqualTo("failed|permanent|window_closed_no_template");
        assertThat(messageRow(message)).endsWith("|failed");
        assertThat(whatsApp.sent(message)).isEmpty();
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");
        assertThat(sends(shop)).as("nothing replaces it").containsExactly(send);
    }

    // W33

    @Test
    void W33_aTextTheWindowRefusedIsFollowedOnceByTheStepsTemplate(CapturedOutput output) {
        Shop shop = shop(both(), true);
        UUID text = enterCompleted(shop);
        assertThat(messageRow(messageOf(text)))
                .as("chosen while the window was open")
                .startsWith("text|");
        inboundAt(shop, "now() - interval '25 hours'");

        UUID failed = fail(shop, text);
        process(shop, failed);

        List<UUID> sends = sends(shop);
        assertThat(sends).hasSize(2);
        UUID template = sends.get(1);
        assertThat(sendRow(template))
                .as("the same lead and step, its own key")
                .isEqualTo("whatsapp.send|step:" + entry(shop) + ":0:send_thank_you:template|" + shop.lead()
                        + "|0|send_thank_you|pending|contact");
        assertThat(replaces(template)).isEqualTo(text);
        assertThat(messageRow(messageOf(template)))
                .isEqualTo("template|Thank you Test value|" + shop.lead() + "|queued");
        assertThat(runs(shop)).as("waiting for the template instead").containsExactly("0|close|started|");
        assertThat(action(text)).as("the text stays failed, with its alert").startsWith("failed|");
        assertThat(output).contains("step.template_retry lead_id=" + shop.lead());

        process(shop, event(shop, "message.received"));
        assertThat(sends(shop)).as("P1: once, however often the engine looks").hasSize(2);

        process(shop, succeed(shop, template));
        assertThat(runs(shop)).containsExactly("0|close|finished|");
        assertThat(whatsApp.sent(messageOf(template))).hasSize(1);
        assertThat(whatsApp.sent(messageOf(text))).isEmpty();
    }

    @Test
    void W33_aTemplateTheBusinessNoLongerHasStopsTheStep() {
        Shop shop = shop(both(), true);
        UUID text = enterCompleted(shop);
        inboundAt(shop, "now() - interval '25 hours'");
        admin.sql("update northstar.message_templates set status = 'deleted' where tenant_id = :t")
                .param("t", shop.tenant())
                .update();

        process(shop, fail(shop, text));

        assertThat(sends(shop)).containsExactly(text);
        assertThat(runs(shop)).containsExactly("0|close|stopped|message_template_unknown");
    }

    // W34

    @Test
    void W34_aTemplateNotApprovedWhenTheSendRunsFailsItVisiblyAndStopsTheStep(CapturedOutput output) {
        Shop shop = shop(templateOnly(), false);
        admin.sql("update northstar.message_templates set status = 'submitted' where tenant_id = :t")
                .param("t", shop.tenant())
                .update();

        UUID send = enterCompleted(shop);
        process(shop, fail(shop, send));

        assertThat(action(send)).isEqualTo("failed|permanent|template_not_approved");
        assertThat(runs(shop)).containsExactly("0|close|stopped|action_failed");
        assertThat(lineOf(output, "step.stopped lead_id=" + shop.lead()))
                .as("a step stopped by its failed action: that action's alert, not the step's (step 3.8a)")
                .contains("INFO")
                .doesNotContain("ERROR");
    }

    // Nothing queued

    @Test
    void nothingIsQueuedForALeadWithNoConversationAnUnknownTemplateOrValuesThatDoNotFit(CapturedOutput output) {
        Shop noConversation = shop(textOnly(), true);
        UUID manual = data.contact(noConversation.tenant());
        UUID lead = lead(noConversation.tenant(), noConversation.version(), manual, null);
        process(noConversation, event(noConversation, lead, "message.received"));
        assertThat(runsOf(lead))
                .as("a lead entered by hand before the client writes")
                .containsExactly("0|close|stopped|no_conversation");

        Shop unknown = shop(templateOnly().replace("\"en\"", "\"hi\""), false);
        enterCompletedQueuingNothing(unknown);
        assertThat(runs(unknown)).containsExactly("0|close|stopped|message_template_unknown");

        Shop mismatch = shop(templateOnly().replace("[\"Test value\"]", "[\"One\", \"Two\"]"), false);
        enterCompletedQueuingNothing(mismatch);
        assertThat(runs(mismatch)).containsExactly("0|close|stopped|template_values_mismatch");

        Shop tooLarge = shop(templateOnly().replace("[\"Test value\"]", "[\"" + "x".repeat(8200) + "\"]"), false);
        enterCompletedQueuingNothing(tooLarge);
        assertThat(runs(tooLarge)).containsExactly("0|close|stopped|template_values_too_large");

        assertThat(lineOf(output, "step.stopped lead_id=" + lead))
                .as("the alert of a step stopped without a failed action (step 3.8a)")
                .contains("ERROR")
                .contains("reason=no_conversation");
        assertThat(output)
                .contains("step.send_refused lead_id=" + unknown.lead())
                .doesNotContain(TEXT)
                .doesNotContain("x".repeat(100));
    }

    /** The one log line that contains this text. */
    private static String lineOf(CapturedOutput output, String text) {
        List<String> lines =
                output.getAll().lines().filter(line -> line.contains(text)).toList();
        assertThat(lines).as(text).hasSize(1);
        return lines.getFirst();
    }

    @Test
    void aPausedConversationTakesNothingFromThePort() {
        Shop shop = shop(both(), true);
        admin.sql("update northstar.conversations set automation_paused = true where id = :id")
                .param("id", shop.conversation())
                .update();

        ClientMessages.Result result = asSystem(
                shop, () -> clients.queue(send(shop, "port:paused"), message(), ClientMessages.Choice.BY_WINDOW));

        assertThat(result).isEqualTo(new ClientMessages.Refused(ClientMessages.AUTOMATION_PAUSED));
        assertThat(count(
                        "select count(*) from northstar.messages where conversation_id = :id and direction = 'out'",
                        shop.conversation()))
                .isZero();
    }

    // The close step (step 3.5c)

    @Test
    void aCloseStepWithNoMessageSendsNothingAndFinishesAtOnce() {
        Shop shop = shop(null, true);

        enterCompletedQueuingNothing(shop);

        assertThat(runs(shop))
                .as("the thank-you is the business's own words: with none, nothing is written for it")
                .containsExactly("0|close|finished|");
        assertThat(count("select count(*) from northstar.actions where lead_id = :id", shop.lead()))
                .isZero();
    }

    @Test
    void theCloseStepsPurchaseEventWaitsForStep73AndOnlyItsThankYouGoesOut() {
        Shop shop = shop(both(), true, false, true);

        UUID send = enterCompleted(shop);

        assertThat(admin.sql("select step_action from northstar.actions where lead_id = :lead")
                        .param("lead", shop.lead())
                        .query(String.class)
                        .list())
                .containsExactly("send_thank_you");
        process(shop, succeed(shop, send));
        assertThat(runs(shop)).containsExactly("0|close|finished|");
        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
    }

    // Approval, P1

    @Test
    void theThankYouNeverWaitsForReviewWhateverTheConfigsApprovalSays() {
        // The config sets approval_mode and the stage's approval; the business is in approval mode (step 3.7a).
        Shop shop = shop(both(), true, true);

        UUID send = enterCompleted(shop);

        assertThat(admin.sql("select status || '|' || mode || '|' || coalesce(approval, 'none') from northstar.actions"
                                + " where id = :id")
                        .param("id", send)
                        .query(String.class)
                        .single())
                .as("send_thank_you never waits (section 9), and records the business's mode")
                .isEqualTo("pending|approval|none");
        assertThat(messageRow(messageOf(send))).endsWith("|queued");
    }

    @Test
    void P1_theSameSendQueuedTwiceStoresOneMessageAndOneAction() {
        Shop shop = shop(both(), true);

        ClientMessages.Queued first = (ClientMessages.Queued) asSystem(
                shop, () -> clients.queue(send(shop, "port:twice"), message(), ClientMessages.Choice.BY_WINDOW));
        inboundAt(shop, "now() - interval '25 hours'");
        ClientMessages.Queued second = (ClientMessages.Queued) asSystem(
                shop, () -> clients.queue(send(shop, "port:twice"), message(), ClientMessages.Choice.BY_WINDOW));

        assertThat(first.created()).isTrue();
        assertThat(second.created()).isFalse();
        assertThat(second.action().id()).isEqualTo(first.action().id());
        assertThat(count(
                        "select count(*) from northstar.messages where conversation_id = :id and direction = 'out'",
                        shop.conversation()))
                .as("the message stored first stays what it was")
                .isOne();
        assertThat(messageRow(messageOf(first.action().id()))).startsWith("text|");
    }

    // Delivery statuses

    @Test
    void aDeliveryStatusIsRecordedOnTheSendsLeadAndTheEngineProcessesIt() {
        Shop shop = shop(both(), true);
        UUID send = enterCompleted(shop);
        process(shop, succeed(shop, send));
        String wamid = admin.sql("select provider_message_id from northstar.messages where id = :id")
                .param("id", messageOf(send))
                .query(String.class)
                .single();

        intake.receive(WhatsAppPayloads.delivery()
                .status(shop.number(), wamid, "delivered")
                .json()
                .getBytes(StandardCharsets.UTF_8));
        UUID row = admin.sql("select id from northstar.webhook_events where provider_event_id = :k")
                .param("k", "status:" + wamid + ":delivered")
                .query(UUID.class)
                .single();
        inboundJob.run(new ProcessWhatsAppWebhook(shop.tenant(), row));

        UUID status = eventByKey("message.status:" + wamid + ":delivered");
        assertThat(admin.sql("select lead_id from northstar.events where id = :id")
                        .param("id", status)
                        .query(UUID.class)
                        .single())
                .isEqualTo(shop.lead());
        process(shop, status);
        assertThat(outcome(status)).as("no exit waits for it").isEqualTo("no_exit");
    }

    // Publishing

    @Test
    void publishingRefusesATemplateTheBusinessDoesNotHaveAndDraftsWarnOfIt() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        String theirs = template(data.tenant(), "approved");
        String ours = template(tenant, "approved");
        String deleted = template(tenant, "deleted");
        TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);
        UUID workflow = asAdmin(asOwner, () -> workflows.create("Test workflow", "shoot_production"))
                .id();

        Workflows.DraftSaved saved =
                asAdmin(asOwner, () -> workflows.saveDraft(workflow, config(templateMessage(theirs), false)));
        String at = "$.stages[1].steps[0].params.message.template";
        assertThat(saved.warnings())
                .extracting(problem -> problem.path() + " " + problem.code())
                .as("P9: another business's template of that name is not this one's")
                .containsExactly(at + " message_template_unknown");
        assertThatThrownBy(() -> asAdmin(asOwner, () -> workflows.publish(workflow, saved.draftHash())))
                .isInstanceOf(WorkflowConfigInvalidException.class);

        assertThat(asAdmin(asOwner, () -> workflows.validate(workflow, config(templateMessage(deleted), false))))
                .extracting(ConfigProblem::code)
                .as("one Meta deleted")
                .containsExactly("message_template_unknown");

        Workflows.DraftSaved good =
                asAdmin(asOwner, () -> workflows.saveDraft(workflow, config(templateMessage(ours), false)));
        assertThat(good.warnings()).isEmpty();
        assertThat(asAdmin(asOwner, () -> workflows.publish(workflow, good.draftHash()))
                        .version())
                .isOne();
        assertThat(asSystem(tenant, templateNames::available))
                .contains(new MessageTemplateNames.Name(ours, "en"))
                .doesNotContain(
                        new MessageTemplateNames.Name(theirs, "en"), new MessageTemplateNames.Name(deleted, "en"));
    }

    // The AI's sends (step 4.4b)

    @Test
    void P1_aReplyFromTheAiIsQueuedOnceAsTheAisAndNeverWaitsForReview() {
        Shop shop = shop(textOnly(), true, true);
        ClientMessages.Send reply = ClientMessages.Send.fromAi(
                shop.lead(), shop.conversation(), entry(shop), "ai:" + UUID.randomUUID(), ActionMode.APPROVAL);

        ClientMessages.Queued first = (ClientMessages.Queued)
                asSystem(shop, () -> clients.queue(reply, message(), ClientMessages.Choice.BY_WINDOW));
        ClientMessages.Queued again = (ClientMessages.Queued)
                asSystem(shop, () -> clients.queue(reply, message(), ClientMessages.Choice.BY_WINDOW));

        assertThat(first.created()).isTrue();
        assertThat(again.created()).isFalse();
        assertThat(again.action().id()).isEqualTo(first.action().id());
        assertThat(sends(shop)).containsExactly(first.action().id());
        assertThat(first.action().status())
                .as("in approval mode too (section 9)")
                .isEqualTo("pending");
        assertThat(first.action().approval()).isNull();
        UUID message = messageOf(first.action().id());
        assertThat(messageRow(message)).isEqualTo("text|" + TEXT + "|" + shop.lead() + "|queued");
        assertThat(sender(message)).isEqualTo("ai");

        executeAction.run(new ExecuteAction(shop.tenant(), first.action().id()));
        executeAction.run(new ExecuteAction(shop.tenant(), first.action().id()));
        assertThat(whatsApp.sent(message))
                .singleElement()
                .satisfies(sent -> assertThat(sent.body()).isEqualTo(new WhatsAppSender.Text(TEXT)));

        UUID system = ((ClientMessages.Queued) asSystem(
                        shop,
                        () -> clients.queue(send(shop, "port:system"), message(), ClientMessages.Choice.BY_WINDOW)))
                .action()
                .id();
        assertThat(sender(messageOf(system))).as("every other send, unchanged").isEqualTo("system");
    }

    @Test
    void W32_aReplyFromTheAiToAnOptedOutClientIsNeverSent() {
        Shop shop = shop(textOnly(), true);
        admin.sql("""
                        update northstar.contacts set consent_state = 'opted_out', opt_out_at = now(),
                          last_opt_out_at = now() where id = :id""").param("id", shop.contact()).update();

        ClientMessages.Queued queued = (ClientMessages.Queued)
                asSystem(shop, () -> clients.queue(aiSend(shop), message(), ClientMessages.Choice.BY_WINDOW));

        assertThat(queued.action().status()).isEqualTo("cancelled");
        assertThat(queued.action().cancelReason()).isEqualTo("contact_opted_out");
        executeAction.run(new ExecuteAction(shop.tenant(), queued.action().id()));
        assertThat(whatsApp.sent(messageOf(queued.action().id()))).isEmpty();
    }

    @Test
    void aReplyFromTheAiIsRefusedWhileTheConversationIsPausedAndNeverTakesAnApproval() {
        Shop shop = shop(textOnly(), true);
        admin.sql("update northstar.conversations set needs_human = true, automation_paused = true where id = :id")
                .param("id", shop.conversation())
                .update();
        assertThat(asSystem(shop, () -> clients.queue(aiSend(shop), message(), ClientMessages.Choice.BY_WINDOW)))
                .isEqualTo(new ClientMessages.Refused(ClientMessages.AUTOMATION_PAUSED));
        assertThat(sends(shop)).isEmpty();

        for (ActionApproval approval : List.of(ActionApproval.STAFF, ActionApproval.ADMIN)) {
            assertThatThrownBy(() -> new ClientMessages.Send(
                            shop.lead(),
                            shop.conversation(),
                            null,
                            null,
                            "ai:approval",
                            ActionMode.APPROVAL,
                            approval,
                            null,
                            ClientMessages.Sender.AI))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new WhatsAppMessages.ForLead(
                            shop.lead(),
                            "ai:approval",
                            ActionMode.APPROVAL,
                            approval,
                            null,
                            null,
                            null,
                            OutboundMessages.Sender.AI))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> asSystem(shop, () -> clients.retry(aiSend(shop), null, message())))
                .as("a member's Retry sends a step's own message")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // P9, P10

    @Test
    void P9_aTemplateIsLookedUpInTheLeadsOwnTenantOnly() {
        Shop shop = shop(templateOnly(), false);
        Shop other = shop(templateOnly(), false);
        String theirs = other.template();
        admin.sql("update northstar.message_templates set status = 'deleted' where tenant_id = :t")
                .param("t", shop.tenant())
                .update();

        ClientMessages.Result result = asSystem(
                shop,
                () -> clients.queue(
                        send(shop, "port:theirs"),
                        new ClientMessages.Message(
                                null, new ClientMessages.Template(theirs, "en", List.of("Test value"), null)),
                        ClientMessages.Choice.BY_WINDOW));

        assertThat(result).isEqualTo(new ClientMessages.Refused(ClientMessages.MESSAGE_TEMPLATE_UNKNOWN));
    }

    @Test
    void P10_thePortsNeedATenantContext() {
        Shop shop = shop(both(), true);

        assertThatThrownBy(() -> transactions.execute(
                        status -> clients.queue(send(shop, "port:none"), message(), ClientMessages.Choice.BY_WINDOW)))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> transactions.execute(status -> templateNames.available()))
                .isInstanceOf(MissingTenantContextException.class);
    }

    // Fixtures

    /** A business with WhatsApp connected, its template, a published workflow and a lead in new with a conversation. */
    private record Shop(
            UUID tenant, String number, UUID contact, UUID conversation, String template, UUID version, UUID lead) {}

    private Shop shop(String message, boolean windowOpen) {
        return shop(message, windowOpen, false);
    }

    private Shop shop(String message, boolean windowOpen, boolean approval) {
        return shop(message, windowOpen, approval, false);
    }

    private Shop shop(String message, boolean windowOpen, boolean approval, boolean purchaseEvent) {
        UUID tenant = data.tenant();
        connect(tenant);
        String template = template(tenant, "approved");
        String config = config(message == null ? null : message.replace("TEMPLATE", template), approval, purchaseEvent);
        UUID version = data.workflow(tenant, config).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        String number = admin.sql("select whatsapp_phone_number_id from northstar.conversations where id = :id")
                .param("id", conversation)
                .query(String.class)
                .single();
        Shop shop = new Shop(
                tenant, number, contact, conversation, template, version, lead(tenant, version, contact, conversation));
        inboundAt(shop, windowOpen ? "now() - interval '1 hour'" : "now() - interval '25 hours'");
        return shop;
    }

    private static String config(String message, boolean approval) {
        return config(message, approval, false);
    }

    /**
     * New moves to Completed on a message; Completed's one step is close, with this message (null: none) and its
     * Purchase event on or off.
     */
    private static String config(String message, boolean approval, boolean purchaseEvent) {
        String params = message == null
                ? ""
                : ", \"params\": {\"message\": " + message + (purchaseEvent ? ", \"send_purchase_event\": true" : "")
                        + "}";
        return "{\"schema_version\": 2, \"template\": \"shoot_production\""
                + (approval ? ", \"approval_mode\": true" : "")
                + ", \"stages\": ["
                + "{\"key\": \"new\", \"name\": \"New\", \"exits\": [{\"to\": \"completed\", \"on\": \"message.received\"}]},"
                + "{\"key\": \"completed\"" + (approval ? ", \"approval\": true" : "")
                + ", \"steps\": [{\"type\": \"close\"" + params + "}]},"
                + "{\"key\": \"needs_human\"}]}";
    }

    private static String both() {
        return "{\"text\": \"" + TEXT + "\", \"template\": {\"name\": \"TEMPLATE\", \"language\": \"en\","
                + " \"values\": [\"Test value\"]}}";
    }

    private static String textOnly() {
        return "{\"text\": \"" + TEXT + "\"}";
    }

    private static String templateOnly() {
        return "{\"template\": {\"name\": \"TEMPLATE\", \"language\": \"en\", \"values\": [\"Test value\"]}}";
    }

    private static String templateMessage(String name) {
        return templateOnly().replace("TEMPLATE", name);
    }

    private static ClientMessages.Message message() {
        return new ClientMessages.Message(TEXT, null);
    }

    private static ClientMessages.Send send(Shop shop, String key) {
        return new ClientMessages.Send(
                shop.lead(), shop.conversation(), null, null, key, ActionMode.AUTOMATIC, ActionApproval.NONE);
    }

    private static ClientMessages.Send aiSend(Shop shop) {
        return ClientMessages.Send.fromAi(
                shop.lead(), shop.conversation(), null, "ai:" + UUID.randomUUID(), ActionMode.AUTOMATIC);
    }

    private String sender(UUID message) {
        return admin.sql("select sender_type from northstar.messages where id = :id")
                .param("id", message)
                .query(String.class)
                .single();
    }

    /** An approved (or other status) template "Thank you {{1}}" in English; returns its name. */
    private String template(UUID tenant, String status) {
        String name = "test_thanks_" + UUID.randomUUID().toString().replace("-", "");
        admin.sql("""
                        insert into northstar.message_templates
                          (tenant_id, name, language, category, body, variables, status)
                        values (:t, :name, 'en', 'UTILITY', 'Thank you {{1}}',
                                '{"format": "positional", "names": ["1"]}', :status)""")
                .param("t", tenant)
                .param("name", name)
                .param("status", status)
                .update();
        return name;
    }

    private UUID lead(UUID tenant, UUID version, UUID contact, UUID conversation) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid())
                        returning id""")
                .param("t", tenant)
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", version)
                .query(UUID.class)
                .single();
    }

    /** Stores a business token through the worker's store and connects WhatsApp with it. */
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

    private void inboundAt(Shop shop, String sqlTime) {
        admin.sql("update northstar.conversations set last_inbound_at = " + sqlTime + " where id = :id")
                .param("id", shop.conversation())
                .update();
    }

    /** The client writes: the lead moves to Completed and close queues its thank-you; returns the send. */
    private UUID enterCompleted(Shop shop) {
        process(shop, event(shop, "message.received"));
        assertThat(stage(shop.lead())).isEqualTo("completed");
        return sends(shop).getFirst();
    }

    private void enterCompletedQueuingNothing(Shop shop) {
        process(shop, event(shop, "message.received"));
        assertThat(stage(shop.lead())).isEqualTo("completed");
        assertThat(sends(shop)).isEmpty();
        assertThat(count(
                        "select count(*) from northstar.messages where conversation_id = :id and direction = 'out'",
                        shop.conversation()))
                .isZero();
    }

    private UUID event(Shop shop, String type) {
        return event(shop, shop.lead(), type);
    }

    private UUID event(Shop shop, UUID lead, String type) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .query(UUID.class)
                .single();
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    /** Runs the send, which the fake Cloud API accepts, and returns its action.succeeded event. */
    private UUID succeed(Shop shop, UUID action) {
        executeAction.run(new ExecuteAction(shop.tenant(), action));
        return eventByKey("action.succeeded:" + action);
    }

    /** Runs the send, which fails for good when it runs, and returns its action.failed event. */
    private UUID fail(Shop shop, UUID action) {
        executeAction.run(new ExecuteAction(shop.tenant(), action));
        return eventByKey("action.failed:" + action);
    }

    private <T> T asSystem(Shop shop, Supplier<T> work) {
        return asSystem(shop.tenant(), work);
    }

    private <T> T asSystem(UUID tenant, Supplier<T> work) {
        return SystemScope.call(tenant, () -> transactions.execute(status -> work.get()));
    }

    private <T> T asAdmin(TenantContext context, Supplier<T> work) {
        return TenantScope.call(context, () -> transactions.execute(status -> work.get()));
    }

    private UUID entry(Shop shop) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", shop.lead())
                .query(UUID.class)
                .single();
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    /** The lead's sends, oldest first. */
    private List<UUID> sends(Shop shop) {
        return admin.sql("""
                        select id from northstar.actions where lead_id = :lead and type = 'whatsapp.send'
                        order by created_at, id""").param("lead", shop.lead()).query(UUID.class).list();
    }

    /** type|key|lead|step index|step action|status|contact or none */
    private String sendRow(UUID action) {
        return admin.sql("""
                        select type || '|' || idempotency_key || '|' || lead_id || '|' || step_index || '|'
                               || step_action || '|' || status || '|'
                               || case when recipient_contact_id is null then 'none' else 'contact' end
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** status|last error class|last error code */
    private String action(UUID action) {
        return admin.sql("""
                        select status || '|' || coalesce(last_error_class, '') || '|' || coalesce(last_error_code, '')
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    private UUID replaces(UUID action) {
        return admin.sql("select replaces_action_id from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
                .single();
    }

    private UUID messageOf(UUID action) {
        return admin.sql("select cast(payload ->> 'messageId' as uuid) from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
                .single();
    }

    /** type|body|lead|status */
    private String messageRow(UUID message) {
        return admin.sql("""
                        select type || '|' || coalesce(body, '') || '|' || coalesce(cast(lead_id as text), '') || '|'
                               || status
                        from northstar.messages where id = :id""").param("id", message).query(String.class).single();
    }

    private List<String> runs(Shop shop) {
        return runsOf(shop.lead());
    }

    /** index|type|status|reason of the lead's step runs. */
    private List<String> runsOf(UUID lead) {
        return admin.sql("""
                        select step_index || '|' || step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where lead_id = :lead order by created_at, step_index""").param("lead", lead).query(String.class).list();
    }

    private UUID eventByKey(String key) {
        return admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private String outcome(UUID event) {
        return admin.sql("select coalesce(outcome, '') from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private int count(String sql, UUID id) {
        return admin.sql(sql).param("id", id).query(Integer.class).single();
    }
}
