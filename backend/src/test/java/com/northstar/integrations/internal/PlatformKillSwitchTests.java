package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PlatformSwitch;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.contacts.OutboundContent;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.HeldAutomation;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import com.northstar.workflow.internal.SweepTenantActions;
import com.northstar.workflow.internal.TenantActionSweeper;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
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
 * The platform's automation switch and the sends it holds (step 3.8d, workflow-spec.md section 13), from the engine to
 * the fake Cloud API, against Postgres with RLS on and the worker's credential store, the switch flipped as the runbook
 * flips it: while paused, every business's engine still moves its lead and runs its step, and each step's send is held
 * at its claim with Meta never called, while a member's reply still goes and no business's own switch or audit changes;
 * the platform's resume queues nothing, and the action sweep releases each held send of a business that runs, once,
 * and each is sent once (P1), never one of a business still paused itself; a business's own resume while the platform
 * is paused releases nothing until the platform resumes. Texts are neutral test values. The switch is put back after
 * each test.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
class PlatformKillSwitchTests {

    // A message moves the lead to Work, whose one step sends its thank-you text.
    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work", "steps": [{"type": "close", "params": {"message": {"text": "Test thanks"}}}]},
               {"key": "needs_human"}
             ]}""";

    private final AutomationSwitch automation;
    private final HeldAutomation held;
    private final WhatsAppMessages messages;
    private final ExecuteActionHandler executeAction;
    private final ProcessEngineEventHandler engine;
    private final TenantActionSweeper actionSweeper;
    private final TenantDirectory tenants;
    private final FakeWhatsAppSender whatsApp;
    private final CredentialStore credentials;
    private final TransactionTemplate transactions;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;

    PlatformKillSwitchTests(
            @Autowired AutomationSwitch automation,
            @Autowired HeldAutomation held,
            @Autowired WhatsAppMessages messages,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired ProcessEngineEventHandler engine,
            @Autowired TenantActionSweeper actionSweeper,
            @Autowired TenantDirectory tenants,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired CredentialStore credentials,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.automation = automation;
        this.held = held;
        this.messages = messages;
        this.executeAction = executeAction;
        this.engine = engine;
        this.actionSweeper = actionSweeper;
        this.tenants = tenants;
        this.whatsApp = whatsApp;
        this.credentials = credentials;
        this.transactions = new TransactionTemplate(transactionManager);
        this.postgres = postgres;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void platformRuns() {
        PlatformSwitch.reset(postgres);
    }

    @Test
    void whileThePlatformIsPausedEveryBusinesssSendIsHeldWithoutCallingMetaAndAMembersReplyStillGoes() {
        Shop one = shop();
        Shop another = shop();
        UUID oneLead = lead(one);
        UUID anotherLead = lead(another);
        assertThat(PlatformSwitch.set(postgres, true)).isTrue();

        process(one, event(one, oneLead));
        process(another, event(another, anotherLead));
        UUID oneSend = stepSend(oneLead);
        UUID anotherSend = stepSend(anotherLead);
        executeAction.run(new ExecuteAction(one.tenant(), oneSend));
        executeAction.run(new ExecuteAction(another.tenant(), anotherSend));

        assertThat(stage(oneLead)).as("the engine still moved the lead").isEqualTo("work");
        assertThat(stage(anotherLead)).isEqualTo("work");
        for (UUID send : List.of(oneSend, anotherSend)) {
            assertThat(actionState(send)).isEqualTo("paused|blocked|automation_held|0");
            assertThat(whatsApp.sent(messageOf(send))).as("Meta never called").isEmpty();
        }
        UUID reply = asOwner(
                        one,
                        () -> messages.queueStaffReply(
                                one.conversation(), new OutboundContent.Text("Test reply"), "test-reply-key"))
                .action()
                .id();
        executeAction.run(new ExecuteAction(one.tenant(), reply));
        assertThat(actionState(reply)).startsWith("succeeded|");
        assertThat(whatsApp.sent(messageOf(reply))).hasSize(1);

        AutomationSwitch.State state = asOwner(one, () -> transactions.execute(status -> automation.state()));
        assertThat(state)
                .as("no business's own switch is set")
                .isEqualTo(new AutomationSwitch.State(false, null, null, true));
        int heldSends = asOwner(one, () -> transactions.execute(status -> held.heldSends()));
        assertThat(heldSends).isOne();
        assertThat(audit(one)).as("nor its audit written").isEmpty();
        assertThat(tenants.tenantsWithDueActions())
                .as("held by the platform: nothing to sweep")
                .doesNotContain(one.tenant(), another.tenant());
    }

    @Test
    void P1_thePlatformsResumeQueuesNothingAndTheSweepReleasesEachHeldSendOnceButNotAPausedBusinesss() {
        Shop running = shop();
        Shop pausedItself = shop();
        UUID runningLead = lead(running);
        UUID pausedLead = lead(pausedItself);
        asOwner(pausedItself, () -> transactions.execute(status -> automation.pause()));
        PlatformSwitch.set(postgres, true);
        process(running, event(running, runningLead));
        process(pausedItself, event(pausedItself, pausedLead));
        UUID send = stepSend(runningLead);
        UUID pausedSend = stepSend(pausedLead);
        executeAction.run(new ExecuteAction(running.tenant(), send));
        executeAction.run(new ExecuteAction(pausedItself.tenant(), pausedSend));

        assertThat(PlatformSwitch.set(postgres, false)).isTrue();

        assertThat(actionState(send))
                .as("the function changes only its own row")
                .startsWith("paused|blocked|automation_held|");
        assertThat(tenants.tenantsWithDueActions()).contains(running.tenant()).doesNotContain(pausedItself.tenant());
        actionSweeper.run(new SweepTenantActions(running.tenant()));
        actionSweeper.run(new SweepTenantActions(pausedItself.tenant()));

        assertThat(actionState(send)).as("released by the sweep").startsWith("pending|");
        assertThat(actionState(pausedSend))
                .as("still held by its own switch")
                .startsWith("paused|blocked|automation_held|");
        assertThat(tenants.tenantsWithDueActions())
                .as("released once: only its due send is left to run")
                .doesNotContain(pausedItself.tenant());

        executeAction.run(new ExecuteAction(running.tenant(), send));
        executeAction.run(new ExecuteAction(running.tenant(), send));
        actionSweeper.run(new SweepTenantActions(running.tenant()));
        assertThat(actionState(send)).startsWith("succeeded|");
        assertThat(whatsApp.sent(messageOf(send))).as("sent once").hasSize(1);
        assertThat(whatsApp.sent(messageOf(pausedSend))).isEmpty();
    }

    @Test
    void aBusinesssResumeWhileThePlatformIsPausedReleasesNothingUntilThePlatformResumes() {
        Shop shop = shop();
        UUID lead = lead(shop);
        asOwner(shop, () -> transactions.execute(status -> automation.pause()));
        PlatformSwitch.set(postgres, true);
        process(shop, event(shop, lead));
        UUID send = stepSend(lead);
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        HeldAutomation.Released released = asOwner(
                shop,
                () -> transactions.execute(status -> {
                    automation.resume();
                    return held.release();
                }));

        assertThat(released).isEqualTo(new HeldAutomation.Released(0, 0));
        AutomationSwitch.State state = asOwner(shop, () -> transactions.execute(status -> automation.state()));
        assertThat(state).isEqualTo(new AutomationSwitch.State(false, null, null, true));
        actionSweeper.run(new SweepTenantActions(shop.tenant()));
        assertThat(actionState(send)).as("still held by the platform").startsWith("paused|blocked|automation_held|");

        PlatformSwitch.set(postgres, false);
        actionSweeper.run(new SweepTenantActions(shop.tenant()));
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        assertThat(actionState(send)).startsWith("succeeded|");
        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
        assertThat(audit(shop))
                .containsExactly(
                        "business.automation_paused|running|paused|" + shop.ownerUser() + "|" + shop.tenant(),
                        "business.automation_resumed|paused|running|" + shop.ownerUser() + "|" + shop.tenant());
    }

    // Helpers

    private record Shop(UUID tenant, UUID ownerUser, UUID contact, UUID conversation, UUID version) {}

    /** A business in automatic mode with WhatsApp connected, and one client whose window is open. */
    private Shop shop() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        data.approvalMode(tenant, false);
        connect(tenant);
        UUID version = data.workflow(tenant, CONFIG).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        admin.sql("""
                        update northstar.conversations
                        set last_inbound_at = now() - interval '1 hour', last_contact_message_at = now() - interval '1 hour'
                        where id = :id""").param("id", conversation).update();
        return new Shop(tenant, owner.userId(), contact, conversation, version);
    }

    /** A lead in New of the shop's client. */
    private UUID lead(Shop shop) {
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", shop.contact())
                .param("conversation", shop.conversation())
                .param("version", shop.version())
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

    private <T> T asOwner(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.ownerUser(), Role.ADMIN), work::get);
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private UUID event(Shop shop, UUID lead) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, 'message.received', :key, '{}', now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("key", "message.received:" + UUID.randomUUID())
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

    private UUID messageOf(UUID action) {
        return admin.sql("select cast(payload ->> 'messageId' as uuid) from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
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
