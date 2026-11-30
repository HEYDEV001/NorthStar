package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.ApiException;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.EngineEvents.LeadOutcome;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.Workflows;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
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
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Versions in format v2 run by the engine (step 3.4c, workflow-spec.md sections 6, 7 and 15) against Postgres with RLS
 * on, through the event processor: exits on one event told apart by its fields, read from the recorded payload; an exit
 * on lead.created; the amount due, unknown until Phase 5, stopping the engine; a member's move, which has no event; and
 * a lead on a format v1 version keeping its rules after a format v2 version is published (W36).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class EngineFormatV2Tests {

    /** A config format v2 accepts, with exits on event fields and on the amount due. */
    static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New",
                "exits": [{"to": "qualifying", "on": "lead.created"},
                          {"to": "qualifying", "on": "message.received",
                           "if": {"all": [{"eq": ["event.lead", "opened"]}, {"eq": ["event.message_type", "text"]}]}},
                          {"to": "needs_human", "on": "message.received"}]},
               {"key": "qualifying", "name": "Qualifying",
                "steps": [{"type": "qualify", "params": {"required_fields": ["service"]}}],
                "exits": [{"to": "scored", "on": "ai.fields_extracted", "if": {"all_required_fields": true}}]},
               {"key": "scored", "name": "Scored", "steps": [{"type": "score"}],
                "exits": [{"to": "quoted", "on": "staff.action"}]},
               {"key": "quoted", "name": "Quoted", "steps": [{"type": "schedule"}, {"type": "quote"}],
                "exits": [{"to": "negotiating", "on": "button.clicked", "if": {"eq": ["event.button", "request_changes"]}},
                          {"to": "payment_pending", "on": "button.clicked", "if": {"eq": ["event.button", "accept"]}}]},
               {"key": "negotiating",
                "exits": [{"to": "quoted", "on": "button.clicked", "if": {"not": {"eq": ["event.button", "accept"]}}}]},
               {"key": "payment_pending", "name": "Payment pending",
                "exits": [{"to": "in_progress", "on": "staff.action", "if": {"eq": ["event.action", "mark_started"]}}]},
               {"key": "in_progress", "name": "In progress", "steps": [{"type": "job"}],
                "exits": [{"to": "balance_pending", "on": "staff.action",
                           "if": {"all": [{"eq": ["event.action", "mark_done"]}, {"gt": ["amount_due", 0]}]}},
                          {"to": "completed", "on": "staff.action",
                           "if": {"all": [{"eq": ["event.action", "mark_done"]}, {"eq": ["amount_due", 0]}]}},
                          {"to": "needs_human", "on": "staff.action"}]},
               {"key": "balance_pending", "name": "Balance pending",
                "exits": [{"to": "completed", "on": "payment.captured", "if": {"lte": ["amount_due", 0]}}]},
               {"key": "completed"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    /** A config format v1 accepts, whose Quoted has one exit on a tap, with no condition. */
    static final String V1_CONFIG = """
            {"schema_version": 1, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "quoted", "on": "message.received"}]},
               {"key": "quoted", "name": "Quoted", "exits": [{"to": "payment_pending", "on": "button.clicked"}]},
               {"key": "payment_pending", "name": "Payment pending"},
               {"key": "needs_human"}
             ]}""";

    private final ProcessEngineEventHandler job;
    private final EngineEvents events;
    private final LeadMoves moves;
    private final Workflows workflows;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    EngineFormatV2Tests(
            @Autowired ProcessEngineEventHandler job,
            @Autowired EngineEvents events,
            @Autowired LeadMoves moves,
            @Autowired Workflows workflows,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.events = events;
        this.moves = moves;
        this.workflows = workflows;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private record Shop(UUID tenant, TestData.Member owner, UUID version) {}

    private Shop shop(String config) {
        TestData.Member owner = data.member("admin");
        return new Shop(
                owner.tenantId(), owner, data.workflow(owner.tenantId(), config).versionId());
    }

    @Test
    void theConfigsAreOnesTheirFormatsAccept() {
        assertThat(ConfigValidator.validate(ConfigJson.stored(CONFIG), "shoot_production"))
                .isEmpty();
        assertThat(ConfigValidator.validate(ConfigJson.stored(V1_CONFIG), "shoot_production"))
                .isEmpty();
    }

    @Test
    void exitsOnOneEventAreToldApartByTheFieldsItsPayloadCarries() {
        Shop shop = shop(CONFIG);
        UUID changes = lead(shop, "quoted");
        UUID accepted = lead(shop, "quoted");
        UUID bare = lead(shop, "quoted");
        UUID notACode = lead(shop, "quoted");
        UUID changesTap = event(shop, changes, "button.clicked", "{\"button\": \"request_changes\"}");
        UUID acceptTap = event(shop, accepted, "button.clicked", "{\"button\": \"accept\"}");
        UUID bareTap = event(shop, bare, "button.clicked", "{}");
        UUID oddTap = event(shop, notACode, "button.clicked", "{\"button\": \"Accept me\"}");

        for (UUID tap : List.of(changesTap, acceptTap, bareTap, oddTap)) process(shop, tap);

        assertThat(outcome(changesTap)).isEqualTo("moved");
        assertThat(stage(changes)).as("the first exit's tap").isEqualTo("negotiating");
        assertThat(rows(changes)).containsExactly("events|" + changesTap + "|quoted>negotiating|button.clicked");
        assertThat(outcome(acceptTap)).isEqualTo("moved");
        assertThat(stage(accepted))
                .as("the first exit is false, the second true")
                .isEqualTo("payment_pending");
        assertThat(outcome(bareTap)).as("no field: missing, so both are false").isEqualTo("condition_false");
        assertThat(outcome(oddTap))
                .as("a value that is not a fixed code leaves the field missing")
                .isEqualTo("condition_false");
        assertThat(stage(bare)).isEqualTo("quoted");
        assertThat(stage(notACode)).isEqualTo("quoted");
    }

    @Test
    void aMessagesLeadAndTypeAreReadAsTheInboundPathRecordsThem() {
        Shop shop = shop(CONFIG);
        UUID opened = lead(shop, "new");
        UUID joined = lead(shop, "new");
        UUID photo = lead(shop, "new");

        UUID openedText = recordMessage(shop, opened, LeadOutcome.OPENED, "text");
        UUID joinedText = recordMessage(shop, joined, LeadOutcome.JOINED, "text");
        UUID openedImage = recordMessage(shop, photo, LeadOutcome.OPENED, "image");
        for (UUID message : List.of(openedText, joinedText, openedImage)) process(shop, message);

        assertThat(stage(opened)).as("a text that opened the lead").isEqualTo("qualifying");
        assertThat(stage(joined))
                .as("a message that joined it: the first exit is false")
                .isEqualTo("needs_human");
        assertThat(stage(photo)).as("an image: the first exit is false").isEqualTo("needs_human");
    }

    @Test
    void aLeadEnteredByHandMovesOnAtOnceAlongAnExitOnLeadCreated() {
        Shop shop = shop(CONFIG);
        UUID lead = lead(shop, "new");
        UUID created = event(
                shop,
                lead,
                "lead.created",
                "{\"origin\": \"manual\", \"membership_id\": \"" + shop.owner().membershipId() + "\"}");

        process(shop, created);

        assertThat(outcome(created)).isEqualTo("moved");
        assertThat(stage(lead)).isEqualTo("qualifying");
        assertThat(rows(lead)).containsExactly("events|" + created + "|new>qualifying|lead.created");
    }

    @Test
    void anAmountDueTheEngineCannotKnowYetStopsItAtThatExit(CapturedOutput output) {
        Shop shop = shop(CONFIG);
        UUID done = lead(shop, "in_progress");
        // A value in the lead's column, which the engine never reads: the amount due is calculated (Phase 5).
        admin.sql("update northstar.leads set amount_due_paise = 0 where id = :id")
                .param("id", done)
                .update();
        UUID reassigned = lead(shop, "in_progress");
        UUID markDone = event(shop, done, "staff.action", staffAction("mark_done", shop));
        UUID reassign = event(shop, reassigned, "staff.action", staffAction("reassign", shop));

        process(shop, markDone);
        process(shop, reassign);

        assertThat(outcome(markDone)).isEqualTo("condition_unknown");
        assertThat(stage(done))
                .as("stopped at the first exit: the later one with no if is not taken")
                .isEqualTo("in_progress");
        assertThat(rows(done)).isEmpty();
        assertThat(output.getAll())
                .contains("lead.exit_not_taken lead_id=" + done + " event=staff.action reason=condition_unknown");
        assertThat(outcome(reassign))
                .as("another action makes both amount conditions false at their first part")
                .isEqualTo("moved");
        assertThat(stage(reassigned)).isEqualTo("needs_human");
    }

    @Test
    void aMembersMoveHasNoEventSoAnExitThatDependsOnOneIsNotMetWithoutAnAdminsForce() {
        Shop shop = shop(CONFIG);
        UUID quoted = lead(shop, "quoted");
        UUID negotiating = lead(shop, "negotiating");
        UUID working = lead(shop, "in_progress");
        UUID tapped = lead(shop, "negotiating");

        assertThat(attempt(() -> asAdmin(
                        shop, () -> moves.move(quoted, "payment_pending", 0, MoveReason.CLIENT_REQUEST, false))))
                .as("its only exit compares the tap's button")
                .isEqualTo("exit_condition_not_met");
        assertThat(attempt(() ->
                        asAdmin(shop, () -> moves.move(negotiating, "quoted", 0, MoveReason.CLIENT_REQUEST, false))))
                .as("not(event.button = accept): with no event the comparison is unknown, and not of it stays unknown")
                .isEqualTo("exit_condition_not_met");
        assertThat(attempt(() ->
                        asAdmin(shop, () -> moves.move(working, "completed", 0, MoveReason.CLIENT_REQUEST, false))))
                .as("an amount due that cannot be known yet: unknown, so not met")
                .isEqualTo("exit_condition_not_met");
        assertThat(attempt(() ->
                        asAdmin(shop, () -> moves.move(negotiating, "quoted", 0, MoveReason.DATA_CORRECTION, true))))
                .as("an admin's forced move is the override")
                .isEqualTo("forced");
        assertThat(stage(negotiating)).isEqualTo("quoted");

        UUID tap = event(shop, tapped, "button.clicked", "{\"button\": \"request_changes\"}");
        process(shop, tap);
        assertThat(stage(tapped))
                .as("the same exit is the engine's on a tap that carries a button other than accept")
                .isEqualTo("quoted");
    }

    @Test
    void W36_aLeadOnAFormatV1VersionKeepsItsRulesAfterAFormatV2VersionIsPublished() {
        TestData.Member owner = data.member("admin");
        Shop shop = new Shop(owner.tenantId(), owner, null);
        UUID workflow = asAdmin(
                shop,
                () -> workflows.create("Test workflow", "shoot_production").id());
        Workflows.PublishedVersion first = publish(shop, workflow, V1_CONFIG);
        UUID onV1 = data.leadInStage(shop.tenant(), first.id(), null, "quoted", null);
        Workflows.PublishedVersion second = publish(shop, workflow, CONFIG);
        UUID onV2 = data.leadInStage(shop.tenant(), second.id(), null, "quoted", null);

        assertThat(second.version()).isEqualTo(2);
        assertThat(asAdmin(shop, () -> workflows.get(workflow).currentVersionId()))
                .as("new leads take format v2")
                .isEqualTo(second.id());
        UUID v1Tap = event(shop, onV1, "button.clicked", "{\"button\": \"request_changes\"}");
        UUID v2Tap = event(shop, onV2, "button.clicked", "{\"button\": \"request_changes\"}");
        process(shop, v1Tap);
        process(shop, v2Tap);

        assertThat(stage(onV1))
                .as("version 1's only exit on a tap, with no condition: format v1 rules")
                .isEqualTo("payment_pending");
        assertThat(stage(onV2)).as("version 2 tells Request Changes apart").isEqualTo("negotiating");
        assertThat(admin.sql("select workflow_version_id from northstar.leads where id = :id")
                        .param("id", onV1)
                        .query(UUID.class)
                        .single())
                .isEqualTo(first.id());
    }

    // Helpers

    private Workflows.PublishedVersion publish(Shop shop, UUID workflow, String config) {
        return asAdmin(shop, () -> {
            Workflows.DraftSaved draft = workflows.saveDraft(workflow, config);
            assertThat(draft.warnings()).isEmpty();
            return workflows.publish(workflow, draft.draftHash());
        });
    }

    /** An open lead in this stage for a new contact, with a conversation, on the shop's version. */
    private UUID lead(Shop shop, String stage) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, null);
        return admin.sql("""
                        insert into northstar.leads (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin)
                        values (:t, :contact, :conversation, :version, :stage, 'direct')
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", shop.version())
                .param("stage", stage)
                .query(UUID.class)
                .single();
    }

    /** An unprocessed event of the lead, stored as the table's owner a second ago. */
    private UUID event(Shop shop, UUID lead, String type, String payload) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, cast(:payload as jsonb), now() - interval '1 second')
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .param("payload", payload)
                .query(UUID.class)
                .single();
    }

    /** A message.received event as step 2.4b's inbound path records it, with this lead outcome and message type. */
    private UUID recordMessage(Shop shop, UUID lead, LeadOutcome outcome, String messageType) {
        UUID conversation = admin.sql("select conversation_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
        UUID contact = admin.sql("select contact_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
        String wamid = "wamid." + UUID.randomUUID();
        boolean recorded = SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(status -> events.recordMessageReceived(new EngineEvents.MessageReceived(
                        wamid,
                        lead,
                        outcome,
                        UUID.randomUUID(),
                        contact,
                        conversation,
                        UUID.randomUUID(),
                        messageType,
                        Instant.now()))));
        assertThat(recorded).isTrue();
        return admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", "message.received:" + wamid)
                .query(UUID.class)
                .single();
    }

    /** A staff.action payload for an action that reaches exits, by the owner. */
    private static String staffAction(String action, Shop shop) {
        return "{\"action\": \"" + action + "\", \"membership_id\": \""
                + shop.owner().membershipId() + "\"}";
    }

    private void process(Shop shop, UUID eventId) {
        RequestAttributes bound = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.resetRequestAttributes();
        try {
            job.run(new ProcessEngineEvent(shop.tenant(), eventId));
        } finally {
            if (bound != null) RequestContextHolder.setRequestAttributes(bound);
        }
    }

    private static String attempt(Supplier<LeadMoves.Moved> work) {
        try {
            return work.get().kind();
        } catch (ApiException refused) {
            return refused.code();
        }
    }

    private <T> T asAdmin(Shop shop, Supplier<T> work) {
        TenantContext context = new TenantContext(shop.tenant(), shop.owner().userId(), Role.ADMIN);
        return TenantScope.call(context, () -> transactions.execute(status -> work.get()));
    }

    private String outcome(UUID event) {
        return admin.sql("select outcome from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    /** ref table|ref|from>to|trigger of each timeline row, oldest first. */
    private List<String> rows(UUID lead) {
        return admin.sql("""
                        select coalesce(ref_table, '') || '|' || coalesce(ref_id::text, '') || '|'
                               || coalesce(data->>'from', '') || '>' || (data->>'to') || '|' || coalesce(data->>'trigger', '')
                        from northstar.timeline_events where lead_id = :lead and data->>'from' is not null
                        order by occurred_at, id""").param("lead", lead).query(String.class).list();
    }
}
