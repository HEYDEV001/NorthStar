package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PlatformSwitch;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.QuietHours;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.Attention;
import com.northstar.workflow.LeadAdministration;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.LeadTasks;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.ReassignReason;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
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
 * The tasks the engine opens and every task's overdue escalation (step 3.9c, W30; workflow-spec.md sections 3, 5, 8
 * and 10), from the event the engine processes to the job that fires the overdue timer, against Postgres with RLS on:
 * the {@code job} step opens its tasks for the lead's assignee, due from the step's start, and finishes at once (P1);
 * on a lead with no assignee they are unowned, the admins' until the reassignment gives them to the new assignee; a
 * follow-up's {@code after_last: task} opens its task at the final firing unless an exit moved the lead first; a task
 * with a due time gets one overdue timer (the job step's {@code overdue_after_hours}, else 4 hours), moved past quiet
 * hours and never held by a kill switch, which escalates an open task once to the admins and lists an unowned one on
 * the needs-attention list, and which the task's completion or cancellation ends.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class JobTasksTests {

    static final String FOLLOW_UP = """
            {"type": "follow_up", "after_hours": [1], "max_attempts": 1, "after_last": "task", "after_last_hours": 2,
             "after_last_task": {"title": "Call the client", "due_after_hours": 3}}""";

    static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "booked", "on": "message.received"}]},
               {"key": "booked", "name": "Booked",
                "steps": [{"type": "job", "params": {"overdue_after_hours": 2, "tasks": [
                  {"title": "Prepare the kit", "due_after_hours": 24}, {"title": "Book the crew"}]}}],
                "exits": [{"to": "quiet", "on": "button.clicked"}, {"to": "watched", "on": "staff.action"}]},
               {"key": "quiet", "name": "Quiet", "timers": [%1$s]},
               {"key": "watched", "name": "Watched", "exits": [{"to": "lost", "on": "timer.fired"}], "timers": [%1$s]},
               {"key": "lost"},
               {"key": "cancelled"},
               {"key": "needs_human"}
             ]}""".formatted(FOLLOW_UP);

    private final ProcessEngineEventHandler engine;
    private final FireTimerHandler fireJob;
    private final EngineTasks engineTasks;
    private final LeadTasks tasks;
    private final LeadAdministration leads;
    private final LeadMoves moves;
    private final Attention attention;
    private final AutomationSwitch automation;
    private final TransactionTemplate transactions;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;

    JobTasksTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FireTimerHandler fireJob,
            @Autowired EngineTasks engineTasks,
            @Autowired LeadTasks tasks,
            @Autowired LeadAdministration leads,
            @Autowired LeadMoves moves,
            @Autowired Attention attention,
            @Autowired AutomationSwitch automation,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.fireJob = fireJob;
        this.engineTasks = engineTasks;
        this.tasks = tasks;
        this.leads = leads;
        this.moves = moves;
        this.attention = attention;
        this.automation = automation;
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

    // The job step

    @Test
    void W30_aJobStepOpensItsTasksForTheLeadsAssigneeDueFromItsStartAndFinishesAtOnce() {
        Shop shop = shop();
        UUID lead = lead(shop, "new", shop.staff());
        UUID message = event(shop, lead, "message.received");

        process(shop, message);

        assertThat(stage(lead)).isEqualTo("booked");
        UUID entry = entry(lead);
        Instant start = receivedAt(message);
        assertThat(admin.sql("select step_type || '|' || status from northstar.step_runs where stage_entry_id = :e")
                        .param("e", entry)
                        .query(String.class)
                        .list())
                .as("finished at once: no action to wait for")
                .containsExactly("job|finished");
        assertThat(actions(lead)).isZero();
        UUID kit = taskByKey("step:" + entry + ":0:task:0");
        UUID crew = taskByKey("step:" + entry + ":0:task:1");
        assertThat(task(kit))
                .isEqualTo("Prepare the kit|" + shop.staff() + "||open|" + start.plus(Duration.ofHours(24)));
        assertThat(task(crew)).as("no due time").isEqualTo("Book the crew|" + shop.staff() + "||open|");
        assertThat(openedRows(lead))
                .as("the system's rows, naming the owner")
                .containsExactlyInAnyOrder(
                        "system||" + kit + "|" + shop.staff() + "|" + start.plus(Duration.ofHours(24)),
                        "system||" + crew + "|" + shop.staff() + "|");

        Instant due = start.plus(Duration.ofHours(24));
        assertThat(overdueTimer(kit))
                .as("the job step's overdue_after_hours after the due time, with no stage entry")
                .isEqualTo("task_overdue|task:" + kit + ":overdue|1|scheduled|true|" + due + "|"
                        + due.plus(Duration.ofHours(2)) + "|" + due.plus(Duration.ofHours(2)));
        assertThat(timersOf(crew))
                .as("a task with no due time is never overdue")
                .isZero();

        process(shop, event(shop, lead, "message.received"));
        assertThat(tasksOf(lead)).as("P1: the step ran once in its entry").hasSize(2);
    }

    @Test
    void P1_openingAnEngineTaskAgainUnderItsKeyOpensNothing() {
        Shop shop = shop();
        UUID lead = lead(shop, "booked", shop.staff());
        Instant due = Instant.now().plus(Duration.ofHours(6)).truncatedTo(ChronoUnit.MICROS);
        String key = "step:" + entry(lead) + ":0:task:0";

        assertThat(openAsEngine(shop, lead, key, due)).isTrue();
        assertThat(openAsEngine(shop, lead, key, due)).isFalse();

        assertThat(tasksOf(lead)).hasSize(1);
        assertThat(timersOf(taskByKey(key))).isOne();
        assertThat(openedRows(lead)).hasSize(1);
    }

    // Unowned tasks

    @Test
    void aLeadWithNoAssigneeGetsUnownedTasksTheAdminsHandleUntilTheReassignmentGivesTheOpenOnesToItsAssignee() {
        Shop shop = shop();
        UUID lead = lead(shop, "new", null);

        process(shop, event(shop, lead, "message.received"));

        UUID entry = entry(lead);
        UUID kit = taskByKey("step:" + entry + ":0:task:0");
        UUID crew = taskByKey("step:" + entry + ":0:task:1");
        assertThat(task(kit)).startsWith("Prepare the kit|||open|");
        assertThat(openedRows(lead))
                .as("their rows name no owner")
                .allMatch(row -> row.startsWith("system||") && row.split("\\|", -1)[3].isEmpty());
        assertThat(asAdmin(shop, () -> tasks.openOf(lead)))
                .extracting(LeadTasks.Task::ownerMembershipId)
                .containsOnlyNulls()
                .hasSize(2);
        asAdmin(shop, () -> tasks.complete(crew));

        asAdmin(shop, () -> leads.reassign(lead, shop.staff(), ReassignReason.WORKLOAD, UUID.randomUUID()));

        assertThat(task(kit)).as("the open one is the new assignee's").startsWith("Prepare the kit|" + shop.staff());
        assertThat(task(crew)).as("a done one keeps no owner").startsWith("Book the crew|||done|");
        assertThat(asStaff(shop, () -> tasks.openOf(lead)))
                .extracting(LeadTasks.Task::id)
                .containsExactly(kit);
        assertThat(asStaff(shop, () -> tasks.complete(kit)).status()).isEqualTo("done");
    }

    // W30: overdue

    @Test
    void W30_anOverdueTaskIsEscalatedToTheAdminsOnceOnItsLeadsTimeline() {
        Shop shop = shop();
        UUID lead = lead(shop, "quiet", shop.staff());
        Instant due = Instant.now().minus(Duration.ofHours(5)).truncatedTo(ChronoUnit.MICROS);
        UUID late = asStaff(shop, () -> openTask(lead, "Send the brochure", due));
        UUID undated = asStaff(shop, () -> openTask(lead, "Ask for a review", null));
        UUID timer = timerOf(late);

        assertThat(overdueTimer(late))
                .as("a member's task: 4 hours after its due time, already past")
                .isEqualTo("task_overdue|task:" + late + ":overdue|1|scheduled|true|" + due + "|"
                        + due.plus(Duration.ofHours(4)) + "|" + due.plus(Duration.ofHours(4)));
        assertThat(timersOf(undated)).isZero();

        fire(shop, timer);
        fire(shop, timer);

        assertThat(status(timer)).isEqualTo("done|");
        assertThat(overdueRows(lead))
                .as("once, the system's, to the admins, naming its owner and due time")
                .containsExactly("system|" + late + "|" + shop.staff() + "|" + due + "|admins");
        assertThat(firedEvents(lead)).as("no engine event").isZero();
        assertThat(overdueItems(shop, Role.ADMIN))
                .as("an owned task's escalation is its row")
                .isEmpty();
        assertThat(task(late)).as("still open: nothing else changes").contains("|open|");
    }

    @Test
    void W30_anUnownedOverdueTaskIsListedForTheAdminsUntilItIsDoneGetsAnOwnerOrIsAcknowledged() {
        Shop shop = shop();
        UUID done = overdueUnowned(shop);
        UUID assigned = overdueUnowned(shop);
        UUID acknowledged = overdueUnowned(shop);

        assertThat(overdueItems(shop, Role.ADMIN))
                .extracting(Attention.Item::id)
                .containsExactlyInAnyOrder(done, assigned, acknowledged);
        Attention.Item item = overdueItems(shop, Role.ADMIN).stream()
                .filter(each -> each.id().equals(done))
                .findFirst()
                .orElseThrow();
        assertThat(item.resolution()).isEqualTo(Attention.Resolution.ACKNOWLEDGE);
        assertThat(item.lead().id()).isEqualTo(leadOf(done));
        assertThat(item.detail()).isEqualTo(new Attention.OverdueTask(taskDueAt(done)));
        assertThat(overdueRows(leadOf(done))).singleElement().asString().contains("|" + done + "||");
        assertThat(overdueItems(shop, Role.STAFF)).as("admins only").isEmpty();

        asAdmin(shop, () -> tasks.complete(done));
        asAdmin(shop, () -> leads.reassign(leadOf(assigned), shop.staff(), ReassignReason.WORKLOAD, UUID.randomUUID()));
        TenantScope.call(
                shop.asAdmin(),
                () -> attention.acknowledge(Attention.Kind.OVERDUE_TASK, acknowledged, UUID.randomUUID()));

        assertThat(overdueItems(shop, Role.ADMIN)).isEmpty();
    }

    @Test
    void W30_completingOrCancellingATaskEndsItsOverdueTimerAndAFiringThatFindsItClosedIsCancelled() {
        Shop shop = shop();
        UUID lead = lead(shop, "quiet", shop.staff());
        Instant due = Instant.now().minus(Duration.ofHours(1));
        UUID completed = asStaff(shop, () -> openTask(lead, "Call back", due));
        UUID cancelled = asStaff(shop, () -> openTask(lead, "Visit", due));
        UUID closedBehind = asStaff(shop, () -> openTask(lead, "Quote", due));

        asStaff(shop, () -> tasks.complete(completed));
        asStaff(shop, () -> tasks.cancel(cancelled));
        // Closed without its timer: a firing that reads it closed cancels itself.
        admin.sql("update northstar.tasks set status = 'done', completed_at = now() where id = :id")
                .param("id", closedBehind)
                .update();
        fire(shop, timerOf(closedBehind));

        assertThat(status(timerOf(completed))).isEqualTo("cancelled|task_closed");
        assertThat(status(timerOf(cancelled))).isEqualTo("cancelled|task_closed");
        assertThat(status(timerOf(closedBehind))).isEqualTo("cancelled|task_closed");
        assertThat(overdueRows(lead)).isEmpty();
    }

    @Test
    void P22_W30_anOverdueTimerIsMovedPastQuietHoursAndNoKillSwitchHoldsIt() {
        LocalTime now = LocalTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES);
        QuietHours quiet = new QuietHours(now.plusHours(4), now.plusHours(6));
        Shop shop = shop(quiet);
        UUID lead = lead(shop, "quiet", shop.staff());
        Instant due = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MICROS);
        UUID later = asStaff(shop, () -> openTask(lead, "Deliver the edit", due));
        Instant overdueAt = due.plus(Duration.ofHours(4));

        assertThat(fireAt(timerOf(later)))
                .as("due in the business's quiet hours: fired at their end")
                .isEqualTo(quiet.nextAllowed(overdueAt, ZoneOffset.UTC))
                .isAfter(overdueAt);

        UUID late =
                asStaff(shop, () -> openTask(lead, "Call back", Instant.now().minus(Duration.ofHours(5))));
        TenantScope.call(shop.asAdmin(), () -> transactions.execute(status -> automation.pause()));
        PlatformSwitch.set(postgres, true);

        fire(shop, timerOf(late));

        assertThat(status(timerOf(late)))
                .as("it messages no client, so neither switch holds it")
                .isEqualTo("done|");
        assertThat(overdueRows(lead)).hasSize(1);
    }

    @Test
    void aMessageAndAStageChangeLeaveAnOverdueTimerAloneWhileClosingTheLeadEndsItWithItsTask() {
        Shop shop = shop();
        UUID lead = lead(shop, "new", shop.staff());
        process(shop, event(shop, lead, "message.received"));
        UUID kit = taskByKey("step:" + entry(lead) + ":0:task:0");
        UUID timer = timerOf(kit);

        process(shop, event(shop, lead, "message.received"));
        memberMove(shop, lead, "quiet");

        assertThat(stage(lead)).isEqualTo("quiet");
        assertThat(status(timer)).as("it ends with its task, not its stage").isEqualTo("scheduled|");

        memberMove(shop, lead, "lost");

        assertThat(task(kit)).contains("|cancelled|");
        assertThat(status(timer)).isEqualTo("cancelled|task_closed");
    }

    // after_last: task

    @Test
    void aFollowUpsFinalFiringOpensItsTaskWhenNoExitMovedTheLeadAndTheLeadStays() {
        Shop shop = shop();
        UUID lead = lead(shop, "quiet", shop.staff());
        process(shop, event(shop, lead, "message.received"));
        UUID first = followUp(lead, 1);

        fireAndProcess(shop, first);
        UUID last = followUp(lead, 2);
        assertThat(Duration.between(startedAt(last), timerDueAt(last)))
                .as("after_last_hours after the follow-up's start")
                .isEqualTo(Duration.ofHours(2));
        fireAndProcess(shop, last);

        assertThat(stage(lead)).as("the lead stays").isEqualTo("quiet");
        assertThat(status(last)).isEqualTo("done|");
        UUID call = taskByKey("timer:" + last + ":task");
        Instant due = firedAt(last).plus(Duration.ofHours(3));
        assertThat(task(call)).isEqualTo("Call the client|" + shop.staff() + "||open|" + due);
        assertThat(overdueTimer(call))
                .as("4 hours after its due time")
                .isEqualTo("task_overdue|task:" + call + ":overdue|1|scheduled|true|" + due + "|"
                        + due.plus(Duration.ofHours(4)) + "|" + due.plus(Duration.ofHours(4)));
        assertThat(tasksOf(lead)).hasSize(1);
    }

    @Test
    void anExitThatMovesTheLeadOnTheFinalFiringOpensNoTask() {
        Shop shop = shop();
        UUID watched = lead(shop, "watched", shop.staff());
        UUID quiet = lead(shop, "quiet", shop.staff());

        UUID moved = finalFiring(shop, watched);
        UUID stayed = finalFiring(shop, quiet);

        assertThat(stage(watched)).isEqualTo("lost");
        assertThat(tasksOf(watched)).isEmpty();
        assertThat(status(moved)).isEqualTo("cancelled|stage_changed");
        assertThat(stage(quiet)).isEqualTo("quiet");
        assertThat(tasksOf(quiet)).hasSize(1);
        assertThat(status(stayed)).isEqualTo("done|");
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member owner, UUID staffUser, UUID staff) {

        TenantContext asAdmin() {
            return new TenantContext(tenant, owner.userId(), Role.ADMIN);
        }

        TenantContext asStaff() {
            return new TenantContext(tenant, staffUser, Role.STAFF);
        }
    }

    /** A business in automatic mode on {@link #CONFIG}, in UTC, quiet only far from now, with an admin and staff. */
    private Shop shop() {
        LocalTime now = LocalTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES);
        return shop(new QuietHours(now.plusHours(12), now.plusHours(13)));
    }

    private Shop shop(QuietHours quiet) {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), false);
        admin.sql("update northstar.tenants set timezone = 'UTC', quiet_hours = cast(:quiet as jsonb) where id = :t")
                .param("quiet", "{\"start\": \"" + quiet.start() + "\", \"end\": \"" + quiet.end() + "\"}")
                .param("t", owner.tenantId())
                .update();
        data.workflow(owner.tenantId(), CONFIG);
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        return new Shop(owner.tenantId(), owner, staffUser, staff);
    }

    /** A lead in this stage, with its stage entry and a conversation, assigned to this member (null: unassigned). */
    private UUID lead(Shop shop, String stage, UUID assignee) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, assignee);
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           assigned_membership_id)
                        select :t, :contact, :conversation, current_version_id, :stage, 'direct', gen_random_uuid(),
                               :assignee
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("stage", stage)
                .param("assignee", assignee)
                .query(UUID.class)
                .single();
    }

    /** An unowned task of the job step on a new unassigned lead, made overdue by firing its timer. */
    private UUID overdueUnowned(Shop shop) {
        UUID lead = lead(shop, "new", null);
        process(shop, event(shop, lead, "message.received"));
        UUID kit = taskByKey("step:" + entry(lead) + ":0:task:0");
        fire(shop, timerOf(kit));
        assertThat(status(timerOf(kit))).isEqualTo("done|");
        return kit;
    }

    /** A follow-up's final firing (attempt 2) in the lead's entry, fired and processed; returns its timer. */
    private UUID finalFiring(Shop shop, UUID lead) {
        UUID entry = entry(lead);
        UUID timer = admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at,
                           job_id)
                        values (:t, :lead, :entry, 'follow_up', :key, 2, now() - interval '2 hours', now(), now(),
                                gen_random_uuid())
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("entry", entry)
                .param("key", "follow_up:" + entry + ":entry:2")
                .query(UUID.class)
                .single();
        fireAndProcess(shop, timer);
        return timer;
    }

    private boolean openAsEngine(Shop shop, UUID lead, String key, Instant due) {
        return SystemScope.call(
                shop.tenant(),
                () -> transactions.execute(
                        status -> engineTasks.open(lead, key, "Prepare the kit", due, TaskOverdue.DEFAULT)));
    }

    private UUID openTask(UUID lead, String title, Instant due) {
        return tasks.open(lead, title, due, null, UUID.randomUUID()).id();
    }

    /** A member's forced move by the business's admin, then the engine's processing of its staff.action event. */
    private void memberMove(Shop shop, UUID lead, String to) {
        int version = admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead)
                .query(Integer.class)
                .single();
        asAdmin(shop, () -> moves.move(lead, to, version, MoveReason.HANDLED_OFFLINE, true));
        process(shop, unprocessed(lead, "staff.action"));
    }

    private void fireAndProcess(Shop shop, UUID timer) {
        fire(shop, timer);
        process(shop, unprocessed(timer, "timer.fired"));
    }

    private UUID unprocessed(UUID leadOrTimer, String type) {
        return admin.sql("""
                        select id from northstar.events
                        where type = :type and processed_at is null
                          and (lead_id = :id or payload ->> 'timer_id' = cast(:id as text))
                        order by received_at desc limit 1""")
                .param("type", type)
                .param("id", leadOrTimer)
                .query(UUID.class)
                .single();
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

    private void fire(Shop shop, UUID timer) {
        fireJob.run(new FireTimer(shop.tenant(), timer));
    }

    private <T> T asAdmin(Shop shop, Supplier<T> work) {
        return TenantScope.call(shop.asAdmin(), () -> transactions.execute(status -> work.get()));
    }

    private <T> T asStaff(Shop shop, Supplier<T> work) {
        return TenantScope.call(shop.asStaff(), () -> transactions.execute(status -> work.get()));
    }

    private List<Attention.Item> overdueItems(Shop shop, Role role) {
        TenantContext context = role == Role.ADMIN ? shop.asAdmin() : shop.asStaff();
        return TenantScope.call(
                context,
                () -> attention.items(null, Attention.MAX_PAGE).items().stream()
                        .filter(item -> item.kind() == Attention.Kind.OVERDUE_TASK)
                        .toList());
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    private UUID entry(UUID lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private long actions(UUID lead) {
        return admin.sql("select count(*) from northstar.actions where lead_id = :lead")
                .param("lead", lead)
                .query(Long.class)
                .single();
    }

    private UUID taskByKey(String key) {
        return admin.sql("select id from northstar.tasks where source_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    private List<UUID> tasksOf(UUID lead) {
        return admin.sql("select id from northstar.tasks where lead_id = :lead")
                .param("lead", lead)
                .query(UUID.class)
                .list();
    }

    private UUID leadOf(UUID task) {
        return admin.sql("select lead_id from northstar.tasks where id = :id")
                .param("id", task)
                .query(UUID.class)
                .single();
    }

    /** title|owner|creator|status|due. */
    private String task(UUID task) {
        String row = admin.sql("""
                        select title || '|' || coalesce(cast(owner_membership_id as text), '') || '|'
                               || coalesce(cast(created_by_membership_id as text), '') || '|' || status || '|'
                        from northstar.tasks where id = :id""").param("id", task).query(String.class).single();
        Instant due = taskDueAt(task);
        return row + (due == null ? "" : due.toString());
    }

    /** The task's due time, or null. */
    private Instant taskDueAt(UUID task) {
        return admin.sql("select due_at from northstar.tasks where id = :id")
                .param("id", task)
                .query((row, n) -> {
                    OffsetDateTime at = row.getObject("due_at", OffsetDateTime.class);
                    return at == null ? null : at.toInstant();
                })
                .list()
                .getFirst();
    }

    /** actor|actor membership|task|owner|due of the lead's opened task rows. */
    private List<String> openedRows(UUID lead) {
        return admin.sql("""
                        select actor_type || '|' || coalesce(cast(actor_membership_id as text), '') || '|' || ref_id
                               || '|' || coalesce(data ->> 'owner', '') || '|' || coalesce(data ->> 'due_at', '')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'task' and summary = 'opened'""").param("lead", lead).query(String.class).list().stream()
                .map(JobTasksTests::normaliseDue)
                .toList();
    }

    /** actor|task|owner|due|to of the lead's overdue rows. */
    private List<String> overdueRows(UUID lead) {
        return admin.sql("""
                        select actor_type || '|' || ref_id || '|' || coalesce(data ->> 'owner', '') || '|'
                               || (data ->> 'due_at') || '|' || (data ->> 'to')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'task' and summary = 'overdue'""").param("lead", lead).query(String.class).list().stream()
                .map(JobTasksTests::normaliseDue)
                .toList();
    }

    /** A row's due time, as an Instant prints it. */
    private static String normaliseDue(String row) {
        String[] parts = row.split("\\|", -1);
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].matches("\\d{4}-\\d{2}-\\d{2}T.*Z"))
                parts[i] = Instant.parse(parts[i]).toString();
        }
        return String.join("|", parts);
    }

    private UUID timerOf(UUID task) {
        return admin.sql("select id from northstar.timers where task_id = :task")
                .param("task", task)
                .query(UUID.class)
                .single();
    }

    private long timersOf(UUID task) {
        return admin.sql("select count(*) from northstar.timers where task_id = :task")
                .param("task", task)
                .query(Long.class)
                .single();
    }

    private UUID followUp(UUID lead, int attempt) {
        return admin.sql("""
                        select id from northstar.timers
                        where lead_id = :lead and type = 'follow_up' and attempt = :attempt""")
                .param("lead", lead)
                .param("attempt", attempt)
                .query(UUID.class)
                .single();
    }

    /** type|key|attempt|status|no stage entry, step or action|started|due|fire. */
    private String overdueTimer(UUID task) {
        UUID timer = timerOf(task);
        String row = admin.sql("""
                        select type || '|' || timer_key || '|' || attempt || '|' || status || '|'
                               || (stage_entry_id is null and step_index is null and action_id is null)
                        from northstar.timers where id = :id""").param("id", timer).query(String.class).single();
        return row + "|" + startedAt(timer) + "|" + timerDueAt(timer) + "|" + fireAt(timer);
    }

    /** status|reason. */
    private String status(UUID timer) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    private long firedEvents(UUID lead) {
        return admin.sql("select count(*) from northstar.events where lead_id = :lead and type = 'timer.fired'")
                .param("lead", lead)
                .query(Long.class)
                .single();
    }

    private Instant receivedAt(UUID event) {
        return instant("select received_at from northstar.events where id = :id", event);
    }

    private Instant startedAt(UUID timer) {
        return instant("select started_at from northstar.timers where id = :id", timer);
    }

    private Instant timerDueAt(UUID timer) {
        return instant("select due_at from northstar.timers where id = :id", timer);
    }

    private Instant fireAt(UUID timer) {
        return instant("select fire_at from northstar.timers where id = :id", timer);
    }

    private Instant firedAt(UUID timer) {
        return instant("select fired_at from northstar.timers where id = :id", timer);
    }

    private Instant instant(String sql, UUID id) {
        return admin.sql(sql)
                .param("id", id)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }
}
