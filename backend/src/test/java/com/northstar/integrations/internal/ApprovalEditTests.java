package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.AppUserDatabase;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.ApiException;
import com.northstar.contacts.TemplateParameters;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.ActionView;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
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
 * Edit (step 3.7c, workflow-spec.md section 9; integration-specs.md section 2, An edited send) from the waiting send to
 * Meta, against Postgres with RLS on, the worker's real credential store and the fake Cloud API: a text's new text and a
 * template's new values, each a staff message that replaces the draft in its step, which then waits for it and finishes
 * when it is sent; every refusal changing nothing (the window, the kind, template values, an action that sends nothing);
 * a paused conversation; W32 (an opted-out contact gets an edited text only under 2.9b's reply exception, and the
 * database still refuses anything else); P11 (a staff member's other conversation) and P10.
 *
 * <p>No step of today's config sends a message that waits for review (the thank-you and the review request never wait,
 * step 3.7a), so each test queues the draft through the engine's own port, {@link ClientMessages#queue}, as a step's
 * send that staff approve, inside a step run already started. The texts are neutral test values.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
class ApprovalEditTests {

    private static final String TEXT = "Test draft text";
    private static final String NEW_TEXT = "Test edited text";

    // Work's one step is close, whose message has a text and a template; Needs Human as every config has.
    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work",
                "steps": [{"type": "close", "params": {"message": {"text": "Test thank-you text"}}}]},
               {"key": "needs_human"}
             ]}""";

    private final Approvals approvals;
    private final ClientMessages clients;
    private final ExecuteActionHandler executeAction;
    private final ProcessEngineEventHandler engine;
    private final FakeWhatsAppSender whatsApp;
    private final CredentialStore credentials;
    private final AppUserDatabase app;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    ApprovalEditTests(
            @Autowired Approvals approvals,
            @Autowired ClientMessages clients,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired CredentialStore credentials,
            @Autowired AppUserDatabase app,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.approvals = approvals;
        this.clients = clients;
        this.executeAction = executeAction;
        this.engine = engine;
        this.whatsApp = whatsApp;
        this.credentials = credentials;
        this.app = app;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    // Text and values

    @Test
    void aTextEditIsAStaffMessageThatReplacesTheDraftAndTheStepWaitsForIt() {
        Shop shop = shop(true);
        UUID draft = waitingText(shop);
        UUID draftMessage = messageOf(draft);

        Approvals.Decided decided = asStaff(shop, () -> approvals.edit(draft, new ClientMessages.Edit.Text(NEW_TEXT)));

        assertThat(decided.action().status()).isEqualTo("cancelled");
        assertThat(decided.action().cancelReason()).isEqualTo("review_edited");
        assertThat(decided.action().reviewDecision()).isEqualTo("edited");
        assertThat(decided.action().approverMembershipId()).isEqualTo(shop.staff());
        ActionView replacement = decided.replacement();
        assertThat(actionRow(replacement.id()))
                .as("pending at once, no review, the draft's mode, key, lead, entry and step, naming the draft")
                .isEqualTo("whatsapp.send|pending|none|approval|step:" + shop.entry() + ":0:send_thank_you:edited|"
                        + shop.lead() + "|" + shop.entry() + "|0|send_thank_you|" + draft);
        assertThat(messageRow(draftMessage)).isEqualTo("text|" + TEXT + "|system|none|failed|review_edited");
        UUID message = messageOf(replacement.id());
        assertThat(messageRow(message))
                .as("a staff message from the editor, for the lead, in the draft's conversation")
                .isEqualTo("text|" + NEW_TEXT + "|staff|" + shop.staff() + "|queued|");
        assertThat(messageLeadAndConversation(message)).isEqualTo(shop.lead() + "|" + shop.conversation());
        assertThat(audit(shop, draft)).containsExactly("action.edited|needs_review|cancelled|" + shop.staffUser());
        assertThat(timeline(shop))
                .containsExactly(
                        "approval|edited|" + shop.staff() + "|" + draft + "|send_thank_you|" + replacement.id());
        assertThat(reminders(draft))
                .as("an edit is a decision: the draft's reminders end with it (step 3.7d)")
                .isEqualTo("1|cancelled|action_decided,2|cancelled|action_decided");
        assertThat(reminders(replacement.id()))
                .as("the replacement waits for nobody")
                .isEmpty();

        process(shop, event(shop, "message.received"));
        assertThat(runs(shop))
                .as("the cancelled draft no longer counts: the step waits for its replacement")
                .containsExactly("0|close|started|");

        executeAction.run(new ExecuteAction(shop.tenant(), replacement.id()));
        assertThat(whatsApp.sent(message))
                .singleElement()
                .satisfies(sent -> assertThat(sent.body()).isEqualTo(new WhatsAppSender.Text(NEW_TEXT)));
        assertThat(whatsApp.sent(draftMessage)).isEmpty();
        process(shop, eventByKey("action.succeeded:" + replacement.id()));
        assertThat(runs(shop)).containsExactly("0|close|finished|");
    }

    @Test
    void aTemplateEditKeepsItsTemplateAndLanguageAndSendsTheNewValues() {
        Shop shop = shop(false);
        UUID draft = waitingTemplate(shop);

        ActionView replacement = asStaff(
                        shop, () -> approvals.edit(draft, new ClientMessages.Edit.Values(List.of("New value"))))
                .replacement();

        UUID message = messageOf(replacement.id());
        assertThat(messageRow(message)).isEqualTo("template|Thank you New value|staff|" + shop.staff() + "|queued|");
        assertThat(admin.sql(
                                "select template_id || '|' || template_params::text from northstar.messages where id = :id")
                        .param("id", message)
                        .query(String.class)
                        .single())
                .isEqualTo(shop.templateId() + "|[\"New value\"]");
        assertThat(asStaff(shop, () -> approvals.find(draft))
                        .orElseThrow()
                        .replacement()
                        .id())
                .as("found again with its replacement, as a repeated request answers")
                .isEqualTo(replacement.id());

        executeAction.run(new ExecuteAction(shop.tenant(), replacement.id()));
        assertThat(whatsApp.sent(message))
                .singleElement()
                .satisfies(sent -> assertThat(sent.body())
                        .isEqualTo(new WhatsAppSender.Template(
                                shop.template(), "en", new TemplateParameters.Positional(List.of("New value")))));
    }

    @Test
    void theListShowsATemplateDraftsValuesToEdit() {
        Shop shop = shop(false);
        UUID draft = waitingTemplate(shop);

        Approvals.Waiting waiting = asStaff(shop, () -> approvals.waiting(null, 10)).items().stream()
                .filter(item -> item.actionId().equals(draft))
                .findFirst()
                .orElseThrow();

        assertThat(waiting.draft().text()).isEqualTo("Thank you Test value");
        assertThat(waiting.draft().values()).containsExactly("Test value");
        assertThat(waiting.draft().namedValues()).isNull();
    }

    @Test
    void aPausedConversationDoesNotRefuseAMembersEdit() {
        Shop shop = shop(true);
        UUID draft = waitingText(shop);
        admin.sql("update northstar.conversations set automation_paused = true where id = :id")
                .param("id", shop.conversation())
                .update();

        ActionView replacement = asStaff(shop, () -> approvals.edit(draft, new ClientMessages.Edit.Text(NEW_TEXT)))
                .replacement();

        assertThat(replacement.status()).isEqualTo("pending");
    }

    // Refusals, each changing nothing

    @Test
    void aTextOutsideTheWindowIsRefusedAsAStaffReplyIs() {
        Shop shop = shop(false);
        UUID draft = waitingText(shop);

        assertRefused(shop, draft, new ClientMessages.Edit.Text(NEW_TEXT), "window_closed");

        assertThat(reminders(draft)).as("a refused edit leaves them running").isEqualTo("1|scheduled|,2|scheduled|");
    }

    @Test
    void anEditOfTheOtherKindOrWithValuesThatDoNotFitIsRefused() {
        Shop shop = shop(false);
        UUID template = waitingTemplate(shop);

        assertRefused(shop, template, new ClientMessages.Edit.Text(NEW_TEXT), "edit_shape_invalid");
        assertRefused(
                shop, template, new ClientMessages.Edit.Values(List.of("One", "Two")), "template_values_mismatch");
        assertRefused(
                shop,
                template,
                new ClientMessages.Edit.NamedValues(Map.of("first_name", "Test")),
                "template_values_mismatch");

        Shop open = shop(true);
        UUID text = waitingText(open);
        assertRefused(open, text, new ClientMessages.Edit.Values(List.of("Test")), "edit_shape_invalid");
    }

    @Test
    void anActionThatSendsNoMessageIsNotEditable() {
        Shop shop = shop(true);
        UUID action = UUID.randomUUID();
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, lead_id, type, status, idempotency_key, mode, approval, stage_entry_id,
                           step_index, step_action)
                        values (:id, :t, :lead, 'test.fake', 'needs_review', :key, 'approval', 'staff', :entry, 0,
                                'send_thank_you')""")
                .param("id", action)
                .param("t", shop.tenant())
                .param("lead", shop.lead())
                .param("key", "test:" + action)
                .param("entry", shop.entry())
                .update();

        assertRefused(shop, action, new ClientMessages.Edit.Text(NEW_TEXT), "action_not_editable");
    }

    // W32: an opted-out contact

    @Test
    void W32_anEditedTextReachesAnOptedOutContactWhoWroteAgainAndIsAudited() {
        Shop shop = shop(true);
        UUID draft = waitingText(shop);
        optedOutThenWroteAgain(shop, true);

        ActionView replacement = asStaff(shop, () -> approvals.edit(draft, new ClientMessages.Edit.Text(NEW_TEXT)))
                .replacement();

        UUID message = messageOf(replacement.id());
        assertThat(replacement.status()).isEqualTo("pending");
        assertThat(admin.sql("""
                        select actor_user_id from northstar.audit_log
                        where tenant_id = :t and action = 'message.sent_after_opt_out' and target_id = :m""")
                        .param("t", shop.tenant())
                        .param("m", message)
                        .query(UUID.class)
                        .single())
                .isEqualTo(shop.staffUser());

        executeAction.run(new ExecuteAction(shop.tenant(), replacement.id()));
        assertThat(whatsApp.sent(message))
                .as("past the claim and the database's backstop (NSA01)")
                .hasSize(1);
        assertThat(consent(shop)).isEqualTo("opted_out");
    }

    @Test
    void W32_anOptedOutContactGetsNoEditedTemplateAndNoTextWithoutWritingAgain() {
        Shop closed = shop(false);
        UUID template = waitingTemplate(closed);
        optedOutThenWroteAgain(closed, true);
        assertRefused(closed, template, new ClientMessages.Edit.Values(List.of("New value")), "contact_opted_out");

        Shop open = shop(true);
        UUID text = waitingText(open);
        optedOutThenWroteAgain(open, false);
        assertRefused(open, text, new ClientMessages.Edit.Text(NEW_TEXT), "contact_opted_out");
    }

    @Test
    void W32_theDatabaseStillRefusesAnyOtherSendToTheOptedOutContact() {
        Shop shop = shop(false);
        waitingTemplate(shop);
        optedOutThenWroteAgain(shop, true);
        UUID staffTemplate = admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, lead_id, direction, sender_type, sender_membership_id, type,
                           body, template_id, status)
                        values (:t, :c, :lead, 'out', 'staff', :m, 'template', 'Thank you Test', :template, 'queued')
                        returning id""")
                .param("t", shop.tenant())
                .param("c", shop.conversation())
                .param("lead", shop.lead())
                .param("m", shop.staff())
                .param("template", shop.templateId())
                .query(UUID.class)
                .single();

        assertThatThrownBy(() -> app.as(
                        shop.tenant(),
                        shop.staffUser(),
                        "staff",
                        jdbc -> jdbc.sql("""
                                insert into northstar.actions
                                  (tenant_id, lead_id, type, status, idempotency_key, mode, payload, next_attempt_at,
                                   recipient_contact_id)
                                values (:t, :lead, 'whatsapp.send', 'pending', :key, 'approval',
                                        jsonb_build_object('messageId', cast(:message as text)), now(), :contact)""")
                                .param("t", shop.tenant())
                                .param("lead", shop.lead())
                                .param("key", "test:" + UUID.randomUUID())
                                .param("message", staffTemplate)
                                .param("contact", shop.contact())
                                .update()))
                .as("a staff template is not the reply exception")
                .rootCause()
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("NSA01"));
    }

    // Who may edit

    @Test
    void P11_aStaffMemberEditsOnlyInAConversationAssignedToThem() {
        Shop shop = shop(true);
        UUID draft = waitingText(shop);
        admin.sql("update northstar.conversations set assigned_membership_id = :m where id = :id")
                .param("m", shop.adminMembership())
                .param("id", shop.conversation())
                .update();

        assertRefused(shop, draft, new ClientMessages.Edit.Text(NEW_TEXT), "not_found");

        ActionView replacement = TenantScope.call(
                        new TenantContext(shop.tenant(), shop.adminUser(), Role.ADMIN),
                        () -> approvals.edit(draft, new ClientMessages.Edit.Text(NEW_TEXT)))
                .replacement();
        assertThat(messageRow(messageOf(replacement.id())))
                .as("an admin edits in any conversation, as its sender")
                .isEqualTo("text|" + NEW_TEXT + "|staff|" + shop.adminMembership() + "|queued|");
    }

    @Test
    void P10_anEditOutsideATenantScopeIsRefused() {
        assertThatThrownBy(() -> approvals.edit(UUID.randomUUID(), new ClientMessages.Edit.Text(NEW_TEXT)))
                .isInstanceOf(MissingTenantContextException.class);
    }

    // Helpers

    /**
     * A business with WhatsApp connected and its template, a lead in Work assigned to a staff member with a conversation
     * assigned to them too, its close step started, and the window open or closed.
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
            UUID templateId,
            UUID lead,
            UUID entry) {}

    private Shop shop(boolean windowOpen) {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        connect(tenant);
        String template = "test_thanks_" + UUID.randomUUID().toString().replace("-", "");
        UUID templateId = admin.sql("""
                        insert into northstar.message_templates
                          (tenant_id, name, language, category, body, variables, status)
                        values (:t, :name, 'en', 'UTILITY', 'Thank you {{1}}',
                                '{"format": "positional", "names": ["1"]}', 'approved')
                        returning id""")
                .param("t", tenant)
                .param("name", template)
                .query(UUID.class)
                .single();
        UUID version = data.workflow(tenant, CONFIG).versionId();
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
                .param("conversation", conversation)
                .param("version", version)
                .param("entry", entry)
                .param("staff", staff)
                .query(UUID.class)
                .single();
        admin.sql("""
                        insert into northstar.step_runs
                          (tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status)
                        values (:t, :lead, :entry, 'work', 0, 'close', 'started')""")
                .param("t", tenant)
                .param("lead", lead)
                .param("entry", entry)
                .update();
        String inbound = windowOpen ? "now() - interval '1 hour'" : "now() - interval '25 hours'";
        admin.sql("update northstar.conversations set last_inbound_at = " + inbound + ", last_contact_message_at = "
                        + inbound + " where id = :id")
                .param("id", conversation)
                .update();
        return new Shop(
                tenant,
                owner.userId(),
                owner.membershipId(),
                staffUser,
                staff,
                contact,
                conversation,
                template,
                templateId,
                lead,
                entry);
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

    /** The step's text send, queued as the engine queues one that staff approve; it waits for review. */
    private UUID waitingText(Shop shop) {
        return waiting(shop, new ClientMessages.Message(TEXT, null), ClientMessages.Choice.BY_WINDOW);
    }

    /** The step's template send "Thank you Test value", queued as the engine queues one that staff approve. */
    private UUID waitingTemplate(Shop shop) {
        return waiting(
                shop,
                new ClientMessages.Message(
                        null, new ClientMessages.Template(shop.template(), "en", List.of("Test value"), null)),
                ClientMessages.Choice.TEMPLATE);
    }

    private UUID waiting(Shop shop, ClientMessages.Message message, ClientMessages.Choice choice) {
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
                        message,
                        choice)));
        ActionView action = ((ClientMessages.Queued) result).action();
        assertThat(action.status()).isEqualTo("needs_review");
        return action.id();
    }

    /**
     * The contact opted out ten minutes ago, and (or not) wrote again five minutes ago. Set directly: a real opt-out
     * cancels the waiting draft (W32), and the edit's own rule must hold however it comes to meet one.
     */
    private void optedOutThenWroteAgain(Shop shop, boolean wroteAgain) {
        admin.sql("""
                        update northstar.contacts set consent_state = 'opted_out',
                          opt_out_at = now() - interval '10 minutes', last_opt_out_at = now() - interval '10 minutes'
                        where id = :id""").param("id", shop.contact()).update();
        String at = wroteAgain ? "now() - interval '5 minutes'" : "now() - interval '15 minutes'";
        admin.sql("update northstar.conversations set last_inbound_at = " + at + ", last_contact_message_at = " + at
                        + " where id = :id")
                .param("id", shop.conversation())
                .update();
    }

    private <T> T asStaff(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.staffUser(), Role.STAFF), work::get);
    }

    /** The edit is refused with this code, and nothing changed: the draft still waits, and nothing more was stored. */
    private void assertRefused(Shop shop, UUID draft, ClientMessages.Edit edit, String code) {
        long messages = outbound(shop);
        String before = actionState(draft);
        assertThatThrownBy(() -> asStaff(shop, () -> approvals.edit(draft, edit)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(code));
        assertThat(actionState(draft)).isEqualTo(before).startsWith("needs_review|");
        assertThat(outbound(shop)).isEqualTo(messages);
        assertThat(audit(shop, draft)).isEmpty();
        assertThat(admin.sql("select count(*) from northstar.actions where replaces_action_id = :id")
                        .param("id", draft)
                        .query(Long.class)
                        .single())
                .isZero();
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

    /** type|status|approval|mode|key|lead|entry|step index|step action|replaces */
    private String actionRow(UUID action) {
        return admin.sql("""
                        select type || '|' || status || '|' || coalesce(approval, 'none') || '|' || mode || '|'
                               || idempotency_key || '|' || lead_id || '|' || stage_entry_id || '|' || step_index
                               || '|' || step_action || '|' || replaces_action_id
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** status|cancel reason|decision */
    private String actionState(UUID action) {
        return admin.sql("""
                        select status || '|' || coalesce(cancel_reason, '') || '|' || coalesce(review_decision, '')
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    private UUID messageOf(UUID action) {
        return admin.sql("select cast(payload ->> 'messageId' as uuid) from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
                .single();
    }

    /** type|body|sender type|sender membership or none|status|error code */
    /** attempt|status|reason of the action's approval reminders, by attempt (empty: none). */
    private String reminders(UUID action) {
        return admin.sql("""
                        select coalesce(string_agg(attempt || '|' || status || '|' || coalesce(reason, ''), ','
                                                   order by attempt), '')
                        from northstar.timers where action_id = :id""").param("id", action).query(String.class).single();
    }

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

    private long outbound(Shop shop) {
        return admin.sql("select count(*) from northstar.messages where conversation_id = :id and direction = 'out'")
                .param("id", shop.conversation())
                .query(Long.class)
                .single();
    }

    /** action|from|to|actor of the action's audit entries. */
    private List<String> audit(Shop shop, UUID action) {
        return admin.sql("""
                        select action || '|' || (metadata ->> 'from') || '|' || (metadata ->> 'to') || '|'
                               || actor_user_id
                        from northstar.audit_log where tenant_id = :t and target_id = :id order by created_at""")
                .param("t", shop.tenant())
                .param("id", action)
                .query(String.class)
                .list();
    }

    /** type|summary|actor|ref|data's action|data's replacement of the lead's approval rows. */
    private List<String> timeline(Shop shop) {
        return admin.sql("""
                        select type || '|' || summary || '|' || actor_membership_id || '|' || ref_id || '|'
                               || (data ->> 'action') || '|' || coalesce(data ->> 'replacement', '')
                        from northstar.timeline_events where lead_id = :lead and type = 'approval'""").param("lead", shop.lead()).query(String.class).list();
    }

    /** index|type|status|reason of the lead's step runs. */
    private List<String> runs(Shop shop) {
        return admin.sql("""
                        select step_index || '|' || step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where lead_id = :lead order by step_index""").param("lead", shop.lead()).query(String.class).list();
    }

    private String consent(Shop shop) {
        return admin.sql("select consent_state from northstar.contacts where id = :id")
                .param("id", shop.contact())
                .query(String.class)
                .single();
    }
}
