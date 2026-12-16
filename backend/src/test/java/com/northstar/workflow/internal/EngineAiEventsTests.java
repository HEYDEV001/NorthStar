package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.EngineEvents;
import com.northstar.workflow.EngineEvents.Escalation;
import com.northstar.workflow.EngineEvents.FieldsExtracted;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * An AI turn's two events (step 4.4a, workflow-spec.md section 6), recorded through {@link EngineEvents} and processed
 * by the engine against Postgres with RLS on: each recorded once per turn (P1), the hand-over to Needs Human from any
 * open stage, an event for an earlier stage entry moving nothing, and a paused conversation.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EngineAiEventsTests {

    private static final UUID NONE = new UUID(0, 0);

    private final EngineEvents events;
    private final ProcessEngineEventHandler job;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    EngineAiEventsTests(
            @Autowired EngineEvents events,
            @Autowired ProcessEngineEventHandler job,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.events = events;
        this.job = job;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private record Enquiry(TestData.Member owner, UUID conversation, UUID lead, UUID entry) {

        UUID tenant() {
            return owner.tenantId();
        }
    }

    /** A lead in this stage of the config, in a stage entry, with a conversation. */
    private Enquiry enquiry(String config, String stage) {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID version = data.workflow(tenant, config).versionId();
        UUID contact = data.contact(tenant);
        UUID conversation = data.conversation(tenant, contact, null);
        UUID lead = data.lead(tenant, version, contact, conversation, null);
        UUID entry = UUID.randomUUID();
        admin.sql("update northstar.leads set stage = :stage, stage_entry_id = :entry where id = :id")
                .param("stage", stage)
                .param("entry", entry)
                .param("id", lead)
                .update();
        return new Enquiry(owner, conversation, lead, entry);
    }

    private Enquiry enquiry(String stage) {
        return enquiry(StageMoveConfigs.revision1(), stage);
    }

    // Recording

    @Test
    void P1_aTurnsEventsAreRecordedOnceWithIdsAndAFixedReasonOnly() {
        Enquiry enquiry = enquiry("qualifying");
        UUID action = UUID.randomUUID();
        FieldsExtracted extracted = new FieldsExtracted(enquiry.lead(), enquiry.entry(), action);
        Escalation escalation = new Escalation(enquiry.lead(), enquiry.entry(), action, "complaint");

        assertThat(asSystem(enquiry, () -> events.recordFieldsExtracted(extracted)))
                .isTrue();
        assertThat(asSystem(enquiry, () -> events.recordFieldsExtracted(extracted)))
                .isFalse();
        assertThat(asSystem(enquiry, () -> events.recordEscalation(escalation))).isTrue();
        assertThat(asSystem(enquiry, () -> events.recordEscalation(escalation))).isFalse();

        assertThat(admin.sql("""
                                select type || '|' || dedupe_key || '|' || (payload->>'action_id') || '|'
                                       || (payload->>'stage_entry_id') || '|' || coalesce(payload->>'reason', '') || '|'
                                       || (select count(*) from jsonb_object_keys(payload))
                                from northstar.events where lead_id = :lead order by received_at, type""")
                        .param("lead", enquiry.lead())
                        .query(String.class)
                        .list())
                .containsExactlyInAnyOrder(
                        "ai.fields_extracted|ai.fields_extracted:" + enquiry.lead() + ":" + action + "|" + action + "|"
                                + enquiry.entry() + "||2",
                        "ai.escalation|ai.escalation:" + enquiry.lead() + ":" + action + "|" + action + "|"
                                + enquiry.entry() + "|complaint|3");
    }

    @Test
    void onlyTheSystemActorRecordsThemAndAReasonIsAFixedCode() {
        Enquiry enquiry = enquiry("qualifying");
        FieldsExtracted extracted = new FieldsExtracted(enquiry.lead(), enquiry.entry(), UUID.randomUUID());
        assertThatThrownBy(() -> TenantScope.call(
                        new TenantContext(enquiry.tenant(), enquiry.owner().userId(), Role.ADMIN),
                        () -> transactions.execute(status -> events.recordFieldsExtracted(extracted))))
                .isInstanceOf(IllegalStateException.class);
        for (String reason : new String[] {null, "", "The client is angry", "Complaint"}) {
            assertThatThrownBy(() -> new Escalation(enquiry.lead(), enquiry.entry(), UUID.randomUUID(), reason))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // The hand-over

    @Test
    void anEscalationHandsTheLeadToAPersonFromNewAndFromQualifyingWithItsReason() {
        for (String stage : List.of("new", "qualifying", "scored")) {
            Enquiry enquiry = enquiry(stage);
            UUID event = escalate(enquiry, enquiry.entry(), "negotiation");

            assertThat(outcome(event)).as(stage).isEqualTo("moved");
            assertThat(lead(enquiry)).isEqualTo("needs_human|" + stage + "|1");
            assertThat(lastMove(enquiry))
                    .isEqualTo(
                            "needs_human|ai|events|" + event + "|" + stage + ">needs_human|ai.escalation|negotiation");
            assertThat(admin.sql("""
                                    select needs_human::text || '|' || automation_paused
                                    from northstar.conversations where id = :id""")
                            .param("id", enquiry.conversation())
                            .query(String.class)
                            .single())
                    .as("flagged in the inbox, and the AI stops")
                    .isEqualTo("true|true");
        }
    }

    @Test
    void anExitOnTheEscalationIsNeverFollowedInsteadOfAPerson() {
        String config = StageMoveConfigs.revision1()
                .replace("\"on\": \"ai.fields_extracted\"", "\"on\": \"ai.escalation\"")
                .replace(", \"if\": {\"all_required_fields\": true}", "");
        assertThat(config).contains("{\"to\": \"scored\", \"on\": \"ai.escalation\"}");
        Enquiry enquiry = enquiry(config, "qualifying");

        assertThat(outcome(escalate(enquiry, enquiry.entry(), "asked_for_person")))
                .isEqualTo("moved");
        assertThat(lead(enquiry)).isEqualTo("needs_human|qualifying|1");
    }

    @Test
    void aHandBackReturnsTheLeadToTheSameEntryWhereALaterTurnsEventsCount() {
        Enquiry enquiry = enquiry("qualifying");
        escalate(enquiry, enquiry.entry(), "low_confidence");
        UUID away = extract(enquiry, enquiry.entry());
        assertThat(outcome(away))
                .as("the lead is in Needs Human's own entry now")
                .isEqualTo("stale_entry");

        UUID handBack = store(
                enquiry,
                "staff.action",
                "{\"action\": \"hand_back\", \"membership_id\": \""
                        + enquiry.owner().membershipId() + "\"}");
        process(enquiry, handBack);
        assertThat(lead(enquiry)).isEqualTo("qualifying||2");

        fillRequiredFields(enquiry);
        assertThat(outcome(extract(enquiry, enquiry.entry()))).isEqualTo("moved");
        assertThat(lead(enquiry)).isEqualTo("scored||3");
        assertThat(lastMove(enquiry)).startsWith("exit|ai|events|");
    }

    // Late, and while paused

    @Test
    void anEventForAnEarlierStageEntryMovesNothing() {
        Enquiry enquiry = enquiry("qualifying");
        fillRequiredFields(enquiry);

        UUID earlier = UUID.randomUUID();
        assertThat(outcome(extract(enquiry, earlier))).isEqualTo("stale_entry");
        assertThat(outcome(escalate(enquiry, earlier, "complaint"))).isEqualTo("stale_entry");
        UUID unnamed = store(enquiry, "ai.fields_extracted", "{}");
        process(enquiry, unnamed);
        assertThat(outcome(unnamed)).isEqualTo("stale_entry");
        assertThat(lead(enquiry)).isEqualTo("qualifying||0");

        // A lead that entered its stage before step 3.5a has no entry, so no turn's event is for it.
        admin.sql("update northstar.leads set stage_entry_id = null where id = :id")
                .param("id", enquiry.lead())
                .update();
        assertThat(outcome(escalate(enquiry, NONE, "complaint"))).isEqualTo("stale_entry");
        assertThat(lead(enquiry)).isEqualTo("qualifying||0");
    }

    @Test
    void whileTheConversationIsTakenOverNeitherMovesTheLead() {
        Enquiry enquiry = enquiry("qualifying");
        fillRequiredFields(enquiry);
        admin.sql("""
                        update northstar.conversations
                        set automation_paused = true, taken_over_by_membership_id = :m, taken_over_at = now()
                        where id = :id""")
                .param("m", enquiry.owner().membershipId())
                .param("id", enquiry.conversation())
                .update();

        assertThat(outcome(extract(enquiry, enquiry.entry()))).isEqualTo("automation_paused");
        assertThat(outcome(escalate(enquiry, enquiry.entry(), "complaint"))).isEqualTo("automation_paused");
        assertThat(lead(enquiry)).isEqualTo("qualifying||0");
    }

    // Helpers

    private UUID escalate(Enquiry enquiry, UUID entry, String reason) {
        UUID action = UUID.randomUUID();
        asSystem(enquiry, () -> events.recordEscalation(new Escalation(enquiry.lead(), entry, action, reason)));
        return processTurns(enquiry, action);
    }

    private UUID extract(Enquiry enquiry, UUID entry) {
        UUID action = UUID.randomUUID();
        asSystem(enquiry, () -> events.recordFieldsExtracted(new FieldsExtracted(enquiry.lead(), entry, action)));
        return processTurns(enquiry, action);
    }

    private UUID processTurns(Enquiry enquiry, UUID action) {
        UUID event = admin.sql("select id from northstar.events where payload->>'action_id' = :action")
                .param("action", action.toString())
                .query(UUID.class)
                .single();
        process(enquiry, event);
        return event;
    }

    private UUID store(Enquiry enquiry, String type, String payload) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload)
                        values (:t, :lead, :type, :key, cast(:payload as jsonb)) returning id""")
                .param("t", enquiry.tenant())
                .param("lead", enquiry.lead())
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .param("payload", payload)
                .query(UUID.class)
                .single();
    }

    /** As a worker thread runs it: with no web request bound (the system context refuses one). */
    private void process(Enquiry enquiry, UUID event) {
        RequestAttributes bound = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.resetRequestAttributes();
        try {
            job.run(new ProcessEngineEvent(enquiry.tenant(), event));
        } finally {
            if (bound != null) RequestContextHolder.setRequestAttributes(bound);
        }
    }

    private <T> T asSystem(Enquiry enquiry, Supplier<T> work) {
        return SystemScope.call(enquiry.tenant(), () -> transactions.execute(status -> work.get()));
    }

    private void fillRequiredFields(Enquiry enquiry) {
        admin.sql("""
                        update northstar.leads
                        set service = 'Car shoot', event_date = '2099-12-14', event_time = '10:00', location = 'Pune',
                            budget_paise = 2000000
                        where id = :id""").param("id", enquiry.lead()).update();
    }

    private String outcome(UUID event) {
        return admin.sql("select outcome from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    /** stage|previous_stage|version */
    private String lead(Enquiry enquiry) {
        return admin.sql("""
                        select stage || '|' || coalesce(previous_stage, '') || '|' || version
                        from northstar.leads where id = :id""").param("id", enquiry.lead()).query(String.class).single();
    }

    /** summary|actor|ref table|ref|from>to|trigger|reason of the latest stage change. */
    private String lastMove(Enquiry enquiry) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || ref_table || '|' || ref_id || '|'
                               || (data->>'from') || '>' || (data->>'to') || '|' || (data->>'trigger') || '|'
                               || coalesce(data->>'reason', '')
                        from northstar.timeline_events where lead_id = :lead and type = 'stage_changed'
                        order by occurred_at desc, id desc limit 1""").param("lead", enquiry.lead()).query(String.class).single();
    }
}
