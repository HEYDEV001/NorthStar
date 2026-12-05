package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.JobTenantException;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.QuietHours;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionApproval;
import com.northstar.workflow.Approvals;
import com.northstar.workflow.LeadMoves;
import com.northstar.workflow.MoveReason;
import com.northstar.workflow.OutboundCancellation;
import com.northstar.workflow.internal.FakeStepExecutors.Create;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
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
 * Approval reminders (step 3.7d, W35; workflow-spec.md sections 8 and 9) from the action that starts waiting to the job
 * that fires them, against Postgres with RLS on: two reminders counted from when the action started waiting, at 30
 * minutes to its approver and at 2 hours to the admins, moved past quiet hours in the business's own timezone (P22); an
 * admin's action and an unassigned lead's remind the admins; a decision (approve, reject) cancels them as
 * {@code action_decided}; any other closing (a stage change, a closed lead, an opt-out) as {@code action_closed}, while a
 * move into Needs Human leaves them running; one that fires after its action closed is cancelled; the list shows them;
 * the sweep; P1, P9 and P10. (Edit's cancellation is tested with the real send, in {@code ApprovalEditTests}.)
 *
 * <p>An action's creation time is the real now, so each business's quiet hours are set around it.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, FakeStepExecutors.class})
@ExtendWith(OutputCaptureExtension.class)
class ApprovalRemindersTests {

    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work", "steps": [{"type": "quote"}],
                "exits": [{"to": "done", "on": "action.succeeded", "action": "send_quote"}]},
               {"key": "done", "name": "Done"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    private final ProcessEngineEventHandler engine;
    private final FireTimerHandler fireJob;
    private final TenantTimerSweeper tenantSweeper;
    private final ApprovalReminders reminders;
    private final Approvals approvals;
    private final LeadMoves moves;
    private final OutboundCancellation cancellation;
    private final FakeStepExecutors.FakeSteps steps;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;

    ApprovalRemindersTests(
            @Autowired ProcessEngineEventHandler engine,
            @Autowired FireTimerHandler fireJob,
            @Autowired TenantTimerSweeper tenantSweeper,
            @Autowired ApprovalReminders reminders,
            @Autowired Approvals approvals,
            @Autowired LeadMoves moves,
            @Autowired OutboundCancellation cancellation,
            @Autowired FakeStepExecutors.FakeSteps steps,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.engine = engine;
        this.fireJob = fireJob;
        this.tenantSweeper = tenantSweeper;
        this.reminders = reminders;
        this.approvals = approvals;
        this.moves = moves;
        this.cancellation = cancellation;
        this.steps = steps;
        this.transactions = new TransactionTemplate(transactionManager);
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    // W35

    @Test
    void W35_approvalWaitingRemindsApproverAt30MinutesThenAdminAt2Hours(CapturedOutput output) {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);
        Instant created = createdAt(quote);
        UUID first = reminder(quote, 1);
        UUID second = reminder(quote, 2);

        assertThat(timer(first))
                .isEqualTo("approval_reminder|approval:" + quote + ":1|1|scheduled||" + lead + "|true|"
                        + created.plus(Duration.ofMinutes(30)) + "|" + created.plus(Duration.ofMinutes(30)));
        assertThat(timer(second))
                .isEqualTo("approval_reminder|approval:" + quote + ":2|2|scheduled||" + lead + "|true|"
                        + created.plus(Duration.ofHours(2)) + "|" + created.plus(Duration.ofHours(2)));
        assertThat(startedAt(first))
                .as("counted from when the action started waiting")
                .isEqualTo(created);
        assertThat(jobScheduled(first)).isTrue();
        assertThat(jobScheduled(second)).isTrue();
        long events = events(lead);

        fire(shop, first);

        assertThat(status(first)).isEqualTo("done|");
        assertThat(firedAt(first)).isNotNull();
        assertThat(reminderRows(lead))
                .containsExactly("reminded|system|actions|" + quote + "|send_quote|test.fake.contact|staff|approval|"
                        + entry(lead) + "|1|assignee|" + shop.staff().membershipId());
        assertThat(status(second)).isEqualTo("scheduled|");

        fire(shop, second);

        assertThat(status(second)).isEqualTo("done|");
        assertThat(reminderRows(lead))
                .containsExactly(
                        "reminded|system|actions|" + quote + "|send_quote|test.fake.contact|staff|approval|"
                                + entry(lead) + "|1|assignee|" + shop.staff().membershipId(),
                        "reminded|system|actions|" + quote + "|send_quote|test.fake.contact|staff|approval|"
                                + entry(lead) + "|2|admins|");
        assertThat(events(lead)).as("a reminder records no engine event").isEqualTo(events);
        assertThat(actionStatus(quote)).as("the action still waits").isEqualTo("needs_review|");
        assertThat(output)
                .contains("approval.reminded timer_id=" + first + " action_id=" + quote)
                .contains("attempt=1 to=assignee membership_id=" + shop.staff().membershipId())
                .contains("attempt=2 to=admins membership_id=null");
    }

    @Test
    void anAdminsActionAndAnUnassignedLeadsRemindTheAdminsBothTimes() {
        Shop shop = shop();
        UUID adminsLead = lead(shop, shop.staff().membershipId());
        steps.plan(
                adminsLead,
                "quote",
                new Create("send_quote", FakeActionHandlers.CONTACT_TYPE, true, ActionApproval.ADMIN));
        UUID adminsQuote = waiting(shop, adminsLead);
        UUID unassigned = lead(shop, null);
        UUID unassignedQuote = waiting(shop, unassigned);
        assertThat(actionRow(adminsQuote)).isEqualTo("needs_review|admin");

        for (UUID quote : List.of(adminsQuote, unassignedQuote)) {
            fire(shop, reminder(quote, 1));
            fire(shop, reminder(quote, 2));
        }

        assertThat(reminderTargets(adminsLead)).containsExactly("1|admins|", "2|admins|");
        assertThat(reminderTargets(unassigned)).containsExactly("1|admins|", "2|admins|");
    }

    @Test
    void whoTheFirstReminderGoesToIsDecidedWhenItFires() {
        Shop shop = shop();
        UUID lead = lead(shop, null);
        UUID quote = waiting(shop, lead);
        admin.sql("update northstar.leads set assigned_membership_id = :m where id = :id")
                .param("m", shop.staff().membershipId())
                .param("id", lead)
                .update();

        fire(shop, reminder(quote, 1));

        assertThat(reminderTargets(lead))
                .containsExactly("1|assignee|" + shop.staff().membershipId());
    }

    // P22

    @Test
    void P22_aReminderDueInQuietHoursFiresAtTheirEndInTheBusinessesTimezone() {
        for (String zone : List.of("Asia/Kolkata", "America/New_York")) {
            ZoneId id = ZoneId.of(zone);
            LocalTime now = LocalTime.now(id).truncatedTo(ChronoUnit.MINUTES);
            // Kolkata: quiet around the first reminder; New York: around the second.
            QuietHours quiet = zone.equals("Asia/Kolkata")
                    ? new QuietHours(now.plusMinutes(10), now.plusMinutes(60))
                    : new QuietHours(now.plusMinutes(90), now.plusMinutes(150));
            Shop shop = shop(zone, quiet);
            UUID lead = lead(shop, shop.staff().membershipId());
            UUID quote = waiting(shop, lead);
            Instant created = createdAt(quote);
            Instant firstDue = created.plus(Duration.ofMinutes(30));
            Instant secondDue = created.plus(Duration.ofHours(2));

            assertThat(dueAt(reminder(quote, 1))).isEqualTo(firstDue);
            assertThat(dueAt(reminder(quote, 2))).isEqualTo(secondDue);
            assertThat(fireAt(reminder(quote, 1))).isEqualTo(quiet.nextAllowed(firstDue, id));
            assertThat(fireAt(reminder(quote, 2))).isEqualTo(quiet.nextAllowed(secondDue, id));
            if (zone.equals("Asia/Kolkata")) {
                assertThat(fireAt(reminder(quote, 1))).as(zone).isAfter(firstDue);
                assertThat(fireAt(reminder(quote, 2))).as(zone).isEqualTo(secondDue);
            } else {
                assertThat(fireAt(reminder(quote, 1))).as(zone).isEqualTo(firstDue);
                assertThat(fireAt(reminder(quote, 2))).as(zone).isAfter(secondDue);
            }
        }
    }

    // Cancellation

    @Test
    void approvingOrRejectingCancelsTheReminders() {
        Shop shop = shop();
        UUID approvedLead = lead(shop, shop.staff().membershipId());
        UUID approved = waiting(shop, approvedLead);
        UUID rejectedLead = lead(shop, shop.staff().membershipId());
        UUID rejected = waiting(shop, rejectedLead);
        fire(shop, reminder(approved, 1));

        as(shop.staff(), () -> approvals.approve(approved));
        as(shop.admin(), () -> approvals.reject(rejected, MoveReason.OTHER));

        assertThat(status(reminder(approved, 1)))
                .as("a reminder done stays done")
                .isEqualTo("done|");
        assertThat(status(reminder(approved, 2))).isEqualTo("cancelled|action_decided");
        assertThat(status(reminder(rejected, 1))).isEqualTo("cancelled|action_decided");
        assertThat(status(reminder(rejected, 2))).isEqualTo("cancelled|action_decided");
    }

    @Test
    void aRefusedDecisionLeavesTheRemindersRunning() {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);
        // The member's move to Lost, before the engine processes it.
        inTransaction(shop.admin(), () -> moves.move(lead, "lost", version(lead), MoveReason.CLIENT_DECLINED, false));

        assertThatThrownBy(() -> as(shop.staff(), () -> approvals.approve(quote)))
                .hasMessageContaining("closed");

        assertThat(status(reminder(quote, 1))).isEqualTo("scheduled|");
        assertThat(status(reminder(quote, 2))).isEqualTo("scheduled|");
    }

    @Test
    void aStageChangeThatCancelsTheActionClosesItsReminders() {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);
        inTransaction(shop.staff(), () -> moves.move(lead, "done", version(lead), MoveReason.HANDLED_OFFLINE, false));

        process(shop, eventByKey("staff.action:move_stage:" + lead + ":" + version(lead)));

        assertThat(actionStatus(quote)).isEqualTo("cancelled|stage_changed");
        assertThat(status(reminder(quote, 1))).isEqualTo("cancelled|action_closed");
        assertThat(status(reminder(quote, 2))).isEqualTo("cancelled|action_closed");
    }

    @Test
    void aClosedLeadClosesItsWaitingActionsReminders() {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);
        inTransaction(shop.admin(), () -> moves.move(lead, "lost", version(lead), MoveReason.CLIENT_DECLINED, false));

        process(shop, eventByKey("staff.action:move_stage:" + lead + ":" + version(lead)));

        assertThat(actionStatus(quote)).startsWith("cancelled|");
        assertThat(status(reminder(quote, 1))).isEqualTo("cancelled|action_closed");
        assertThat(status(reminder(quote, 2))).isEqualTo("cancelled|action_closed");
    }

    @Test
    void anOptOutClosesTheWaitingSendsReminders() {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);

        UUID contact = admin.sql("select contact_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();

        // As the inbound job does on a STOP, in its transaction, as the system actor (step 2.5).
        int cancelled = SystemScope.call(
                shop.tenant(), () -> transactions.execute(status -> cancellation.cancelForOptedOutContact(contact)));

        assertThat(cancelled).isOne();

        assertThat(actionStatus(quote)).isEqualTo("cancelled|contact_opted_out");
        assertThat(status(reminder(quote, 1))).isEqualTo("cancelled|action_closed");
        assertThat(status(reminder(quote, 2))).isEqualTo("cancelled|action_closed");
    }

    @Test
    void aMoveIntoNeedsHumanAndATakeOverLeaveTheRemindersWithTheirWaitingAction() {
        Shop shop = shop();
        UUID moved = lead(shop, shop.staff().membershipId());
        UUID movedQuote = waiting(shop, moved);
        UUID takenOver = lead(shop, shop.staff().membershipId());
        UUID takenOverQuote = waiting(shop, takenOver);

        inTransaction(
                shop.admin(), () -> moves.move(moved, "needs_human", version(moved), MoveReason.CLIENT_REQUEST, false));
        process(shop, eventByKey("staff.action:move_stage:" + moved + ":" + version(moved)));
        paused(takenOver);
        process(
                shop,
                event(
                        shop,
                        takenOver,
                        "staff.action",
                        "{\"action\": \"take_over\", \"membership_id\": \""
                                + shop.admin().membershipId() + "\"}"));

        assertThat(stage(moved)).isEqualTo("needs_human");
        assertThat(stage(takenOver)).isEqualTo("needs_human");
        for (UUID quote : List.of(movedQuote, takenOverQuote)) {
            assertThat(actionStatus(quote)).as("a hand back restores the entry").isEqualTo("needs_review|");
            assertThat(status(reminder(quote, 1))).isEqualTo("scheduled|");
            assertThat(status(reminder(quote, 2))).isEqualTo("scheduled|");
        }
    }

    @Test
    void aReminderThatFiresAfterItsActionClosedIsCancelled(CapturedOutput output) {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);
        UUID first = reminder(quote, 1);
        as(shop.staff(), () -> approvals.approve(quote));
        // As if the decision had not reached the reminder: its job finds the action decided.
        admin.sql("update northstar.timers set status = 'scheduled', reason = null where id = :id")
                .param("id", first)
                .update();

        fire(shop, first);

        assertThat(status(first)).isEqualTo("cancelled|action_closed");
        assertThat(reminderRows(lead)).isEmpty();
        assertThat(output).contains("approval.reminder_cancelled timer_id=" + first);
    }

    // The list

    @Test
    void theListShowsEachWaitingActionsRemindersByAttempt() {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);
        fire(shop, reminder(quote, 1));

        Approvals.Waiting item = as(shop.staff(), () -> approvals.waiting(null, 50)).items().stream()
                .filter(waiting -> waiting.actionId().equals(quote))
                .findFirst()
                .orElseThrow();

        assertThat(item.reminders()).hasSize(2);
        Approvals.Reminder first = item.reminders().get(0);
        assertThat(first.attempt()).isEqualTo(1);
        assertThat(first.to()).isEqualTo("assignee");
        assertThat(first.membershipId()).isEqualTo(shop.staff().membershipId());
        assertThat(first.fireAt()).isEqualTo(fireAt(reminder(quote, 1)));
        assertThat(first.status()).isEqualTo("done");
        assertThat(first.firedAt()).isEqualTo(firedAt(reminder(quote, 1)));
        Approvals.Reminder second = item.reminders().get(1);
        assertThat(second.attempt()).isEqualTo(2);
        assertThat(second.to()).isEqualTo("admins");
        assertThat(second.membershipId()).isNull();
        assertThat(second.fireAt()).isEqualTo(fireAt(reminder(quote, 2)));
        assertThat(second.status()).isEqualTo("scheduled");
        assertThat(second.firedAt()).isNull();
    }

    // The sweep

    @Test
    void theSweepFiresAReminderWhoseJobWasLost() {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID quote = waiting(shop, lead);
        UUID lost = reminder(quote, 1);
        admin.sql("""
                        update northstar.timers
                        set started_at = now() - interval '1 hour', due_at = now() - interval '10 minutes',
                            fire_at = now() - interval '5 minutes'
                        where id = :id""").param("id", lost).update();

        tenantSweeper.run(new SweepTenantTimers(shop.tenant()));

        assertThat(fireJobQueued(lost)).isTrue();
        assertThat(fireJobQueued(reminder(quote, 2)))
                .as("a reminder whose time has not come is left to its own job")
                .isFalse();
    }

    // P1, P9, P10

    @Test
    void P1_anActionStartsWaitingOnceAndEachReminderRemindsOnce(CapturedOutput output) {
        Shop shop = shop();
        UUID lead = lead(shop, shop.staff().membershipId());
        UUID message = event(shop, lead, "message.received", "{}");
        process(shop, message);
        process(shop, message);
        UUID quote = quote(lead);
        UUID first = reminder(quote, 1);

        fire(shop, first);
        fire(shop, first);

        assertThat(count("select count(*) from northstar.timers where action_id = :id", quote))
                .isEqualTo(2);
        assertThat(reminderRows(lead)).hasSize(1);
        assertThat(output).contains("timer.fire_skipped timer_id=" + first + " status=done");
    }

    @Test
    void P9_aFireJobForAnotherBusinesssReminderFailsLoudlyAndChangesNothing() {
        Shop mine = shop();
        Shop theirs = shop();
        UUID lead = lead(mine, mine.staff().membershipId());
        UUID quote = waiting(mine, lead);
        UUID first = reminder(quote, 1);

        assertThatThrownBy(() -> fire(theirs, first)).isInstanceOf(IllegalStateException.class);

        assertThat(status(first)).isEqualTo("scheduled|");
        assertThat(reminderRows(lead)).isEmpty();
        List<TimerRows.Reminder> seen = TenantScope.call(
                new TenantContext(theirs.tenant(), theirs.admin().userId(), Role.ADMIN),
                () -> transactions.execute(status -> reminders.of(List.of(quote))));
        assertThat(seen).as("another business's reminders are not seen").isEmpty();
    }

    @Test
    void P10_remindersNeedATenantContext() {
        assertThatThrownBy(() -> fireJob.run(new FireTimer(null, UUID.randomUUID())))
                .isInstanceOf(JobTenantException.class);
        assertThatThrownBy(() -> transactions.execute(status -> reminders.of(List.of(UUID.randomUUID()))))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> transactions.executeWithoutResult(
                        status -> reminders.cancel(UUID.randomUUID(), ApprovalReminders.ACTION_DECIDED)))
                .isInstanceOf(MissingTenantContextException.class);
    }

    @Test
    void aRemindersRecipientFollowsItsAttemptTheActionsApproverAndTheLeadsAssignee() {
        UUID member = UUID.randomUUID();
        assertThat(ApprovalReminders.to(1, "staff", member)).isEqualTo("assignee");
        assertThat(ApprovalReminders.to(1, "staff", null)).isEqualTo("admins");
        assertThat(ApprovalReminders.to(1, "admin", member)).isEqualTo("admins");
        assertThat(ApprovalReminders.to(2, "staff", member)).isEqualTo("admins");
    }

    // Helpers

    private record Shop(UUID tenant, TestData.Member admin, TestData.Member staff) {}

    /** A business in approval mode, in UTC, quiet only far from now, so that no reminder moves. */
    private Shop shop() {
        LocalTime now = LocalTime.now(ZoneId.of("UTC")).truncatedTo(ChronoUnit.MINUTES);
        return shop("UTC", new QuietHours(now.plusHours(12), now.plusHours(13)));
    }

    /** A business in approval mode on {@link #CONFIG}, in this timezone with these quiet hours, an admin and staff. */
    private Shop shop(String timezone, QuietHours quiet) {
        TestData.Member owner = data.member("admin");
        data.approvalMode(owner.tenantId(), true);
        admin.sql("update northstar.tenants set timezone = :zone, quiet_hours = cast(:quiet as jsonb) where id = :t")
                .param("zone", timezone)
                .param("quiet", "{\"start\": \"" + quiet.start() + "\", \"end\": \"" + quiet.end() + "\"}")
                .param("t", owner.tenantId())
                .update();
        data.workflow(owner.tenantId(), CONFIG);
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        return new Shop(owner.tenantId(), owner, new TestData.Member(owner.tenantId(), staffUser, staff));
    }

    /** A lead in New, assigned to this member (null: unassigned). */
    private UUID lead(Shop shop, UUID assignee) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, assignee);
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           assigned_membership_id)
                        select :t, :contact, :conversation, current_version_id, 'new', 'direct', gen_random_uuid(),
                               :assignee
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("assignee", assignee)
                .query(UUID.class)
                .single();
    }

    /** Moves the lead into Work, whose quote now waits for review, and returns the quote. */
    private UUID waiting(Shop shop, UUID lead) {
        process(shop, event(shop, lead, "message.received", "{}"));
        assertThat(stage(lead)).isEqualTo("work");
        UUID quote = quote(lead);
        assertThat(actionStatus(quote)).isEqualTo("needs_review|");
        return quote;
    }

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

    private <T> T as(TestData.Member member, Supplier<T> work) {
        Role role = member.membershipId().equals(adminMembership(member.tenantId())) ? Role.ADMIN : Role.STAFF;
        return TenantScope.call(new TenantContext(member.tenantId(), member.userId(), role), work);
    }

    /** A member's stage move runs inside the caller's transaction (LeadMoves is MANDATORY). */
    private <T> T inTransaction(TestData.Member member, Supplier<T> work) {
        return as(member, () -> transactions.execute(status -> work.get()));
    }

    private UUID adminMembership(UUID tenant) {
        return admin.sql("select id from northstar.memberships where tenant_id = :t and role = 'admin' limit 1")
                .param("t", tenant)
                .query(UUID.class)
                .single();
    }

    private void paused(UUID lead) {
        admin.sql("""
                        update northstar.conversations set automation_paused = true
                        where id = (select conversation_id from northstar.leads where id = :lead)""").param("lead", lead).update();
    }

    private void process(Shop shop, UUID event) {
        engine.run(new ProcessEngineEvent(shop.tenant(), event));
    }

    private void fire(Shop shop, UUID timer) {
        fireJob.run(new FireTimer(shop.tenant(), timer));
    }

    private UUID quote(UUID lead) {
        return admin.sql("select id from northstar.actions where lead_id = :lead and step_action = 'send_quote'")
                .param("lead", lead)
                .query(UUID.class)
                .single();
    }

    /** status|cancel reason. */
    private String actionStatus(UUID action) {
        return admin.sql("select status || '|' || coalesce(cancel_reason, '') from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    /** status|approval. */
    private String actionRow(UUID action) {
        return admin.sql("select status || '|' || approval from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    private Instant createdAt(UUID action) {
        return instant("select created_at from northstar.actions where id = :id", action);
    }

    /** The action's reminder of this attempt. */
    private UUID reminder(UUID action, int attempt) {
        return admin.sql("select id from northstar.timers where action_id = :action and attempt = :attempt")
                .param("action", action)
                .param("attempt", attempt)
                .query(UUID.class)
                .single();
    }

    /** type|key|attempt|status|reason|lead|no stage entry or step|due|fire. */
    private String timer(UUID timer) {
        String row = admin.sql("""
                        select type || '|' || timer_key || '|' || attempt || '|' || status || '|'
                               || coalesce(reason, '') || '|' || lead_id || '|'
                               || (stage_entry_id is null and step_index is null and step_action is null)
                        from northstar.timers where id = :id""").param("id", timer).query(String.class).single();
        return row + "|" + dueAt(timer) + "|" + fireAt(timer);
    }

    /** status|reason. */
    private String status(UUID timer) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    private Instant startedAt(UUID timer) {
        return instant("select started_at from northstar.timers where id = :id", timer);
    }

    private Instant dueAt(UUID timer) {
        return instant("select due_at from northstar.timers where id = :id", timer);
    }

    private Instant fireAt(UUID timer) {
        return instant("select fire_at from northstar.timers where id = :id", timer);
    }

    private Instant firedAt(UUID timer) {
        return instant("select fired_at from northstar.timers where id = :id", timer);
    }

    private Instant instant(String sql, UUID id) {
        OffsetDateTime at =
                admin.sql(sql).param("id", id).query(OffsetDateTime.class).single();
        return at == null ? null : at.toInstant();
    }

    /**
     * summary|actor|ref table|ref|action|type|approval|mode|stage entry|attempt|to|membership of the lead's reminder
     * rows.
     */
    private List<String> reminderRows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || ref_table || '|' || ref_id || '|'
                               || (data->>'action') || '|' || (data->>'type') || '|' || (data->>'approval') || '|'
                               || (data->>'mode') || '|' || (data->>'stage_entry_id') || '|' || (data->>'attempt')
                               || '|' || (data->>'to') || '|' || coalesce(data->>'membership_id', '')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'approval' and summary = 'reminded'
                        order by (data->>'attempt')""").param("lead", lead).query(String.class).list();
    }

    /** attempt|to|membership of the lead's reminder rows. */
    private List<String> reminderTargets(UUID lead) {
        return admin.sql("""
                        select (data->>'attempt') || '|' || (data->>'to') || '|' || coalesce(data->>'membership_id', '')
                        from northstar.timeline_events
                        where lead_id = :lead and type = 'approval' and summary = 'reminded'
                        order by (data->>'attempt')""").param("lead", lead).query(String.class).list();
    }

    private String stage(UUID lead) {
        return admin.sql("select stage from northstar.leads where id = :id")
                .param("id", lead)
                .query(String.class)
                .single();
    }

    private int version(UUID lead) {
        return admin.sql("select version from northstar.leads where id = :id")
                .param("id", lead)
                .query(Integer.class)
                .single();
    }

    private UUID entry(UUID lead) {
        return admin.sql("select stage_entry_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private long events(UUID lead) {
        return count("select count(*) from northstar.events where lead_id = :id", lead);
    }

    private UUID eventByKey(String key) {
        return admin.sql("select id from northstar.events where dedupe_key = :key")
                .param("key", key)
                .query(UUID.class)
                .single();
    }

    /** Whether the job recorded with the timer exists in JobRunr. */
    private boolean jobScheduled(UUID timer) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs j
                        join northstar.timers t on j.id = cast(t.job_id as text)
                        where t.id = :id""").param("id", timer).query(Long.class).single() > 0;
    }

    /** Whether the sweep queued a fire job for the timer. */
    private boolean fireJobQueued(UUID timer) {
        return admin.sql("""
                        select count(*) from jobrunr.jobrunr_jobs
                        where jobsignature like '%FireTimer%' and jobasjson like '%' || :id || '%'
                          and state = 'ENQUEUED'""").param("id", timer.toString()).query(Long.class).single() > 0;
    }

    private long count(String sql, UUID id) {
        return admin.sql(sql).param("id", id).query(Long.class).single();
    }
}
