package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.ApiException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadTasks;
import com.northstar.workflow.internal.WorkflowResponses.MigratedLead;
import com.northstar.workflow.internal.WorkflowResponses.MigrationResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
 * An admin's migration of leads to the workflow's current version (step 3.11, W36; workflow-spec.md section 16),
 * through the service and the engine with fake step executors, against Postgres with RLS on: a migrated lead keeps its
 * stage in a new entry of the target version (P7), its old entry's timers and actions waiting for review are cancelled,
 * the target stage's steps are skipped and never run, its open tasks and their overdue timers stay, and the engine
 * starts the new entry's timers; every other outcome leaves the lead untouched; each lead is migrated on its own, so
 * one failing midway leaves the others migrated; the Idempotency-Key answers a repeat with the stored answer (P21).
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
@ExtendWith(OutputCaptureExtension.class)
class WorkflowMigrationTests {

    /** A message moves New to Work, whose quote step waits for review and whose follow-up starts; Review is v1's. */
    static final String V1 = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work", "steps": [{"type": "quote"}],
                "timers": [{"type": "follow_up", "after_hours": [4, 24], "max_attempts": 2}],
                "exits": [{"to": "done", "on": "button.clicked"}]},
               {"key": "review", "name": "Review"},
               {"key": "done", "name": "Done"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    /** Work's steps are a job step that opens a task and a quote; there is no Review. */
    static final String V2 = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work",
                "steps": [{"type": "job", "params": {"tasks": [{"title": "Work on version 2"}]}}, {"type": "quote"}],
                "timers": [{"type": "follow_up", "after_hours": [6, 24], "max_attempts": 2}],
                "exits": [{"to": "done", "on": "button.clicked"}]},
               {"key": "done", "name": "Done"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    private final WorkflowMigrationService migrations;
    private final ProcessEngineEventHandler engine;
    private final LeadTasks tasks;
    private final TransactionTemplate transactions;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;

    WorkflowMigrationTests(
            @Autowired WorkflowMigrationService migrations,
            @Autowired ProcessEngineEventHandler engine,
            @Autowired LeadTasks tasks,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.migrations = migrations;
        this.engine = engine;
        this.tasks = tasks;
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

    // A migrated lead

    @Test
    void W36_aMigratedLeadKeepsItsStageInANewEntryOfTheCurrentVersionAndNothingRunsOrIsSent(CapturedOutput output) {
        Shop shop = shop();
        UUID lead = inWork(shop);
        UUID oldEntry = entry(lead);
        int leadVersion = leadVersion(lead);
        UUID task = inTransaction(
                shop,
                () -> tasks.open(
                                lead,
                                "Call them back",
                                Instant.now().plus(2, ChronoUnit.DAYS),
                                shop.owner().membershipId(),
                                UUID.randomUUID())
                        .id());
        assertThat(action(lead, oldEntry)).isEqualTo("needs_review|");
        assertThat(timers(lead))
                .as("its draft's two approval reminders, its follow-up and its task's overdue timer")
                .containsExactlyInAnyOrder(
                        "approval_reminder|scheduled||none",
                        "approval_reminder|scheduled||none",
                        "follow_up|scheduled||current",
                        "task_overdue|scheduled||none");
        UUID v2 = data.publish(shop.tenant(), shop.workflow(), 2, V2);

        MigrationResponse answer = migrate(shop, 2, List.of(lead), null);

        assertThat(answer.targetVersion()).isEqualTo(2);
        assertThat(answer.leads()).containsExactly(new MigratedLead(lead, "migrated"));
        assertThat(answer.remaining()).isZero();
        assertThat(version(lead)).isEqualTo(v2);
        assertThat(stage(lead)).as("the same stage").isEqualTo("work");
        UUID newEntry = entry(lead);
        assertThat(newEntry).isNotEqualTo(oldEntry);
        assertThat(leadVersion(lead)).as("P7").isEqualTo(leadVersion + 1);
        assertThat(stageRow(lead, newEntry))
                .isEqualTo("migrated|staff|" + shop.owner().membershipId() + "|staff.action|work|work|" + v2 + "|"
                        + shop.version() + "|events");
        assertThat(audit(shop, lead)).containsExactly("lead.migrated|" + shop.version() + "|" + v2);
        assertThat(action(lead, oldEntry))
                .as("its old entry's action waiting for review")
                .isEqualTo("cancelled|migrated");
        assertThat(timers(lead))
                .as(
                        "its old entry's follow-up cancelled, its draft's reminders end with it; the task's overdue timer stays")
                .containsExactlyInAnyOrder(
                        "approval_reminder|cancelled|action_closed|none",
                        "approval_reminder|cancelled|action_closed|none",
                        "follow_up|cancelled|migrated|other",
                        "task_overdue|scheduled||none");
        assertThat(taskStatus(task)).isEqualTo("open");
        assertThat(runs(newEntry))
                .as("the target stage's steps are skipped")
                .containsExactly("0|job|skipped|migrated", "1|quote|skipped|migrated");
        assertThat(stepRows(lead, newEntry))
                .containsExactly("skipped|staff|0|job|migrated", "skipped|staff|1|quote|migrated");

        UUID event = migrateEvent(lead);
        engine.run(new ProcessEngineEvent(shop.tenant(), event));

        assertThat(outcome(event)).isEqualTo("member_move");
        assertThat(timers(lead))
                .as("the engine starts the new entry's follow-up")
                .containsExactlyInAnyOrder(
                        "approval_reminder|cancelled|action_closed|none",
                        "approval_reminder|cancelled|action_closed|none",
                        "follow_up|cancelled|migrated|other",
                        "task_overdue|scheduled||none",
                        "follow_up|scheduled||current");
        assertThat(actions(lead)).as("no step ran: nothing new to send").isOne();
        assertThat(taskTitles(lead)).as("version 2's job step never ran").containsExactly("Call them back");
        assertThat(output.getAll()).contains("lead.migrated lead_id=" + lead);

        sendButton(shop, lead);
        assertThat(stage(lead)).as("later stages run on the target version").isEqualTo("done");
    }

    // Every other outcome

    @Test
    void W36_leadsThatCannotMoveAreLeftUntouchedWithTheirOutcome() {
        Shop shop = shop();
        Shop other = shop();
        UUID onTarget = inWork(shop);
        UUID closed = data.leadInStage(shop.tenant(), shop.version(), null, "lost", null);
        UUID needsHuman = data.leadInStage(shop.tenant(), shop.version(), null, "needs_human", "work");
        UUID inReview = data.leadInStage(shop.tenant(), shop.version(), null, "review", null);
        UUID deleted = data.lead(shop.tenant(), shop.version(), null);
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", deleted)
                .update();
        UUID otherWorkflow = data.lead(shop.tenant(), data.workflowVersion(shop.tenant()), null);
        UUID otherBusiness = data.lead(other.tenant(), other.version(), null);
        UUID missing = UUID.randomUUID();
        data.publish(shop.tenant(), shop.workflow(), 2, V2);
        migrate(shop, 2, List.of(onTarget), null);
        List<UUID> named =
                List.of(onTarget, closed, needsHuman, inReview, deleted, otherWorkflow, otherBusiness, missing);
        List<String> before = named.stream().map(this::snapshot).toList();

        MigrationResponse answer = migrate(shop, 2, named, null);

        assertThat(answer.leads())
                .containsExactly(
                        new MigratedLead(onTarget, "already_on_target"),
                        new MigratedLead(closed, "lead_closed"),
                        new MigratedLead(needsHuman, "in_needs_human"),
                        new MigratedLead(inReview, "stage_missing"),
                        new MigratedLead(deleted, "not_found"),
                        new MigratedLead(otherWorkflow, "not_found"),
                        new MigratedLead(otherBusiness, "not_found"),
                        new MigratedLead(missing, "not_found"));
        assertThat(named.stream().map(this::snapshot).toList())
                .as("none touched")
                .isEqualTo(before);
        assertThat(stage(inReview)).as("never a guessed stage").isEqualTo("review");
    }

    @Test
    void W36_stagesSelectTheOpenLeadsNotOnTheTargetInIdOrderAndRemainingCountsTheRest() {
        Shop shop = shop();
        UUID first = data.leadInStage(shop.tenant(), shop.version(), null, "work", null);
        UUID second = data.leadInStage(shop.tenant(), shop.version(), null, "work", null);
        UUID inReview = data.leadInStage(shop.tenant(), shop.version(), null, "review", null);
        data.leadInStage(shop.tenant(), shop.version(), null, "new", null);
        data.leadInStage(shop.tenant(), shop.version(), null, "lost", null);
        data.publish(shop.tenant(), shop.workflow(), 2, V2);

        MigrationResponse answer = migrate(shop, 2, null, List.of("work", "review"));

        assertThat(answer.leads().stream().map(MigratedLead::leadId).toList())
                .as("in ID order, as Postgres orders UUIDs")
                .isEqualTo(sortedAsPostgres(List.of(first, second, inReview)));
        assertThat(answer.leads())
                .contains(
                        new MigratedLead(first, "migrated"),
                        new MigratedLead(second, "migrated"),
                        new MigratedLead(inReview, "stage_missing"));
        assertThat(answer.remaining())
                .as("the Review lead cannot move and stays")
                .isOne();
        assertThat(migrate(shop, 2, null, List.of("work")).leads())
                .as("none left in Work")
                .isEmpty();
    }

    @Test
    void W36_onlyTheCurrentVersionIsATarget() {
        Shop shop = shop();
        UUID lead = inWork(shop);
        UUID unpublished =
                admin.sql("""
                        insert into northstar.workflows (tenant_id, name, template)
                        values (:t, 'Draft only', 'blank') returning id""").param("t", shop.tenant()).query(UUID.class).single();

        assertThatThrownBy(() -> migrate(shop, 2, List.of(lead), null))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        refused -> assertThat(refused.code()).isEqualTo("target_not_current"));
        data.publish(shop.tenant(), shop.workflow(), 2, V2);
        assertThatThrownBy(() -> migrate(shop, 1, List.of(lead), null))
                .as("an older version is never a target")
                .isInstanceOfSatisfying(
                        ApiException.class,
                        refused -> assertThat(refused.code()).isEqualTo("target_not_current"));
        assertThatThrownBy(() -> asAdmin(shop, () -> migrations.migrate(unpublished, 1, List.of(lead), null, key())))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        refused -> assertThat(refused.code()).isEqualTo("target_not_current"));
        assertThat(version(lead)).isEqualTo(shop.version());
        assertThat(keys(shop)).as("a refused request keeps no key").isZero();
    }

    // Each lead on its own

    @Test
    void W36_oneLeadFailingMidwayLeavesTheOthersMigrated(CapturedOutput output) {
        Shop shop = shop();
        UUID first = inWork(shop);
        UUID failing = inWork(shop);
        UUID last = inWork(shop);
        UUID failingEntry = entry(failing);
        String failingBefore = snapshot(failing);
        data.publish(shop.tenant(), shop.workflow(), 2, V2);
        String trigger = "fail_migration_" + UUID.randomUUID().toString().replace("-", "");
        // After the lead's update and its event: the migration's timeline row fails for this lead only.
        admin.sql("create function public." + trigger + "() returns trigger language plpgsql as $$ begin"
                        + " raise exception 'Test failure'; end $$")
                .update();
        admin.sql("create trigger " + trigger + " before insert on northstar.timeline_events for each row"
                        + " when (new.lead_id = '" + failing + "' and new.summary = 'migrated')"
                        + " execute function public." + trigger + "()")
                .update();
        MigrationResponse answer;
        try {
            answer = migrate(shop, 2, List.of(first, failing, last), null);
        } finally {
            admin.sql("drop trigger " + trigger + " on northstar.timeline_events")
                    .update();
            admin.sql("drop function public." + trigger + "()").update();
        }

        assertThat(answer.leads())
                .containsExactly(
                        new MigratedLead(first, "migrated"),
                        new MigratedLead(failing, "failed"),
                        new MigratedLead(last, "migrated"));
        assertThat(snapshot(failing)).as("its transaction rolled back").isEqualTo(failingBefore);
        assertThat(action(failing, failingEntry)).isEqualTo("needs_review|");
        assertThat(migrateEvents(failing)).isZero();
        assertThat(migrateEvents(first)).isOne();
        assertThat(migrateEvents(last)).isOne();
        assertThat(output.getAll())
                .contains("workflow.migration_lead_failed workflow_id=" + shop.workflow() + " lead_id=" + failing);

        MigrationResponse retried = migrate(shop, 2, List.of(first, failing, last), null);
        assertThat(retried.leads())
                .as("sent again with a new key, the rest move")
                .containsExactly(
                        new MigratedLead(first, "already_on_target"),
                        new MigratedLead(failing, "migrated"),
                        new MigratedLead(last, "already_on_target"));
    }

    // Idempotency-Key

    @Test
    void P21_aRepeatAnswersWithTheStoredAnswerAndMigratesNothingAgain() {
        Shop shop = shop();
        UUID lead = inWork(shop);
        data.publish(shop.tenant(), shop.workflow(), 2, V2);
        String key = key();

        MigrationResponse first = asAdmin(
                shop,
                () -> migrations
                        .migrate(shop.workflow(), 2, List.of(lead), null, key)
                        .value());
        WorkflowEditor.Written<MigrationResponse> again =
                asAdmin(shop, () -> migrations.migrate(shop.workflow(), 2, List.of(lead), null, key));

        assertThat(again.created()).isFalse();
        assertThat(again.value()).isEqualTo(first);
        assertThat(migrateEvents(lead)).isOne();
        assertThat(admin.sql("select answer ->> 'migrationId' from northstar.workflow_migrations where id = :id")
                        .param("id", first.migrationId())
                        .query(String.class)
                        .single())
                .isEqualTo(first.migrationId().toString());
        assertThatThrownBy(
                        () -> asAdmin(shop, () -> migrations.migrate(shop.workflow(), 2, null, List.of("work"), key)))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        refused -> assertThat(refused.code()).isEqualTo("idempotency_key_reused"));
    }

    // Fixtures

    private record Shop(TestData.Member owner, UUID workflow, UUID version) {

        UUID tenant() {
            return owner.tenantId();
        }

        TenantContext asAdmin() {
            return new TenantContext(owner.tenantId(), owner.userId(), Role.ADMIN);
        }
    }

    /** A business in approval mode on version 1. */
    private Shop shop() {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), true);
        TestData.Published published = data.workflow(owner.tenantId(), V1);
        return new Shop(owner, published.workflowId(), published.versionId());
    }

    /** A lead a message moved into Work on version 1: its quote waits for review and its follow-up is scheduled. */
    private UUID inWork(Shop shop) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, null);
        UUID lead = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id)
                        values (:t, :contact, :conversation, :version, 'new', 'direct', gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", shop.version())
                .query(UUID.class)
                .single();
        engine.run(new ProcessEngineEvent(shop.tenant(), event(shop, lead, "message.received")));
        assertThat(stage(lead)).isEqualTo("work");
        return lead;
    }

    private void sendButton(Shop shop, UUID lead) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event(shop, lead, "button.clicked")));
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

    private MigrationResponse migrate(Shop shop, int target, List<UUID> leadIds, List<String> stages) {
        return asAdmin(
                shop,
                () -> migrations
                        .migrate(shop.workflow(), target, leadIds, stages, key())
                        .value());
    }

    private <T> T inTransaction(Shop shop, Supplier<T> work) {
        return TenantScope.call(shop.asAdmin(), () -> transactions.execute(status -> work.get()));
    }

    /** As the business's admin: the service runs its own transactions. */
    private <T> T asAdmin(Shop shop, Supplier<T> work) {
        return TenantScope.call(shop.asAdmin(), work::get);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /** UUIDs in Postgres's order: byte by byte, unsigned, as their text in lowercase hex sorts. */
    private static List<UUID> sortedAsPostgres(List<UUID> ids) {
        return ids.stream()
                .sorted(java.util.Comparator.comparing(UUID::toString))
                .toList();
    }

    // Reads, as the table owner

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    private UUID version(UUID lead) {
        return admin.sql("select workflow_version_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private UUID entry(UUID lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private int leadVersion(UUID lead) {
        return admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead)
                .query(Integer.class)
                .single();
    }

    /** Everything a migration would change on the lead, or "none" for no such lead. */
    private String snapshot(UUID lead) {
        return admin.sql("""
                        select l.workflow_version_id || '|' || l.stage || '|' || coalesce(l.stage_entry_id::text, '')
                               || '|' || l.version || '|' || (select count(*) from northstar.timeline_events t
                                                              where t.lead_id = l.id)
                               || '|' || (select count(*) from northstar.events e where e.lead_id = l.id)
                               || '|' || (select count(*) from northstar.step_runs r where r.lead_id = l.id)
                        from northstar.leads l where l.id = :id""").param("id", lead).query(String.class).optional().orElse("none");
    }

    /** The stage_changed row starting this entry: kind, actor, member, trigger, from, to, versions and ref table. */
    private String stageRow(UUID lead, UUID entry) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || coalesce(actor_membership_id::text, '') || '|'
                               || (data ->> 'trigger') || '|' || (data ->> 'from') || '|' || (data ->> 'to') || '|'
                               || (data ->> 'workflow_version_id') || '|' || (data ->> 'from_workflow_version_id')
                               || '|' || ref_table
                        from northstar.timeline_events
                        where lead_id = :lead and id = :entry and type = 'stage_changed'""")
                .param("lead", lead)
                .param("entry", entry)
                .query(String.class)
                .single();
    }

    private List<String> audit(Shop shop, UUID lead) {
        return admin.sql("""
                        select action || '|' || (metadata ->> 'from') || '|' || (metadata ->> 'to')
                        from northstar.audit_log where tenant_id = :t and target_id = :lead
                          and action = 'lead.migrated'""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .query(String.class)
                .list();
    }

    /** status|cancel reason of the lead's send_quote in this entry. */
    private String action(UUID lead, UUID entry) {
        return admin.sql("""
                        select status || '|' || coalesce(cancel_reason, '') from northstar.actions
                        where lead_id = :lead and stage_entry_id = :entry and step_action = 'send_quote'""")
                .param("lead", lead)
                .param("entry", entry)
                .query(String.class)
                .single();
    }

    private long actions(UUID lead) {
        return admin.sql("select count(*) from northstar.actions where lead_id = :lead")
                .param("lead", lead)
                .query(Long.class)
                .single();
    }

    /** type|status|reason|whose entry (current: the lead's, other: one it left, none: a task's) of its timers. */
    private List<String> timers(UUID lead) {
        return admin.sql("""
                        select t.type || '|' || t.status || '|' || coalesce(t.reason, '') || '|'
                               || case when t.stage_entry_id is null then 'none'
                                       when t.stage_entry_id = l.stage_entry_id then 'current' else 'other' end
                        from northstar.timers t join northstar.leads l on l.id = t.lead_id
                        where t.lead_id = :lead""").param("lead", lead).query(String.class).list();
    }

    private String taskStatus(UUID task) {
        return admin.sql("select status from northstar.tasks where id = :id")
                .param("id", task)
                .query(String.class)
                .single();
    }

    private List<String> taskTitles(UUID lead) {
        return admin.sql("select title from northstar.tasks where lead_id = :lead order by created_at")
                .param("lead", lead)
                .query(String.class)
                .list();
    }

    private List<String> runs(UUID entry) {
        return admin.sql("""
                        select step_index || '|' || step_type || '|' || status || '|' || coalesce(reason, '')
                        from northstar.step_runs where stage_entry_id = :entry order by step_index""").param("entry", entry).query(String.class).list();
    }

    private List<String> stepRows(UUID lead, UUID entry) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || (data ->> 'step_index') || '|'
                               || (data ->> 'step_type') || '|' || (data ->> 'reason')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'step' and data ->> 'stage_entry_id' = :entry
                        order by (data ->> 'step_index')""")
                .param("lead", lead)
                .param("entry", entry.toString())
                .query(String.class)
                .list();
    }

    private UUID migrateEvent(UUID lead) {
        return admin.sql("""
                        select id from northstar.events
                        where lead_id = :lead and type = 'staff.action' and payload ->> 'action' = 'migrate'""").param("lead", lead).query(UUID.class).single();
    }

    private long migrateEvents(UUID lead) {
        return admin.sql("""
                        select count(*) from northstar.events
                        where lead_id = :lead and type = 'staff.action' and payload ->> 'action' = 'migrate'""").param("lead", lead).query(Long.class).single();
    }

    private String outcome(UUID event) {
        return admin.sql("select outcome from northstar.events where id = :id")
                .param("id", event)
                .query(String.class)
                .single();
    }

    private long keys(Shop shop) {
        return admin.sql("select count(*) from northstar.request_keys where tenant_id = :t")
                .param("t", shop.tenant())
                .query(Long.class)
                .single();
    }
}
