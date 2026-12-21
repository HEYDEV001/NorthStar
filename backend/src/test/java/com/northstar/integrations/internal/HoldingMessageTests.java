package com.northstar.integrations.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PlatformSwitch;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.contacts.ContactConsent;
import com.northstar.contacts.ConversationControl;
import com.northstar.contacts.OutboundContent;
import com.northstar.fakes.FakeAiService;
import com.northstar.fakes.FakeCall;
import com.northstar.integrations.WhatsAppMessages;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ContactFacts;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.HeldAutomation;
import com.northstar.workflow.HoldingMessages;
import com.northstar.workflow.internal.ExecuteAction;
import com.northstar.workflow.internal.ExecuteActionHandler;
import com.northstar.workflow.internal.ProcessEngineEvent;
import com.northstar.workflow.internal.ProcessEngineEventHandler;
import com.northstar.workflow.internal.SweepTenantActions;
import com.northstar.workflow.internal.TenantActionSweeper;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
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
 * The holding message on the AI's hand-over (step 4.7, W8, workflow-spec.md section 11, How step 4.7 sends the holding
 * message), from the AI's turn and the engine to the fake Cloud API, against Postgres with RLS on and the worker's
 * credential store: a provider down is tried three times, then the lead goes to Needs Human and the client gets one
 * holding message; every AI hand-over sends one and nothing else does; at most one per hand-over (P1), a second after a
 * hand back; never to an opted-out contact (W32) or outside the window; held by a business or platform pause and sent on
 * resume; never waiting for review; its language; withdrawn when the lead leaves Needs Human, when a member writes, or
 * by a take over; P9, P10; logs without its text.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WhatsAppSendTests.WorkerCredentials.class})
@ExtendWith(OutputCaptureExtension.class)
class HoldingMessageTests {

    // A client's message moves the lead to Qualifying, whose qualify step starts the AI's turns.
    private static final String CONFIG = """
            {"schema_version": 1, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "qualifying", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying", "step": "qualify", "params": %s,
                "exits": [{"to": "scored", "on": "ai.fields_extracted", "if": {"all_required_fields": true}}]},
               {"key": "scored", "name": "Scored"},
               {"key": "needs_human"}
             ]}""";

    private static final String PARAMS = "{\"required_fields\": [\"service\"]}";

    private final EngineEvents events;
    private final ProcessEngineEventHandler engine;
    private final ExecuteActionHandler executeAction;
    private final TenantActionSweeper actionSweeper;
    private final AutomationSwitch automation;
    private final HeldAutomation held;
    private final HoldingMessages holding;
    private final ContactFacts contacts;
    private final WhatsAppMessages messages;
    private final ConversationControl control;
    private final ContactConsent consent;
    private final FakeAiService ai;
    private final FakeWhatsAppSender whatsApp;
    private final CredentialStore credentials;
    private final TransactionTemplate transactions;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;

    HoldingMessageTests(
            @Autowired EngineEvents events,
            @Autowired ProcessEngineEventHandler engine,
            @Autowired ExecuteActionHandler executeAction,
            @Autowired TenantActionSweeper actionSweeper,
            @Autowired AutomationSwitch automation,
            @Autowired HeldAutomation held,
            @Autowired HoldingMessages holding,
            @Autowired ContactFacts contacts,
            @Autowired WhatsAppMessages messages,
            @Autowired ConversationControl control,
            @Autowired ContactConsent consent,
            @Autowired FakeAiService ai,
            @Autowired FakeWhatsAppSender whatsApp,
            @Autowired CredentialStore credentials,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.events = events;
        this.engine = engine;
        this.executeAction = executeAction;
        this.actionSweeper = actionSweeper;
        this.automation = automation;
        this.held = held;
        this.holding = holding;
        this.contacts = contacts;
        this.messages = messages;
        this.control = control;
        this.consent = consent;
        this.ai = ai;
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

    // W8: a provider down, through the AI's turn

    @Test
    void W8_aProviderDownIsTriedThreeTimesThenTheLeadGoesToNeedsHumanAndTheClientGetsOneHoldingMessage() {
        Shop shop = shop(PARAMS);
        Lead lead = newLead(shop);
        clientWrites(shop, lead, "Hi");
        UUID turn = admin.sql("select id from northstar.actions where lead_id = :lead and type = 'ai.turn'")
                .param("lead", lead.id())
                .query(UUID.class)
                .single();
        ActionOutcome.Failed unavailable = (ActionOutcome.Failed) ActionOutcome.retryable("http_503");
        ai.provider()
                .script(
                        key(turn),
                        new FakeCall.Fail(unavailable),
                        new FakeCall.Fail((ActionOutcome.Failed) ActionOutcome.retryable("timeout")),
                        new FakeCall.Fail(unavailable));

        runTurn(shop, lead, turn);
        runTurn(shop, lead, turn);
        assertThat(stage(lead)).as("still with the AI after two attempts").isEqualTo("qualifying");
        assertThat(holdings(lead)).as("nothing sent while it retries").isEmpty();
        runTurn(shop, lead, turn);

        assertThat(ai.provider().calls(key(turn))).isEqualTo(3);
        assertThat(stage(lead)).isEqualTo("needs_human");
        UUID entry = entry(lead);
        assertThat(holdings(lead))
                .as("one send, keyed by the Needs Human entry: no step, never waiting for review")
                .containsExactly("holding:" + entry + "|pending||" + entry + "|true|true|" + lead.contact());
        UUID send = onlyHolding(lead);
        UUID message = messageOf(send);
        assertThat(message(message))
                .as("from the system, naming the lead, the approved English text, as text")
                .isEqualTo("out|system|" + lead.id() + "|text|" + HoldingMessages.ENGLISH + "|queued");
        assertThat(conversation(lead))
                .as("the conversation is flagged and paused after it")
                .isEqualTo("true|true");

        executeAction.run(new ExecuteAction(shop.tenant(), send));
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        assertThat(actionState(send)).startsWith("succeeded|");
        assertThat(whatsApp.sent(message))
                .as("sent once, though the conversation is paused")
                .hasSize(1);
        assertThat(message(message)).endsWith("|sent");
    }

    @Test
    void W8_noProviderHandsOverAtOnceWithAHoldingMessageToo() {
        Shop shop = shop(PARAMS);
        Lead lead = newLead(shop);
        clientWrites(shop, lead, "Hi");
        UUID turn = admin.sql("select id from northstar.actions where lead_id = :lead and type = 'ai.turn'")
                .param("lead", lead.id())
                .query(UUID.class)
                .single();
        ai.provider().script(key(turn), new FakeCall.Fail((ActionOutcome.Failed)
                ActionOutcome.permanent("ai_not_configured")));

        runTurn(shop, lead, turn);

        assertThat(stage(lead)).isEqualTo("needs_human");
        assertThat(holdings(lead)).singleElement().asString().contains("|pending|");
    }

    // Which hand-overs send one

    @Test
    void everyAiHandOverSendsOneHoldingMessage() {
        Shop shop = shop(PARAMS);
        for (String reason : List.of(
                "asked_for_person",
                "complaint",
                "negotiation",
                "not_in_faq",
                "low_confidence",
                "other",
                "max_turns_reached",
                "ai_not_configured",
                "timeout",
                "reply_states_amount")) {
            Lead lead = qualifyingLead(shop);
            assertThat(outcome(escalate(shop, lead, lead.entry(), reason)))
                    .as(reason)
                    .isEqualTo("moved");
            assertThat(holdings(lead)).as(reason).hasSize(1);
            assertThat(message(messageOf(onlyHolding(lead)))).as(reason).contains(HoldingMessages.ENGLISH);
        }
    }

    @Test
    void nothingElseThatMovesALeadToNeedsHumanSendsOne() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);

        UUID takeOver = store(
                shop,
                lead,
                "staff.action",
                "{\"action\": \"take_over\", \"membership_id\": \"" + shop.ownerMembership() + "\"}");
        process(shop, takeOver);

        assertThat(outcome(takeOver)).isEqualTo("moved");
        assertThat(stage(lead)).isEqualTo("needs_human");
        assertThat(holdings(lead)).as("a take over is a person's own move").isEmpty();
    }

    @Test
    void anEscalationThatMovesNothingSendsNothing() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        escalate(shop, lead, lead.entry(), "complaint");
        assertThat(holdings(lead)).hasSize(1);

        assertThat(outcome(escalate(shop, lead, lead.entry(), "complaint")))
                .as("already in Needs Human, from its own entry")
                .isEqualTo("stale_entry");
        assertThat(outcome(escalate(shop, lead, UUID.randomUUID(), "complaint")))
                .isEqualTo("stale_entry");
        assertThat(holdings(lead)).hasSize(1);

        Lead takenOver = qualifyingLead(shop);
        admin.sql("""
                        update northstar.conversations
                        set automation_paused = true, taken_over_by_membership_id = :m, taken_over_at = now()
                        where id = :id""")
                .param("m", shop.ownerMembership())
                .param("id", takenOver.conversation())
                .update();
        assertThat(outcome(escalate(shop, takenOver, takenOver.entry(), "complaint")))
                .isEqualTo("automation_paused");
        assertThat(holdings(takenOver)).isEmpty();
    }

    // One per hand-over

    @Test
    void P1_theHandOverProcessedAgainQueuesNothingMore() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        UUID event = escalate(shop, lead, lead.entry(), "complaint");
        admin.sql("update northstar.events set processed_at = null, outcome = null where id = :id")
                .param("id", event)
                .update();

        process(shop, event);

        assertThat(holdings(lead)).hasSize(1);
        assertThat(admin.sql("select count(*) from northstar.messages where lead_id = :lead and sender_type = 'system'")
                        .param("lead", lead.id())
                        .query(Integer.class)
                        .single())
                .isOne();
    }

    @Test
    void aHandBackAndASecondHandOverSendASecondOneAndASentOneStaysSent() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        escalate(shop, lead, lead.entry(), "complaint");
        UUID first = onlyHolding(lead);
        UUID firstEntry = entry(lead);
        executeAction.run(new ExecuteAction(shop.tenant(), first));
        assertThat(actionState(first)).startsWith("succeeded|");

        handBack(shop, lead);
        assertThat(stage(lead)).isEqualTo("qualifying");
        escalate(shop, lead, lead.entry(), "not_in_faq");

        UUID secondEntry = entry(lead);
        assertThat(secondEntry).isNotEqualTo(firstEntry);
        assertThat(holdings(lead))
                .containsExactly(
                        "holding:" + firstEntry + "|succeeded||" + firstEntry + "|true|true|" + lead.contact(),
                        "holding:" + secondEntry + "|pending||" + secondEntry + "|true|true|" + lead.contact());
    }

    // When it is not queued

    @Test
    void W32_anOptedOutContactGetsNoneEvenAfterWritingAgain() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status ->
                        consent.recordOptOut(lead.contact(), Instant.now().minusSeconds(600))));
        // The client writes again after the opt-out: only a member's reply is allowed then (step 2.9b).
        admin.sql("""
                        update northstar.conversations
                        set last_inbound_at = now(), last_contact_message_at = now() where id = :id""").param("id", lead.conversation()).update();

        assertThat(outcome(escalate(shop, lead, lead.entry(), "complaint"))).isEqualTo("moved");

        assertThat(stage(lead)).as("the lead still goes to a person").isEqualTo("needs_human");
        assertThat(holdings(lead)).isEmpty();
    }

    @Test
    void outsideTheWindowOrWithTwoMinutesLeftNoneIsQueuedAndNeverATemplate() {
        Shop shop = shop(PARAMS);
        for (String ago : List.of("25 hours", "23 hours 59 minutes")) {
            Lead lead = qualifyingLead(shop);
            admin.sql("""
                            update northstar.conversations
                            set last_inbound_at = now() - cast(:ago as interval),
                                last_contact_message_at = now() - cast(:ago as interval)
                            where id = :id""").param("ago", ago).param("id", lead.conversation()).update();

            escalate(shop, lead, lead.entry(), "complaint");

            assertThat(stage(lead)).as(ago).isEqualTo("needs_human");
            assertThat(holdings(lead)).as(ago).isEmpty();
            assertThat(admin.sql(
                                    "select count(*) from northstar.messages where conversation_id = :c and direction = 'out'")
                            .param("c", lead.conversation())
                            .query(Integer.class)
                            .single())
                    .as("%s: no message stored, text or template", ago)
                    .isZero();
        }
    }

    // How it goes

    @Test
    void approvalModeNeverMakesItWaitForReview() {
        Shop shop = shop(PARAMS);
        data.approvalMode(shop.tenant(), true);
        Lead lead = qualifyingLead(shop);
        escalate(shop, lead, lead.entry(), "complaint");

        assertThat(admin.sql("""
                                select status || '|' || mode || '|' || coalesce(approval, 'none')
                                from northstar.actions where id = :id""")
                        .param("id", onlyHolding(lead))
                        .query(String.class)
                        .single())
                .isEqualTo("pending|approval|none");
    }

    @Test
    void aBusinessPauseHoldsItAtItsClaimAndTheResumeSendsIt() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        asOwner(shop, () -> transactions.execute(status -> automation.pause()));
        escalate(shop, lead, lead.entry(), "complaint");
        UUID send = onlyHolding(lead);

        executeAction.run(new ExecuteAction(shop.tenant(), send));
        assertThat(actionState(send)).isEqualTo("paused|blocked|automation_held|0");
        assertThat(whatsApp.sent(messageOf(send))).isEmpty();

        HeldAutomation.Released released = asOwner(
                shop,
                () -> transactions.execute(status -> {
                    automation.resume();
                    return held.release();
                }));
        assertThat(released).isEqualTo(new HeldAutomation.Released(1, 0));
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        assertThat(actionState(send)).startsWith("succeeded|");
        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
    }

    @Test
    void aPlatformPauseHoldsItTooUntilThePlatformResumes() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        assertThat(PlatformSwitch.set(postgres, true)).isTrue();
        escalate(shop, lead, lead.entry(), "complaint");
        UUID send = onlyHolding(lead);

        executeAction.run(new ExecuteAction(shop.tenant(), send));
        assertThat(actionState(send)).startsWith("paused|blocked|automation_held|");
        assertThat(whatsApp.sent(messageOf(send))).isEmpty();

        assertThat(PlatformSwitch.set(postgres, false)).isTrue();
        actionSweeper.run(new SweepTenantActions(shop.tenant()));
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        assertThat(actionState(send)).startsWith("succeeded|");
        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
    }

    @Test
    void itsLanguageIsTheQualifyStepsElseTheBusinesssLocaleElseEnglish() {
        record Case(String params, String locale, String text) {}
        for (Case example : List.of(
                new Case("{\"required_fields\": [\"service\"], \"language\": \"Hindi\"}", null, HoldingMessages.HINDI),
                new Case(
                        "{\"required_fields\": [\"service\"], \"language\": \"English\"}",
                        "hi",
                        HoldingMessages.ENGLISH),
                new Case(PARAMS, "hi-IN", HoldingMessages.HINDI),
                new Case(PARAMS, "हिंदी", HoldingMessages.HINDI),
                new Case("{\"required_fields\": [\"service\"], \"language\": \"हिंदी\"}", "en", HoldingMessages.HINDI),
                new Case(PARAMS, "Hinglish", HoldingMessages.ENGLISH),
                new Case(PARAMS, null, HoldingMessages.ENGLISH))) {
            Shop shop = shop(example.params());
            admin.sql("update northstar.tenants set locale = :locale where id = :id")
                    .param("locale", example.locale())
                    .param("id", shop.tenant())
                    .update();
            Lead lead = qualifyingLead(shop);

            escalate(shop, lead, lead.entry(), "complaint");

            assertThat(body(messageOf(onlyHolding(lead))))
                    .as(example.toString())
                    .isEqualTo(example.text());
        }
    }

    @Test
    void theHindiRuleReadsTheSettingTrimmedIgnoringCase() {
        for (String hindi : List.of("hi", "HI", " hi-IN ", "hi-in", "hindi", "Hindi", "हिन्दी", "हिंदी", " हिंदी ")) {
            assertThat(HoldingMessages.text(hindi)).as(hindi).isEqualTo(HoldingMessages.HINDI);
        }
        for (String english : new String[] {null, "", "en", "English", "hin", "hi_IN", "Hinglish", "हिंदी भाषा"}) {
            assertThat(HoldingMessages.text(english))
                    .as(String.valueOf(english))
                    .isEqualTo(HoldingMessages.ENGLISH);
        }
        assertThat(HoldingMessages.ENGLISH)
                .isEqualTo("Thanks for your message. A member of our team will reply to you here.");
        assertThat(HoldingMessages.HINDI)
                .isEqualTo("आपके संदेश के लिए धन्यवाद। हमारी टीम का कोई सदस्य यहीं आपको जवाब देगा।");
    }

    @Test
    void W5_itFollowsTheClientsLatestTextOnlyWhenTheBusinessRepliesInTheClientsLanguage() {
        record Case(boolean setting, String locale, List<String> texts, String expected) {}
        for (Case example : List.of(
                new Case(true, null, List.of("मुझे शूट चाहिए"), HoldingMessages.HINDI),
                new Case(true, "en", List.of("Hello", "2 दिन बाद"), HoldingMessages.HINDI),
                new Case(false, null, List.of("मुझे शूट चाहिए"), HoldingMessages.ENGLISH),
                new Case(true, null, List.of("मुझे शूट चाहिए", "In English please"), HoldingMessages.ENGLISH),
                new Case(true, null, List.of("mujhe shoot chahiye"), HoldingMessages.ENGLISH),
                new Case(true, "hi", List.of("mujhe shoot chahiye"), HoldingMessages.HINDI),
                new Case(true, null, List.of("५०।"), HoldingMessages.ENGLISH),
                new Case(true, null, List.of("எனக்கு ஒரு ஷூட் வேண்டும்"), HoldingMessages.ENGLISH),
                new Case(true, null, List.of(), HoldingMessages.ENGLISH))) {
            Shop shop = shop(PARAMS);
            admin.sql("""
                            update northstar.tenants set locale = :locale, reply_in_client_language = :setting
                            where id = :id""")
                    .param("locale", example.locale())
                    .param("setting", example.setting())
                    .param("id", shop.tenant())
                    .update();
            Lead lead = qualifyingLead(shop);
            example.texts().forEach(text -> stored(shop, lead, "in", "text", text));
            // Neither the business's own words nor a button's title or a caption is the client's text.
            stored(shop, lead, "out", "text", "नमस्ते");
            stored(shop, lead, "in", "interactive", "हाँ");
            stored(shop, lead, "in", "image", "ऐसा");

            escalate(shop, lead, lead.entry(), "complaint");

            assertThat(body(messageOf(onlyHolding(lead))))
                    .as(example.toString())
                    .isEqualTo(example.expected());
        }
    }

    @Test
    void W5_theClientsScriptWinsOverTheStepsLanguage() {
        Shop shop = shop("{\"required_fields\": [\"service\"], \"language\": \"English\"}");
        admin.sql("update northstar.tenants set reply_in_client_language = true where id = :id")
                .param("id", shop.tenant())
                .update();
        Lead lead = qualifyingLead(shop);
        stored(shop, lead, "in", "text", "मुझे शूट चाहिए");

        escalate(shop, lead, lead.entry(), "complaint");

        assertThat(body(messageOf(onlyHolding(lead)))).isEqualTo(HoldingMessages.HINDI);
    }

    @Test
    void P9_anotherBusinesssSettingAndMessagesNeverChooseItsLanguage() {
        Shop shop = shop(PARAMS);
        Shop other = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        Lead theirs = qualifyingLead(other);
        stored(shop, lead, "in", "text", "मुझे शूट चाहिए");
        stored(other, theirs, "in", "text", "I need a shoot");
        admin.sql("update northstar.tenants set reply_in_client_language = true where id = :id")
                .param("id", other.tenant())
                .update();

        escalate(shop, lead, lead.entry(), "complaint");
        escalate(other, theirs, theirs.entry(), "complaint");

        assertThat(body(messageOf(onlyHolding(lead)))).isEqualTo(HoldingMessages.ENGLISH);
        assertThat(body(messageOf(onlyHolding(theirs)))).isEqualTo(HoldingMessages.ENGLISH);
        assertThat(inDevanagari(other, lead))
                .as("another business's conversation has no text here")
                .isFalse();
        assertThat(inDevanagari(shop, lead)).isTrue();
    }

    @Test
    void P10_readingTheClientsScriptNeedsATenantContextAndTheSystemActor() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        assertThatThrownBy(() -> transactions.execute(status -> contacts.latestTextInDevanagari(lead.conversation())))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> asOwner(
                        shop,
                        () -> transactions.execute(status -> contacts.latestTextInDevanagari(lead.conversation()))))
                .isInstanceOf(IllegalStateException.class);
    }

    // Withdrawn once it would be untrue

    @Test
    void aHandBackWithdrawsOneNotYetSent() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        asOwner(shop, () -> transactions.execute(status -> automation.pause()));
        escalate(shop, lead, lead.entry(), "complaint");
        UUID send = onlyHolding(lead);
        executeAction.run(new ExecuteAction(shop.tenant(), send));
        assertThat(actionState(send)).startsWith("paused|");

        handBack(shop, lead);

        assertThat(cancelReason(send)).isEqualTo("cancelled|stage_changed");
        assertThat(message(messageOf(send))).endsWith("|failed");
        HeldAutomation.Released released = asOwner(
                shop,
                () -> transactions.execute(status -> {
                    automation.resume();
                    return held.release();
                }));
        assertThat(released).isEqualTo(new HeldAutomation.Released(0, 0));
        assertThat(whatsApp.sent(messageOf(send))).isEmpty();
    }

    @Test
    void aMembersReplyWithdrawsOneNotYetSentInItsOwnTransaction() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        asOwner(shop, () -> transactions.execute(status -> automation.pause()));
        escalate(shop, lead, lead.entry(), "complaint");
        UUID send = onlyHolding(lead);
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        UUID reply = asStaff(
                        shop,
                        () -> messages.queueStaffReply(
                                lead.conversation(), new OutboundContent.Text("Test staff reply"), "test-reply-key"))
                .action()
                .id();

        assertThat(cancelReason(send)).isEqualTo("cancelled|member_replied");
        assertThat(admin.sql("select status || '|' || coalesce(error_code, '') from northstar.messages where id = :id")
                        .param("id", messageOf(send))
                        .query(String.class)
                        .single())
                .isEqualTo("failed|member_replied");
        assertThat(actionState(reply)).as("the member's reply itself goes on").startsWith("pending|");
        int again =
                asStaff(shop, () -> transactions.execute(status -> holding.withdrawForMemberMessage(lead.contact())));
        assertThat(again).as("nothing more to withdraw").isZero();
    }

    @Test
    void aSentOneIsNeverWithdrawn() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        escalate(shop, lead, lead.entry(), "complaint");
        UUID send = onlyHolding(lead);
        executeAction.run(new ExecuteAction(shop.tenant(), send));

        asOwner(
                shop,
                () -> messages.queueStaffReply(
                        lead.conversation(), new OutboundContent.Text("Test staff reply"), "test-reply-key"));
        handBack(shop, lead);

        assertThat(actionState(send)).startsWith("succeeded|");
        assertThat(whatsApp.sent(messageOf(send))).hasSize(1);
    }

    @Test
    void aTakeOverCancelsOneStillQueued() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        escalate(shop, lead, lead.entry(), "complaint");
        UUID send = onlyHolding(lead);

        asOwner(
                shop,
                () -> transactions.execute(status -> {
                    ConversationControl.TakeOver taken = control.takeOver(lead.conversation());
                    return messages.cancelQueuedSends(
                            taken.queuedAutomatedMessages(), EngineEvents.StaffActionKind.TAKE_OVER.reason());
                }));

        assertThat(cancelReason(send)).isEqualTo("cancelled|conversation_taken_over");
    }

    // Isolation

    @Test
    void P9_anotherBusinesssMemberWithdrawsNothingOfThisOne() {
        Shop shop = shop(PARAMS);
        Shop other = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        Lead theirs = qualifyingLead(other);
        escalate(shop, lead, lead.entry(), "complaint");
        UUID send = onlyHolding(lead);

        int withdrawn =
                asOwner(other, () -> transactions.execute(status -> holding.withdrawForMemberMessage(lead.contact())));
        asOwner(
                other,
                () -> messages.queueStaffReply(
                        theirs.conversation(), new OutboundContent.Text("Test staff reply"), "test-reply-key"));

        assertThat(withdrawn).isZero();
        assertThat(actionState(send)).startsWith("pending|");
    }

    @Test
    void P10_withdrawingNeedsATenantContextAndAMember() {
        Shop shop = shop(PARAMS);
        Lead lead = qualifyingLead(shop);
        assertThatThrownBy(() -> transactions.execute(status -> holding.withdrawForMemberMessage(lead.contact())))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> SystemScope.call(
                        shop.tenant(),
                        () -> transactions.execute(status -> holding.withdrawForMemberMessage(lead.contact()))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void logsCarryIdsAndCodesButNeverTheText(CapturedOutput output) {
        Shop shop = shop("{\"required_fields\": [\"service\"], \"language\": \"hi\"}");
        Lead lead = qualifyingLead(shop);
        Lead closed = qualifyingLead(shop);
        admin.sql("""
                        update northstar.conversations
                        set last_inbound_at = now() - interval '2 days', last_contact_message_at = now() - interval '2 days'
                        where id = :id""").param("id", closed.conversation()).update();

        escalate(shop, lead, lead.entry(), "complaint");
        escalate(shop, closed, closed.entry(), "complaint");

        assertThat(output.getOut())
                .contains("engine.holding_message lead_id=" + lead.id())
                .contains("outcome=queued action_id=" + onlyHolding(lead))
                .contains("engine.holding_message lead_id=" + closed.id())
                .contains("outcome=window_closed action_id=null")
                .doesNotContain(HoldingMessages.HINDI)
                .doesNotContain(HoldingMessages.ENGLISH);
    }

    // Fixtures

    private record Shop(UUID tenant, UUID ownerUser, UUID ownerMembership, UUID staffUser, UUID staff, UUID version) {}

    private record Lead(UUID id, UUID contact, UUID conversation, UUID entry) {}

    /** A business in automatic mode, connected to WhatsApp, with a staff member and the config's version. */
    private Shop shop(String params) {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        data.approvalMode(tenant, false);
        UUID staffUser = data.user();
        UUID staff = data.membership(tenant, staffUser, "staff", "active");
        connect(tenant);
        UUID version = data.workflow(tenant, CONFIG.formatted(params)).versionId();
        return new Shop(tenant, owner.userId(), owner.membershipId(), staffUser, staff, version);
    }

    /** A new client of the shop, whose conversation is the staff member's and whose window is open. */
    private Lead newLead(Shop shop) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, shop.staff());
        admin.sql("""
                        update northstar.conversations
                        set last_inbound_at = now() - interval '1 hour', last_contact_message_at = now() - interval '1 hour'
                        where id = :id""").param("id", conversation).update();
        UUID lead = data.lead(shop.tenant(), shop.version(), contact, conversation, shop.staff());
        UUID entry = UUID.randomUUID();
        admin.sql("update northstar.leads set stage_entry_id = :entry where id = :id")
                .param("entry", entry)
                .param("id", lead)
                .update();
        return new Lead(lead, contact, conversation, entry);
    }

    /** A lead already in Qualifying, in a stage entry, talking to the AI. */
    private Lead qualifyingLead(Shop shop) {
        Lead lead = newLead(shop);
        admin.sql("update northstar.leads set stage = 'qualifying' where id = :id")
                .param("id", lead.id())
                .update();
        return lead;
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

    private boolean inDevanagari(Shop shop, Lead lead) {
        Boolean found = SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> contacts.latestTextInDevanagari(lead.conversation())));
        return Boolean.TRUE.equals(found);
    }

    /** A stored message and nothing else: no event, no turn. */
    private void stored(Shop shop, Lead lead, String direction, String type, String text) {
        boolean in = direction.equals("in");
        admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, direction, sender_type, provider_message_id, type, body, status,
                           sent_at, created_at)
                        values (:t, :c, :direction, :sender, :wamid, :type, :body, :status, now(), clock_timestamp())""")
                .param("t", shop.tenant())
                .param("c", lead.conversation())
                .param("direction", direction)
                .param("sender", in ? "contact" : "ai")
                .param("wamid", "wamid.TEST" + UUID.randomUUID())
                .param("type", type)
                .param("body", text)
                .param("status", in ? null : "sent")
                .update();
    }

    /** The client writes, as the inbound job stores and records it, and the engine processes the lead's events. */
    private void clientWrites(Shop shop, Lead lead, String text) {
        UUID message = admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, direction, sender_type, provider_message_id, type, body, sent_at,
                           created_at)
                        values (:t, :c, 'in', 'contact', :wamid, 'text', :body, now(), clock_timestamp())
                        returning id""")
                .param("t", shop.tenant())
                .param("c", lead.conversation())
                .param("wamid", "wamid.TEST" + UUID.randomUUID())
                .param("body", text)
                .query(UUID.class)
                .single();
        admin.sql("""
                        update northstar.conversations set last_inbound_at = now(), last_contact_message_at = now()
                        where id = :id""").param("id", lead.conversation()).update();
        SystemScope.call(shop.tenant(), () -> {
            transactions.executeWithoutResult(status -> events.recordMessageReceived(new EngineEvents.MessageReceived(
                    "wamid.EVENT" + UUID.randomUUID(),
                    lead.id(),
                    EngineEvents.LeadOutcome.JOINED,
                    UUID.randomUUID(),
                    lead.contact(),
                    lead.conversation(),
                    message,
                    "text",
                    Instant.now())));
            return null;
        });
        settle(shop, lead);
    }

    /** Runs the turn now, ahead of its wait, as its job would once it is due, then the engine on what it recorded. */
    private void runTurn(Shop shop, Lead lead, UUID turn) {
        admin.sql("update northstar.actions set next_attempt_at = now() where id = :id and status = 'pending'")
                .param("id", turn)
                .update();
        executeAction.run(new ExecuteAction(shop.tenant(), turn));
        settle(shop, lead);
    }

    /** Processes the lead's events in order, as the engine's jobs would. */
    private void settle(Shop shop, Lead lead) {
        for (int round = 0; round < 20; round++) {
            List<UUID> waiting =
                    admin.sql("""
                            select id from northstar.events
                            where lead_id = :lead and processed_at is null order by received_at, id""").param("lead", lead.id()).query(UUID.class).list();
            if (waiting.isEmpty()) return;
            waiting.forEach(event -> process(shop, event));
        }
    }

    /** The AI's hand-over for this stage entry, recorded as a turn records it and processed: returns the event. */
    private UUID escalate(Shop shop, Lead lead, UUID entry, String reason) {
        UUID action = UUID.randomUUID();
        SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status ->
                        events.recordEscalation(new EngineEvents.Escalation(lead.id(), entry, action, reason))));
        UUID event = admin.sql("select id from northstar.events where payload->>'action_id' = :action")
                .param("action", action.toString())
                .query(UUID.class)
                .single();
        process(shop, event);
        return event;
    }

    /** A member hands the lead back, as the engine hears of it. */
    private void handBack(Shop shop, Lead lead) {
        process(
                shop,
                store(
                        shop,
                        lead,
                        "staff.action",
                        "{\"action\": \"hand_back\", \"membership_id\": \"" + shop.ownerMembership() + "\"}"));
    }

    private UUID store(Shop shop, Lead lead, String type, String payload) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload)
                        values (:t, :lead, :type, :key, cast(:payload as jsonb)) returning id""")
                .param("t", shop.tenant())
                .param("lead", lead.id())
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .param("payload", payload)
                .query(UUID.class)
                .single();
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private <T> T asOwner(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.ownerUser(), Role.ADMIN), work::get);
    }

    private <T> T asStaff(Shop shop, Supplier<T> work) {
        return TenantScope.call(new TenantContext(shop.tenant(), shop.staffUser(), Role.STAFF), work::get);
    }

    private String key(UUID action) {
        return admin.sql("select idempotency_key from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    private String outcome(UUID event) {
        return admin.sql("select outcome from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private String stage(Lead lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead.id())
                .query(String.class)
                .single();
    }

    private UUID entry(Lead lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead.id())
                .query(UUID.class)
                .single();
    }

    /** needs_human|automation_paused of the lead's conversation. */
    private String conversation(Lead lead) {
        return admin.sql("select needs_human || '|' || automation_paused from northstar.conversations where id = :id")
                .param("id", lead.conversation())
                .query(String.class)
                .single();
    }

    /**
     * The lead's holding messages, oldest first: key|status|cancel reason|stage entry|no step|no approval|recipient.
     */
    private List<String> holdings(Lead lead) {
        return admin.sql("""
                        select idempotency_key || '|' || status || '|' || coalesce(cancel_reason, '') || '|'
                               || stage_entry_id || '|' || (step_index is null and step_action is null) || '|'
                               || (approval is null) || '|' || recipient_contact_id
                        from northstar.actions
                        where lead_id = :lead and idempotency_key like 'holding:%'
                        order by created_at, id""").param("lead", lead.id()).query(String.class).list();
    }

    private UUID onlyHolding(Lead lead) {
        return admin.sql("select id from northstar.actions where lead_id = :lead and idempotency_key like 'holding:%'")
                .param("lead", lead.id())
                .query(UUID.class)
                .single();
    }

    private UUID messageOf(UUID action) {
        return admin.sql("select cast(payload ->> 'messageId' as uuid) from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
                .single();
    }

    /** direction|sender type|lead|type|body|status. */
    private String message(UUID message) {
        return admin.sql("""
                        select direction || '|' || sender_type || '|' || lead_id || '|' || type || '|' || body || '|'
                               || status
                        from northstar.messages where id = :id""").param("id", message).query(String.class).single();
    }

    private String body(UUID message) {
        return admin.sql("select body from northstar.messages where id = :id")
                .param("id", message)
                .query(String.class)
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
}
