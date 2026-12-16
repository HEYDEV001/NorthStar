package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.JobTenantException;
import com.northstar.jobs.Jobs;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The engine's event processor (step 3.4a, workflow-spec.md section 6) against Postgres with RLS on: each event once
 * (P1), a lead's events one at a time in received order, the global triggers (take over, hand back, a member's move, an
 * opt-out), automation paused, exits by event on the lead's own version (W36), lead-less and unrunnable events, the
 * retry schedule and the final failure (section 10), and the context it needs (P9, P10). The events are stored as the
 * table's owner, so each test chooses their order and age; the paths that record them are covered end to end in
 * EngineEventsEndToEndTests.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class EngineEventProcessorTests {

    private final ProcessEngineEventHandler job;
    private final TestData data;
    private final JdbcClient admin;

    EngineEventProcessorTests(@Autowired ProcessEngineEventHandler job, @Autowired PostgresAdmin postgres) {
        this.job = job;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private record Shop(UUID tenant, TestData.Member owner, UUID workflow, UUID version) {}

    private Shop shop(String config) {
        TestData.Member owner = data.member("admin");
        TestData.Published published = data.workflow(owner.tenantId(), config);
        return new Shop(owner.tenantId(), owner, published.workflowId(), published.versionId());
    }

    // Once, in order

    @Test
    void P1_anEventProcessedTwiceChangesNothing(CapturedOutput output) {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        UUID message = event(shop, lead, "message.received", "{}", "1 second");

        process(shop, message);
        String processed = state(message);
        List<String> timeline = rows(lead);
        process(shop, message);
        process(shop, message);

        assertThat(processed).isEqualTo("moved|0||false|true");
        assertThat(state(message))
                .as("processed_at and the outcome stay as the first run left them")
                .isEqualTo(processed);
        assertThat(processedAt(message)).isNotNull();
        assertThat(leadState(lead)).isEqualTo("qualifying||open|1");
        assertThat(rows(lead))
                .isEqualTo(timeline)
                .containsExactly("exit|contact||events|" + message + "|new>qualifying|message.received||false|1");
        assertThat(output.getAll())
                .containsOnlyOnce("engine.event_processed event_id=" + message + " lead_id=" + lead
                        + " type=message.received outcome=moved");
    }

    @Test
    void aLeadsEventsAreProcessedOneAtATimeInReceivedOrder() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        // Stored out of order: the take over first, then the two messages received before it.
        UUID takeOver = event(shop, lead, "staff.action", staffAction("take_over", shop), "1 second");
        UUID first = event(shop, lead, "message.received", "{}", "3 seconds");
        UUID second = event(shop, lead, "message.received", "{}", "2 seconds");

        process(shop, takeOver);

        assertThat(state(first)).isEqualTo("moved|0||false|true");
        assertThat(state(second))
                .as("Qualifying has no exit on message.received")
                .isEqualTo("no_exit|0||false|true");
        assertThat(state(takeOver)).isEqualTo("moved|0||false|true");
        assertThat(processedAt(first)).isBeforeOrEqualTo(processedAt(second));
        assertThat(processedAt(second)).isBeforeOrEqualTo(processedAt(takeOver));
        assertThat(leadState(lead)).isEqualTo("needs_human|qualifying|open|2");
        assertThat(rows(lead))
                .containsExactly(
                        "exit|contact||events|" + first + "|new>qualifying|message.received||false|1",
                        "needs_human|staff|" + shop.owner().membershipId() + "|events|" + takeOver
                                + "|qualifying>needs_human|staff.action|conversation_taken_over|false|2");
    }

    @Test
    void anEventStoredAfterALaterStampedOneIsProcessedWhenSeenAndNeverSkipped() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "qualifying", null);
        UUID later = event(shop, lead, "message.received", "{}", "1 second");
        process(shop, later);

        UUID earlier = event(shop, lead, "message.received", "{}", "1 minute");
        process(shop, earlier);

        assertThat(state(later)).isEqualTo("no_exit|0||false|true");
        assertThat(state(earlier)).isEqualTo("no_exit|0||false|true");
    }

    // What each event does

    @Test
    void anEventWithNoLeadIsClosedAsNoLead() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID status = event(shop, null, "message.status", "{}", "1 second");

        process(shop, status);
        process(shop, status);

        assertThat(state(status)).isEqualTo("no_lead|0||false|true");
    }

    @Test
    void aMembersStageMoveIsAMoveAlreadyMadeAndAnOptOutNeverChangesStage() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        UUID move = event(
                shop,
                lead,
                "staff.action",
                "{\"action\": \"move_stage\", \"from\": \"new\", \"to\": \"qualifying\", \"membership_id\": \""
                        + shop.owner().membershipId() + "\"}",
                "2 seconds");
        UUID optOut = event(shop, lead, "optout.received", "{}", "1 second");

        process(shop, optOut);

        assertThat(state(move)).isEqualTo("member_move|0||false|true");
        assertThat(state(optOut)).isEqualTo("opted_out|0||false|true");
        assertThat(leadState(lead)).as("neither moves the lead").isEqualTo("new||open|0");
        assertThat(rows(lead)).isEmpty();
    }

    @Test
    void aTakeOverSendsTheLeadToNeedsHumanAndAHandBackReturnsItWithTheMemberOnTheTimeline() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "qualifying", null);
        UUID member = shop.owner().membershipId();
        UUID takeOver = event(shop, lead, "staff.action", staffAction("take_over", shop), "3 seconds");
        UUID handBack = event(shop, lead, "staff.action", staffAction("hand_back", shop), "2 seconds");
        UUID again = event(shop, lead, "staff.action", staffAction("hand_back", shop), "1 second");

        process(shop, again);

        assertThat(state(takeOver)).isEqualTo("moved|0||false|true");
        assertThat(state(handBack)).isEqualTo("moved|0||false|true");
        assertThat(state(again))
                .as("a lead not in Needs Human is left as it is")
                .isEqualTo("unchanged|0||false|true");
        assertThat(leadState(lead)).isEqualTo("qualifying||open|2");
        assertThat(rows(lead))
                .containsExactly(
                        "needs_human|staff|" + member + "|events|" + takeOver
                                + "|qualifying>needs_human|staff.action|conversation_taken_over|false|1",
                        "hand_back|staff|" + member + "|events|" + handBack
                                + "|needs_human>qualifying|staff.action||false|2");
    }

    @Test
    void aTakeOverOfALeadAlreadyInNeedsHumanLeavesItAndTheHandBackReturnsToTheStageBefore() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "needs_human", "scored");
        UUID takeOver = event(shop, lead, "staff.action", staffAction("take_over", shop), "2 seconds");
        UUID handBack = event(shop, lead, "staff.action", staffAction("hand_back", shop), "1 second");

        process(shop, handBack);

        assertThat(state(takeOver)).isEqualTo("unchanged|0||false|true");
        assertThat(state(handBack)).isEqualTo("moved|0||false|true");
        assertThat(leadState(lead)).isEqualTo("scored||open|1");
    }

    @Test
    void aTakeOverOfAClosedLeadIsNotAllowed() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "lost", null);
        UUID takeOver = event(shop, lead, "staff.action", staffAction("take_over", shop), "1 second");

        process(shop, takeOver);

        assertThat(state(takeOver)).isEqualTo("not_allowed|0||false|true");
        assertThat(leadState(lead)).isEqualTo("lost||closed|0");
    }

    @Test
    void whileAutomationIsPausedTheEngineMovesNothingAndNothingIsReplayedOnHandBack() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        UUID conversation = conversationOf(lead);
        pause(conversation, shop.owner().membershipId());
        UUID takeOver = event(shop, lead, "staff.action", staffAction("take_over", shop), "4 seconds");
        UUID message = event(shop, lead, "message.received", "{}", "3 seconds");

        process(shop, message);

        assertThat(state(takeOver)).as("a take over is a global trigger").isEqualTo("moved|0||false|true");
        assertThat(state(message)).isEqualTo("automation_paused|0||false|true");
        assertThat(leadState(lead)).isEqualTo("needs_human|new|open|1");

        admin.sql("""
                        update northstar.conversations
                        set automation_paused = false, taken_over_by_membership_id = null, taken_over_at = null
                        where id = :id""").param("id", conversation).update();
        UUID handBack = event(shop, lead, "staff.action", staffAction("hand_back", shop), "1 second");
        process(shop, handBack);

        assertThat(state(handBack)).isEqualTo("moved|0||false|true");
        assertThat(state(message)).as("never processed again").isEqualTo("automation_paused|0||false|true");
        assertThat(leadState(lead))
                .as("the message that would have moved New to Qualifying is not replayed")
                .isEqualTo("new||open|2");
    }

    @Test
    void aManualLeadsLeadCreatedFindsNoExitInRevisionOneAndItsFirstMessageMovesIt() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = data.leadInStage(shop.tenant(), shop.version(), shop.owner().membershipId(), "new", null);
        UUID created = event(
                shop,
                lead,
                "lead.created",
                "{\"origin\": \"manual\", \"membership_id\": \"" + shop.owner().membershipId() + "\"}",
                "2 seconds");

        process(shop, created);

        assertThat(state(created)).isEqualTo("no_exit|0||false|true");
        assertThat(leadState(lead))
                .as("it waits in New until the client writes")
                .isEqualTo("new||open|0");

        // No conversation yet, so nothing is paused; the client's first message links one and moves the lead.
        UUID message = event(shop, lead, "message.received", "{}", "1 second");
        process(shop, message);
        assertThat(state(message)).isEqualTo("moved|0||false|true");
        assertThat(leadState(lead)).isEqualTo("qualifying||open|1");
    }

    @Test
    void eventsTheEngineCannotActOnAreClosedWithWhy() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID deleted = leadWithConversation(shop, "new", null);
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", deleted)
                .update();
        UUID undeclared = leadWithConversation(shop, "quoted", null);
        Shop unrunnable = shop(StageMoveConfigs.SCHEMA_VERSION_3);
        UUID unsupported = data.leadInStage(unrunnable.tenant(), unrunnable.version(), null, "new", null);

        UUID toDeleted = event(shop, deleted, "message.received", "{}", "1 second");
        UUID toDeletedTakeOver = event(shop, deleted, "staff.action", staffAction("take_over", shop), "0 seconds");
        UUID toUndeclared = event(shop, undeclared, "message.received", "{}", "1 second");
        UUID toUnsupported = event(unrunnable, unsupported, "message.received", "{}", "1 second");
        process(shop, toDeletedTakeOver);
        process(shop, toUndeclared);
        process(unrunnable, toUnsupported);

        assertThat(state(toDeleted)).isEqualTo("not_found|0||false|true");
        assertThat(state(toDeletedTakeOver)).isEqualTo("not_found|0||false|true");
        assertThat(state(toUndeclared)).isEqualTo("not_allowed|0||false|true");
        assertThat(state(toUnsupported)).isEqualTo("version_unsupported|0||false|true");
    }

    @Test
    void anExitsConditionDecidesTheEventsOutcomeOnTheLeadAsTheEngineReadsIt() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "qualifying", null);
        UUID entry = UUID.randomUUID();
        admin.sql("update northstar.leads set stage_entry_id = :entry where id = :id")
                .param("entry", entry)
                .param("id", lead)
                .update();
        String turn = "{\"stage_entry_id\": \"" + entry + "\"}";
        UUID early = event(shop, lead, "ai.fields_extracted", turn, "2 seconds");

        process(shop, early);
        assertThat(state(early))
                .as("revision 1's Qualifying → Scored needs every required field")
                .isEqualTo("condition_false|0||false|true");
        assertThat(leadState(lead)).isEqualTo("qualifying||open|0");

        admin.sql("""
                        update northstar.leads
                        set service = 'Car shoot', event_date = '2026-12-14', event_time = '10:00', location = 'Pune',
                            budget_paise = 2000000
                        where id = :id""").param("id", lead).update();
        UUID captured = event(shop, lead, "ai.fields_extracted", turn, "1 second");
        process(shop, captured);
        assertThat(state(captured)).isEqualTo("moved|0||false|true");
        assertThat(leadState(lead)).isEqualTo("scored||open|1");
        assertThat(rows(lead))
                .singleElement()
                .satisfies(row -> assertThat(row).startsWith("exit|ai||events|" + captured + "|qualifying>scored|"));
    }

    @Test
    void W36_aLeadFollowsItsOwnVersionsExitsAfterAnotherIsPublished() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID onV1 = leadWithConversation(shop, "new", null);
        String v2 = StageMoveConfigs.revision1()
                .replace(
                        "{\"to\": \"qualifying\", \"on\": \"message.received\"}",
                        "{\"to\": \"qualifying\", \"on\": \"button.clicked\"}");
        UUID version2 = data.publish(shop.tenant(), shop.workflow(), 2, v2);
        UUID onV2 = data.leadInStage(shop.tenant(), version2, null, "new", null);

        UUID tapOnV1 = event(shop, onV1, "button.clicked", "{}", "2 seconds");
        UUID messageOnV1 = event(shop, onV1, "message.received", "{}", "1 second");
        UUID messageOnV2 = event(shop, onV2, "message.received", "{}", "2 seconds");
        UUID tapOnV2 = event(shop, onV2, "button.clicked", "{}", "1 second");
        process(shop, messageOnV1);
        process(shop, tapOnV2);

        assertThat(state(tapOnV1)).isEqualTo("no_exit|0||false|true");
        assertThat(state(messageOnV1)).isEqualTo("moved|0||false|true");
        assertThat(state(messageOnV2)).isEqualTo("no_exit|0||false|true");
        assertThat(state(tapOnV2)).isEqualTo("moved|0||false|true");
    }

    // Failures (workflow-spec.md section 10, the engine-event row)

    @Test
    void aFailedAttemptIsRetriedOnTheScheduleAndTheLeadsLaterEventsWaitBehindIt(CapturedOutput output) {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        UUID message = event(shop, lead, "message.received", "{}", "2 seconds");
        UUID behind = event(shop, lead, "message.received", "{}", "1 second");

        Instant before = Instant.now();
        withFailingTimeline(lead, "40001", () -> process(shop, message));

        assertThat(state(message)).isEqualTo("|1|database_conflict|true|false");
        assertThat(state(behind)).as("it waits behind the failed one").isEqualTo("|0||false|false");
        assertThat(nextAttemptAt(message))
                .as("the first retry waits 30 seconds")
                .isBetween(before.plus(Duration.ofSeconds(29)), Instant.now().plus(Duration.ofSeconds(31)));
        assertThat(jobState(Jobs.jobId("engine-event", message, "retry", 1))).isEqualTo("SCHEDULED");
        assertThat(leadState(lead))
                .as("everything the attempt did is rolled back")
                .isEqualTo("new||open|0");
        assertThat(output.getAll())
                .contains("engine.event_failed event_id=" + message + " lead_id=" + lead
                        + " type=message.received attempt=1 error=database_conflict final=false")
                .doesNotContain("test failure");

        // The later event's own job finds the failed one waiting and leaves both.
        process(shop, behind);
        assertThat(state(behind)).isEqualTo("|0||false|false");
        assertThat(output.getAll()).contains("engine.event_waiting event_id=" + message + " lead_id=" + lead);

        // Its retry is due: it succeeds, its code is cleared, and the later event goes on.
        makeDue(message);
        process(shop, message);
        assertThat(state(message)).isEqualTo("moved|1||false|true");
        assertThat(state(behind)).isEqualTo("no_exit|0||false|true");
        assertThat(leadState(lead)).isEqualTo("qualifying||open|1");
    }

    @Test
    void afterTheLastAttemptTheEventFailsForGoodAndTheLeadsLaterEventsGoOn(CapturedOutput output) {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        UUID message = event(shop, lead, "message.received", "{}", "2 seconds");
        UUID behind = event(shop, lead, "staff.action", staffAction("move_stage", shop), "1 second");
        // Five attempts have failed already, and the sixth (the last) is due.
        admin.sql("""
                        update northstar.events
                        set attempts = 5, error_code = 'processing_failed', next_attempt_at = now() - interval '1 minute'
                        where id = :id""").param("id", message).update();

        withFailingTimeline(lead, "P0001", () -> process(shop, message));

        assertThat(state(message)).isEqualTo("failed|6|processing_failed|false|true");
        assertThat(state(behind)).as("the lead's later events go on").isEqualTo("member_move|0||false|true");
        assertThat(leadState(lead)).as("the lead stays where it is").isEqualTo("new||open|0");
        assertThat(output.getAll())
                .contains("engine.event_failed event_id=" + message + " lead_id=" + lead
                        + " type=message.received attempt=6 error=processing_failed final=true")
                .doesNotContain("engine.event_failed_repeatedly event_id=" + message);
        assertThat(jobExists(Jobs.jobId("engine-event", message, "retry", 6)))
                .as("no retry after the last attempt")
                .isFalse();

        process(shop, message);
        assertThat(state(message))
                .as("a failed event is never processed again")
                .isEqualTo("failed|6|processing_failed|false|true");
    }

    @Test
    void theThirdFailedAttemptRaisesTheRepeatedFailureAlert(CapturedOutput output) {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        UUID message = event(shop, lead, "message.received", "{}", "1 second");
        admin.sql("""
                        update northstar.events
                        set attempts = 2, error_code = 'processing_failed', next_attempt_at = now() - interval '1 minute'
                        where id = :id""").param("id", message).update();

        withFailingTimeline(lead, "P0001", () -> process(shop, message));

        assertThat(state(message)).isEqualTo("|3|processing_failed|true|false");
        assertThat(output.getAll())
                .containsOnlyOnce("engine.event_failed_repeatedly event_id=" + message + " lead_id=" + lead
                        + " attempts=3 error=processing_failed");
        assertThat(nextAttemptAt(message))
                .as("the third retry waits 5 minutes")
                .isAfter(Instant.now().plus(Duration.ofMinutes(4)));
        assertThat(jobState(Jobs.jobId("engine-event", message, "retry", 3))).isEqualTo("SCHEDULED");
    }

    // Context

    @Test
    void P10_aJobWithoutATenantFailsLoudlyAndProcessesNothing() {
        Shop shop = shop(StageMoveConfigs.revision1());
        UUID lead = leadWithConversation(shop, "new", null);
        UUID message = event(shop, lead, "message.received", "{}", "1 second");

        assertThatThrownBy(() -> asWorker(() -> job.run(new ProcessEngineEvent(null, message))))
                .isInstanceOf(JobTenantException.class);
        assertThat(state(message)).isEqualTo("|0||false|false");
        assertThat(leadState(lead)).isEqualTo("new||open|0");
    }

    @Test
    void P9_aJobNamingAnotherTenantsEventFailsLoudlyAndTouchesNothing(CapturedOutput output) {
        Shop shop = shop(StageMoveConfigs.revision1());
        Shop other = shop(StageMoveConfigs.revision1());
        UUID foreignLead = leadWithConversation(other, "new", null);
        UUID foreign = event(other, foreignLead, "message.received", "{}", "1 second");

        assertThatThrownBy(() -> process(shop, foreign)).isInstanceOf(IllegalStateException.class);
        assertThat(output.getAll()).contains("engine.event_missing event_id=" + foreign);
        assertThat(state(foreign)).isEqualTo("|0||false|false");
        assertThat(leadState(foreignLead)).isEqualTo("new||open|0");
    }

    // Helpers

    /** A lead in this stage for a new contact with a conversation (previousStage only in Needs Human). */
    private UUID leadWithConversation(Shop shop, String stage, String previousStage) {
        UUID contact = data.contact(shop.tenant());
        UUID conversation = data.conversation(shop.tenant(), contact, null);
        return admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, previous_stage, origin,
                           closed_at)
                        values (:t, :contact, :conversation, :version, :stage, :previous, 'direct',
                                case when :stage in ('junk', 'lost', 'completed', 'cancelled') then now() end)
                        returning id""")
                .param("t", shop.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("version", shop.version())
                .param("stage", stage)
                .param("previous", previousStage)
                .query(UUID.class)
                .single();
    }

    /** An unprocessed event of the lead (null: none), received that long ago (a Postgres interval). */
    private UUID event(Shop shop, UUID lead, String type, String payload, String age) {
        return admin.sql("""
                        insert into northstar.events (tenant_id, lead_id, type, dedupe_key, payload, received_at)
                        values (:t, :lead, :type, :key, cast(:payload as jsonb), now() - cast(:age as interval))
                        returning id""")
                .param("t", shop.tenant())
                .param("lead", lead)
                .param("type", type)
                .param("key", type + ":" + UUID.randomUUID())
                .param("payload", payload)
                .param("age", age)
                .query(UUID.class)
                .single();
    }

    /** A staff.action payload as step 2.9c (take over, hand back) or 3.3 (move_stage) records it, by the owner. */
    private static String staffAction(String action, Shop shop) {
        return "{\"action\": \"" + action + "\", \"membership_id\": \""
                + shop.owner().membershipId() + "\"}";
    }

    private void process(Shop shop, UUID eventId) {
        asWorker(() -> job.run(new ProcessEngineEvent(shop.tenant(), eventId)));
    }

    /** As a worker thread runs it: with no web request bound (the system context refuses one). */
    private static void asWorker(Runnable work) {
        RequestAttributes bound = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.resetRequestAttributes();
        try {
            work.run();
        } finally {
            if (bound != null) RequestContextHolder.setRequestAttributes(bound);
        }
    }

    /**
     * Runs the work while a test-only trigger, created as postgres, fails every timeline row of this lead with the
     * SQLSTATE given, so a move of it fails and rolls back.
     */
    private void withFailingTimeline(UUID lead, String sqlState, Runnable work) {
        admin.sql("""
                        create function public.test_fail_engine_timeline() returns trigger language plpgsql as $$
                        begin
                          if new.lead_id = '%s' then raise exception 'test failure' using errcode = '%s'; end if;
                          return new;
                        end $$""".formatted(lead, sqlState)).update();
        admin.sql("""
                        create trigger test_fail_engine_timeline before insert on northstar.timeline_events
                          for each row execute function public.test_fail_engine_timeline()""").update();
        try {
            work.run();
        } finally {
            admin.sql("drop trigger test_fail_engine_timeline on northstar.timeline_events")
                    .update();
            admin.sql("drop function public.test_fail_engine_timeline()").update();
        }
    }

    private void makeDue(UUID event) {
        admin.sql("update northstar.events set next_attempt_at = now() - interval '1 second' where id = :id")
                .param("id", event)
                .update();
    }

    private void pause(UUID conversation, UUID membership) {
        admin.sql("""
                        update northstar.conversations
                        set automation_paused = true, taken_over_by_membership_id = :m, taken_over_at = now()
                        where id = :id""").param("m", membership).param("id", conversation).update();
    }

    private UUID conversationOf(UUID lead) {
        return admin.sql("select conversation_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    /** outcome|attempts|error_code|whether a retry is due|whether processed */
    private String state(UUID event) {
        return admin.sql("""
                        select coalesce(outcome, '') || '|' || attempts || '|' || coalesce(error_code, '') || '|'
                               || (next_attempt_at is not null)::text || '|' || (processed_at is not null)::text
                        from northstar.events where id = :id""").param("id", event).query(String.class).single();
    }

    private Instant processedAt(UUID event) {
        OffsetDateTime at = admin.sql("select processed_at from northstar.events where id = :id")
                .param("id", event)
                .query((row, n) -> row.getObject(1, OffsetDateTime.class))
                .single();
        return at == null ? null : at.toInstant();
    }

    private Instant nextAttemptAt(UUID event) {
        return admin.sql("select next_attempt_at from northstar.events where id = :id")
                .param("id", event)
                .query((row, n) -> row.getObject(1, OffsetDateTime.class))
                .single()
                .toInstant();
    }

    private boolean jobExists(UUID jobId) {
        return admin.sql("select count(*) from jobrunr.jobrunr_jobs where id = :id")
                        .param("id", jobId.toString())
                        .query(Long.class)
                        .single()
                > 0;
    }

    /** The job's JobRunr state (SCHEDULED for a retry waiting its turn). */
    private String jobState(UUID jobId) {
        return admin.sql("select state from jobrunr.jobrunr_jobs where id = :id")
                .param("id", jobId.toString())
                .query(String.class)
                .single();
    }

    /** stage|previous_stage|open or closed|version */
    private String leadState(UUID lead) {
        return admin.sql("""
                        select stage || '|' || coalesce(previous_stage, '') || '|'
                               || case when closed_at is null then 'open' else 'closed' end || '|' || version
                        from northstar.leads where id = :id""").param("id", lead).query(String.class).single();
    }

    /** summary|actor|membership|ref table|ref|from>to|trigger|reason|forced|lead version, oldest first. */
    private List<String> rows(UUID lead) {
        return admin.sql("""
                        select summary || '|' || actor_type || '|' || coalesce(actor_membership_id::text, '') || '|'
                               || coalesce(ref_table, '') || '|' || coalesce(ref_id::text, '') || '|'
                               || coalesce(data->>'from', '') || '>' || (data->>'to') || '|'
                               || coalesce(data->>'trigger', '') || '|' || coalesce(data->>'reason', '') || '|'
                               || (data->>'forced') || '|' || (data->>'lead_version')
                        from northstar.timeline_events where lead_id = :lead and type = 'stage_changed'
                        order by occurred_at, id""").param("lead", lead).query(String.class).list();
    }
}
