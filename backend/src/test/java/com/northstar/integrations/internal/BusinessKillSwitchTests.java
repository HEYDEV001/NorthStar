package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.contacts.OutboundContent;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.ActionMode;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.ClientMessages;
import com.northstar.workflow.HeldAutomation;
import com.northstar.workflow.NewAction;
import com.northstar.workflow.OutboundCancellation;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import com.northstar.workflow.internal.SweepTenantActions;
import com.northstar.workflow.internal.TenantActionSweeper;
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
 * The business's automation switch and the sends it holds (step 3.8c, workflow-spec.md sections 10 and 13;
 * integration-specs.md section 2, A held send), from the engine to the fake Cloud API, against Postgres with RLS on and
 * the worker's credential store: while paused the engine still moves the lead and runs its step, and the step's send is
 * held at its claim with Meta never called; a member's own messages (a reply, an edited send) still go; an approved
 * send is held at its claim; an opt-out cancels a held send (W32); a resume releases each held send once, and each is
 * sent once (P1); the action sweep releases a send held just after a resume, never a paused business's; one business's
 * pause holds nothing of another's (P9); P10. Texts are neutral test values.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
class BusinessKillSwitchTests {

    private static final String THANKS = "Test thank-you text";

    // A message moves the lead to Work, whose one step sends its thank-you text.
    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work", "steps": [{"type": "close", "params": {"message": {"text": "%s"}}}]},
               {"key": "needs_human"}
             ]}""".formatted(THANKS);

    private final AutomationSwitch automation;
    private final HeldAutomation held;
    private final Approvals approvals;
    private final ClientMessages clients;
    private final WhatsAppMessages messages;
    private final OutboundCancellation cancellation;
    private final ExecuteActionHandler executeAction;
    private final ProcessEngineEventHandler engine;
    private final TenantActionSweeper actionSweeper;
    private final TenantDirectory tenants;
    private final FakeWhatsAppSender whatsApp;
    private final CredentialStore credentials;
    private final TransactionTemplate transactions;
    private final JdbcClient appJdbc;
    private final TestData data;
    private final JdbcClient admin;

    BusinessKillSwitchTests(
            @Autowired AutomationSwitch automation,
            @Autowired HeldAutomation held,
            @Autowired Approvals approvals,
            @Autowired ClientMessages clients,
            @Autowired WhatsAppMessages messages,
            @Autowired OutboundCancellation cancellation,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired ProcessEngineEventHandler engine,
            @Autowired TenantActionSweeper actionSweeper,
            @Autowired TenantDirectory tenants,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired CredentialStore credentials,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired JdbcClient appJdbc,
            @Autowired PostgresAdmin postgres) {
        this.automation = automation;
        this.held = held;
        this.approvals = approvals;
        this.clients = clients;
        this.messages = messages;
        this.cancellation = cancellation;
        this.executeAction = executeAction;
        this.engine = engine;
        this.actionSweeper = actionSweeper;
        this.tenants = tenants;
        this.whatsApp = whatsApp;
        this.credentials = credentials;
        this.transactions = new TransactionTemplate(transactionManager);
        this.appJdbc = appJdbc;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void whilePausedTheEngineStillMovesTheLeadAndRunsItsStepButItsSendIsHeldWithoutCallingMeta() {
        Shop shop = shop();
        UUID lead = lead(shop);
        AutomationSwitch.Change paused = pause(shop);
        assertThat(paused.changed()).isTrue();
        assertThat(paused.state().pausedByMembershipId()).isEqualTo(shop.ownerMembership());

        process(shop, event(shop, lead, "message.received"));

        assertThat(stage(lead)).as("the engine moved the lead").isEqualTo("work");
        UUID send = stepSend(lead);
        assertThat(actionState(send))
                .as("queued as ever: no step stops for the pause")
                .startsWith("pending|");

        executeAction.run(new ExecuteAction(shop.tenant(), send));

        assertThat(actionState(send))
                .as("held at its claim: paused as blocked, its attempt not used")
                .isEqualTo("paused|blocked|automation_held|0");
        UUID message = messageOf(send);
        assertThat(whatsApp.sent(message)).as("Meta never called").isEmpty();
        assertThat(messageStatus(message)).isEqualTo("queued");
        int heldSends = asOwner(shop, () -> transactions.execute(status -> held.heldSends()));
        assertThat(heldSends).isOne();
        assertThat(audit(shop))
                .containsExactly("business.automation_paused|running|paused|" + shop.ownerUser() + "|" + shop.tenant());

        AutomationSwitch.Change again = pause(shop);
        assertThat(again.changed()).as("a paused business is left as it is").isFalse();
        assertThat(again.state()).isEqualTo(paused.state());
        assertThat(audit(shop)).hasSize(1);
    }

    @Test
    void aMembersOwnMessagesStillGoWhilePaused() {
        Shop shop = shop();
        UUID lead = lead(shop);
        UUID draft = waitingText(shop, lead);
        pause(shop);

        UUID reply = asOwner(
                        shop,
                        () -> messages.queueStaffReply(
                                shop.conversation(), new OutboundContent.Text("Test reply"), "test-reply-key"))
                .action()
                .id();
        UUID edit = asStaff(shop, () -> approvals.edit(draft, new ClientMessages.Edit.Text("Test edited text")))
                .replacement()
                .id();
        executeAction.run(new ExecuteAction(shop.tenant(), reply));
        executeAction.run(new ExecuteAction(shop.tenant(), edit));

        assertThat(actionState(reply)).startsWith("succeeded|");
        assertThat(actionState(edit)).startsWith("succeeded|");
        assertThat(whatsApp.sent(messageOf(reply))).hasSize(1);
        assertThat(whatsApp.sent(messageOf(edit))).hasSize(1);
    }

    @Test
    void aSendWaitingForReviewKeepsWaitingAndOnceApprovedIsHeldAtItsClaim() {
        Shop shop = shop();
        UUID lead = lead(shop);
        UUID draft = waitingText(shop, lead);
        pause(shop);
        assertThat(actionState(draft)).startsWith("needs_review|");

        asOwner(shop, () -> approvals.approve(draft));
        executeAction.run(new ExecuteAction(shop.tenant(), draft));

        assertThat(actionState(draft)).isEqualTo("paused|blocked|automation_held|0");
        assertThat(whatsApp.sent(messageOf(draft))).isEmpty();
    }

    @Test
    void W32_anOptOutCancelsAHeldSendWhichAResumeThenLeavesAlone() {
        Shop shop = shop();
        UUID lead = lead(shop);
        pause(shop);
        process(shop, event(shop, lead, "message.received"));
        UUID send = stepSend(lead);
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> {
                    appJdbc.sql("select id from northstar.contacts where tenant_id = :t and id = :c for update")
                            .param("t", shop.tenant())
                            .param("c", shop.contact())
                            .query(UUID.class)
                            .single();
                    return cancellation.cancelForOptedOutContact(shop.contact());
                }));

        assertThat(cancelReason(send)).isEqualTo("cancelled|contact_opted_out");
        assertThat(messageStatus(messageOf(send))).isEqualTo("failed");
        assertThat(resume(shop)).isEqualTo(new HeldAutomation.Released(0, 0));
        assertThat(cancelReason(send)).isEqualTo("cancelled|contact_opted_out");
    }

    @Test
    void P1_aResumeReleasesEachHeldSendOnceAndEachIsSentOnce() {
        Shop shop = shop();
        UUID first = lead(shop);
        UUID second = lead(anotherClient(shop));
        pause(shop);
        process(shop, event(shop, first, "message.received"));
        process(shop, event(shop, second, "message.received"));
        List<UUID> sends = List.of(stepSend(first), stepSend(second));
        for (UUID send : sends) executeAction.run(new ExecuteAction(shop.tenant(), send));

        HeldAutomation.Released released = resume(shop);

        assertThat(released).isEqualTo(new HeldAutomation.Released(2, 0));
        for (UUID send : sends) assertThat(actionState(send)).startsWith("pending|");
        assertThat(resume(shop)).as("released once: nothing is held now").isEqualTo(new HeldAutomation.Released(0, 0));
        assertThat(audit(shop))
                .as("the second resume found the business running")
                .containsExactly(
                        "business.automation_paused|running|paused|" + shop.ownerUser() + "|" + shop.tenant(),
                        "business.automation_resumed|paused|running|" + shop.ownerUser() + "|" + shop.tenant());

        for (UUID send : sends) {
            executeAction.run(new ExecuteAction(shop.tenant(), send));
            executeAction.run(new ExecuteAction(shop.tenant(), send));
            assertThat(actionState(send)).startsWith("succeeded|");
            assertThat(whatsApp.sent(messageOf(send))).as("sent once").hasSize(1);
        }
    }

    /** Step 4.4b: the AI's reply is automated, and an action waiting for its start keeps it through a pause. */
    @Test
    void aReplyFromTheAiIsHeldAndAPauseKeepsADelayedActionsStart() {
        Shop shop = shop();
        UUID lead = lead(shop);
        UUID reply = fromAi(shop, lead);
        UUID delayed = fromAi(shop, lead);
        // Not due for ten minutes, as an action created to start later is.
        admin.sql("update northstar.actions set next_attempt_at = now() + interval '10 minutes' where id = :id")
                .param("id", delayed)
                .update();
        String start = nextAttemptAt(delayed);
        pause(shop);

        executeAction.run(new ExecuteAction(shop.tenant(), reply));
        executeAction.run(new ExecuteAction(shop.tenant(), delayed));

        assertThat(actionState(reply)).isEqualTo("paused|blocked|automation_held|0");
        assertThat(actionState(delayed)).as("not due, so not held").isEqualTo("pending|||0");
        resume(shop);
        assertThat(actionState(reply)).startsWith("pending|");
        assertThat(nextAttemptAt(delayed)).isEqualTo(start);
        executeAction.run(new ExecuteAction(shop.tenant(), reply));
        executeAction.run(new ExecuteAction(shop.tenant(), delayed));
        assertThat(whatsApp.sent(messageOf(reply))).hasSize(1);
        assertThat(whatsApp.sent(messageOf(delayed))).as("still not due").isEmpty();
    }

    @Test
    void theActionSweepReleasesASendHeldJustAfterAResumeButNeverAPausedBusinesss() {
        Shop shop = shop();
        UUID lead = lead(shop);
        pause(shop);
        process(shop, event(shop, lead, "message.received"));
        UUID send = stepSend(lead);
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        assertThat(tenants.tenantsWithDueActions())
                .as("paused: nothing to sweep")
                .doesNotContain(shop.tenant());
        actionSweeper.run(new SweepTenantActions(shop.tenant()));
        assertThat(actionState(send)).as("still held").startsWith("paused|");

        // A claim that read the switch just before a resume committed: held, with the business running.
        admin.sql("""
                        update northstar.tenants
                        set automation_paused_at = null, automation_paused_by_membership_id = null where id = :t""").param("t", shop.tenant()).update();
        assertThat(tenants.tenantsWithDueActions()).contains(shop.tenant());
        actionSweeper.run(new SweepTenantActions(shop.tenant()));

        assertThat(actionState(send)).as("released by the sweep").startsWith("pending|");
        executeAction.run(new ExecuteAction(shop.tenant(), send));
        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
    }

    @Test
    void P9_oneBusinesssPauseHoldsNothingOfAnothersAndItsResumeReleasesNothingOfTheirs() {
        Shop paused = shop();
        Shop running = shop();
        UUID theirs = lead(paused);
        UUID mine = lead(running);
        pause(paused);
        process(paused, event(paused, theirs, "message.received"));
        process(running, event(running, mine, "message.received"));
        UUID heldSend = stepSend(theirs);
        UUID send = stepSend(mine);
        executeAction.run(new ExecuteAction(paused.tenant(), heldSend));
        executeAction.run(new ExecuteAction(running.tenant(), send));

        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
        AutomationSwitch.State state = asOwner(running, () -> transactions.execute(status -> automation.state()));
        assertThat(state).isEqualTo(new AutomationSwitch.State(false, null, null, false));
        HeldAutomation.Released released = asOwner(running, () -> transactions.execute(status -> held.release()));
        assertThat(released).isEqualTo(new HeldAutomation.Released(0, 0));
        assertThat(actionState(heldSend))
                .as("the other business's held send stays held")
                .startsWith("paused|");
    }

    @Test
    void P10_theSwitchAndItsReleaseNeedATenantContext() {
        assertThatThrownBy(() -> transactions.execute(status -> automation.held()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> transactions.execute(status -> held.release()))
                .isInstanceOf(MissingTenantContextException.class);
    }

    // Helpers

    private record Shop(
            UUID tenant,
            UUID ownerUser,
            UUID ownerMembership,
            UUID staffUser,
            UUID staff,
            UUID contact,
            UUID conversation,
            UUID version) {}

    /**
     * A business in automatic mode with WhatsApp connected and a staff member, and one client whose window is open and
     * whose conversation is the staff member's.
     */
    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        data.approvalMode(tenant, false);
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        connect(tenant);
        UUID version = data.workflow(tenant, CONFIG).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, staff);
        admin.sql("""
                        update northstar.conversations
                        set last_inbound_at = now() - interval '1 hour', last_contact_message_at = now() - interval '1 hour'
                        where id = :id""").param("id", conversation).update();
        return new Shop(tenant, owner.userId(), owner.membershipId(), staffUser, staff, contact, conversation, version);
    }

    /** The same business with another client, whose window is open and whose conversation is the staff member's. */
    private Shop anotherClient(Shop shop) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, shop.staff());
        admin.sql("""
                        update northstar.conversations
                        set last_inbound_at = now() - interval '1 hour', last_contact_message_at = now() - interval '1 hour'
                        where id = :id""").param("id", conversation).update();
        return new Shop(
                shop.tenant(),
                shop.ownerUser(),
                shop.ownerMembership(),
                shop.staffUser(),
                shop.staff(),
                contact,
                conversation,
                shop.version());
    }

    /** A lead in New of the shop's client, assigned to its staff member. */
    private UUID lead(Shop shop) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           assigned_membership_id)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid(), :staff)
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", shop.contact())
                .param("conversation", shop.conversation())
                .param("version", shop.version())
                .param("staff", shop.staff())
                .query(UUID.class)
                .single();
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

    /** A step's text send waiting for staff review, queued as the engine queues one. */
    private UUID waitingText(Shop shop, UUID lead) {
        UUID entry = admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
        return SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> ((ClientMessages.Queued) clients.queue(
                                new ClientMessages.Send(
                                        lead,
                                        shop.conversation(),
                                        entry,
                                        new NewAction.Step(0, "send_thank_you"),
                                        "step:" + entry + ":0:send_thank_you",
                                        ActionMode.APPROVAL,
                                        ActionApproval.STAFF),
                                new ClientMessages.Message("Test draft text", null),
                                ClientMessages.Choice.BY_WINDOW))
                        .action()
                        .id()));
    }

    /** A reply of the AI's, queued as its turn will queue one. */
    private UUID fromAi(Shop shop, UUID lead) {
        return SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> ((ClientMessages.Queued) clients.queue(
                                ClientMessages.Send.fromAi(
                                        lead,
                                        shop.conversation(),
                                        null,
                                        "ai:" + UUID.randomUUID(),
                                        ActionMode.AUTOMATIC),
                                new ClientMessages.Message("Test reply", null),
                                ClientMessages.Choice.BY_WINDOW))
                        .action()
                        .id()));
    }

    private String nextAttemptAt(UUID action) {
        return admin.sql("select cast(next_attempt_at as text) from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    private AutomationSwitch.Change pause(Shop shop) {
        return asOwner(shop, () -> transactions.execute(status -> automation.pause()));
    }

    private HeldAutomation.Released resume(Shop shop) {
        return asOwner(
                shop,
                () -> transactions.execute(status -> {
                    automation.resume();
                    return held.release();
                }));
    }

    private <T> T asOwner(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.ownerUser(), Role.ADMIN), work::get);
    }

    private <T> T asStaff(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.staffUser(), Role.STAFF), work::get);
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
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

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    /** The lead's step send, as its step created it. */
    private UUID stepSend(UUID lead) {
        return admin.sql("select id from northstar.actions where lead_id = :lead and step_action = 'send_thank_you'")
                .param("lead", lead)
                .query(UUID.class)
                .single();
    }

    /** status|error class|error code|attempts. */
    private String actionState(UUID action) {
        return admin.sql("""
                        select status || '|' || coalesce(last_error_class, '') || '|' || coalesce(last_error_code, '')
                               || '|' || attempts
                        from northstar.actions where id = :id""").param("id", action).query(String.class).single();
    }

    /** status|cancel reason. */
    private String cancelReason(UUID action) {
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

    private String messageStatus(UUID message) {
        return admin.sql("select status from northstar.messages where id = :id")
                .param("id", message)
                .query(String.class)
                .single();
    }

    /** action|from|to|actor|target of the business's automation audit entries, oldest first. */
    private List<String> audit(Shop shop) {
        return admin.sql("""
                        select action || '|' || (metadata ->> 'from') || '|' || (metadata ->> 'to') || '|'
                               || actor_user_id || '|' || target_id
                        from northstar.audit_log
                        where tenant_id = :t and action like 'business.automation_%' order by created_at""").param("t", shop.tenant()).query(String.class).list();
    }
}
