package com.northstar.crm.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.workflow.Attention;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The needs-attention API (step 3.8a, workflow-spec.md section 10) through the real login path, against Postgres with
 * RLS on: each kind of item with its detail, newest first, paged; what leaves the list; how each item is resolved; who
 * sees which item (P9, P11); Acknowledge with an Idempotency-Key (P21), its record and audit entry, and every refusal
 * with its code; a template acknowledged per change; two members acknowledging one item at once; and no tenant context
 * (P10).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AttentionApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "attention-api-test";

    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work"},
               {"key": "lost"},
               {"key": "needs_human", "name": "Needs Human"}
             ]}""";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;
    private final Attention attention;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    AttentionApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired PostgresAdmin postgres,
            @Autowired Attention attention) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
        this.attention = attention;
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    /** A business on {@link #CONFIG}, with an admin and two staff members. */
    private record Team(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague) {}

    private Team team() {
        TestData.Member owner = data.member("admin");
        data.workflow(owner.tenantId(), CONFIG);
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        return new Team(
                owner.tenantId(), owner.userId(), owner.membershipId(), staffUser, staff, colleagueUser, colleague);
    }

    // The list

    @Test
    void eachKindIsListedNewestFirstWithItsDetail() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID template = categoryChanged(team, 10);
        UUID failedEvent = failedEvent(team, lead.id(), 20);
        UUID delivery = deliveryFailed(team, lead, 30);
        UUID followUp = unsentFollowUp(team, lead, 40);
        UUID stopped = stoppedStep(team, lead, lead.entry(), 1, "no_conversation", 50);
        stoppedStep(team, lead, lead.entry(), 0, "action_failed", 60);
        UUID failed = failedAction(team, lead.id(), lead.entry(), 0, 60);

        JsonNode page = json(list(team.adminUser(), ""), 200);

        assertThat(kinds(page))
                .containsExactly(
                        "template_category_changed",
                        "event_failed",
                        "delivery_failed",
                        "unsent_follow_up",
                        "stopped_step",
                        "failed_action");
        assertThat(ids(page)).containsExactly(template, failedEvent, delivery, followUp, stopped, failed);
        assertThat(page.get("nextCursor").isNull()).isTrue();
        JsonNode items = page.get("items");

        JsonNode templateItem = items.get(0);
        assertThat(templateItem.get("resolution").stringValue()).isEqualTo("acknowledge");
        assertThat(templateItem.get("lead").isNull()).isTrue();
        assertThat(templateItem.get("at").stringValue()).endsWith("Z");
        assertThat(templateItem.get("detail").get("language").stringValue()).isEqualTo("en");
        assertThat(templateItem.get("detail").get("category").stringValue()).isEqualTo("MARKETING");
        assertThat(templateItem.get("detail").get("previousCategory").stringValue())
                .isEqualTo("UTILITY");
        assertThat(templateItem.get("detail").get("changedAt").stringValue()).endsWith("Z");

        JsonNode eventItem = items.get(1);
        assertThat(eventItem.get("lead").get("id").stringValue())
                .isEqualTo(lead.id().toString());
        assertThat(eventItem.get("lead").get("stage").stringValue()).isEqualTo("work");
        assertThat(eventItem.get("lead").get("stageName").stringValue()).isEqualTo("Work");
        assertThat(eventItem.get("detail").get("eventType").stringValue()).isEqualTo("lead.created");
        assertThat(eventItem.get("detail").get("attempts").intValue()).isEqualTo(6);
        assertThat(eventItem.get("detail").get("errorCode").stringValue()).isEqualTo("processing_failed");

        JsonNode deliveryItem = items.get(2);
        assertThat(deliveryItem.get("detail").get("messageId").stringValue())
                .isEqualTo(lead.message().toString());
        assertThat(deliveryItem.get("detail").get("conversationId").stringValue())
                .isEqualTo(lead.conversation().toString());
        assertThat(deliveryItem.get("detail").get("errorCode").stringValue()).isEqualTo("meta_131026");

        JsonNode followUpItem = items.get(3);
        assertThat(followUpItem.get("detail").get("stageEntryId").stringValue())
                .isEqualTo(lead.entry().toString());
        assertThat(followUpItem.get("detail").get("attempt").intValue()).isEqualTo(2);
        assertThat(followUpItem.get("detail").get("reason").stringValue()).isEqualTo("message_missing");

        JsonNode stoppedItem = items.get(4);
        assertThat(stoppedItem.get("resolution").stringValue()).isEqualTo("retry_or_skip");
        assertThat(stoppedItem.get("detail").get("stage").stringValue()).isEqualTo("work");
        assertThat(stoppedItem.get("detail").get("stepIndex").intValue()).isEqualTo(1);
        assertThat(stoppedItem.get("detail").get("stepType").stringValue()).isEqualTo("close");
        assertThat(stoppedItem.get("detail").get("reason").stringValue()).isEqualTo("no_conversation");

        JsonNode failedItem = items.get(5);
        assertThat(failedItem.get("resolution").stringValue())
                .as("its step stopped in the lead's current entry")
                .isEqualTo("retry_or_skip");
        JsonNode detail = failedItem.get("detail");
        assertThat(detail.get("type").stringValue()).isEqualTo("test.fake");
        assertThat(detail.get("action").stringValue()).isEqualTo("send_quote");
        assertThat(detail.get("stepIndex").intValue()).isEqualTo(0);
        assertThat(detail.get("stepType").stringValue()).isEqualTo("close");
        assertThat(detail.get("stageEntryId").stringValue())
                .isEqualTo(lead.entry().toString());
        assertThat(detail.get("attempts").intValue()).isEqualTo(6);
        assertThat(detail.get("lastAttemptAt").stringValue()).endsWith("Z");
        assertThat(detail.get("errorClass").stringValue()).isEqualTo("retryable");
        assertThat(detail.get("errorCode").stringValue()).isEqualTo("timeout");
    }

    @Test
    void anItemLeavesTheListOnceHandledAndAStoppedStepWithItsLead() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        // A failed send another action replaced in its step (W33's template send, an edit, a Retry).
        stoppedStep(team, lead, lead.entry(), 0, "action_failed", 50);
        UUID replaced = failedAction(team, lead.id(), lead.entry(), 0, 50);
        replace(team, lead, replaced);
        // A failed action whose step was skipped.
        stoppedStep(team, lead, lead.entry(), 1, "action_failed", 45);
        failedAction(team, lead.id(), lead.entry(), 1, 45);
        admin.sql("update northstar.step_runs set status = 'skipped', reason = 'not_built' where stage_entry_id = :e"
                        + " and step_index = 1")
                .param("e", lead.entry())
                .update();
        // A deleted lead's items.
        Lead deleted = lead(team, team.staff());
        failedAction(team, deleted.id(), null, null, 40);
        admin.sql("update northstar.leads set deleted_at = now() where id = :id")
                .param("id", deleted.id())
                .update();
        // A stopped step of an entry the lead has left; its failed action stays, to acknowledge.
        Lead moved = lead(team, team.staff());
        stoppedStep(team, moved, moved.entry(), 0, "message_missing", 35);
        stoppedStep(team, moved, moved.entry(), 1, "action_failed", 35);
        UUID leftBehind = failedAction(team, moved.id(), moved.entry(), 1, 30);
        moveTo(moved, "work", UUID.randomUUID(), null);
        // A stopped step of the entry Needs Human keeps.
        Lead escalated = lead(team, team.staff());
        UUID kept = stoppedStep(team, escalated, escalated.entry(), 0, "action_cancelled", 20);
        moveTo(escalated, "needs_human", UUID.randomUUID(), escalated.entry());
        // A step stopped by its failed action is that action's item only.
        Lead failing = lead(team, team.staff());
        stoppedStep(team, failing, failing.entry(), 0, "action_failed", 10);
        UUID failure = failedAction(team, failing.id(), failing.entry(), 0, 10);

        JsonNode page = json(list(team.adminUser(), ""), 200);

        assertThat(ids(page)).containsExactly(failure, kept, leftBehind);
        assertThat(resolutions(page)).containsExactly("retry_or_skip", "retry_or_skip", "acknowledge");
        assertThat(page.get("items").get(1).get("lead").get("stageName").stringValue())
                .isEqualTo("Needs Human");
    }

    @Test
    void anActionNoStoppedStepOfTheCurrentEntryWaitsForIsAcknowledged() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID leadless = failedAction(team, null, null, null, 30);
        UUID notAStep = failedAction(team, lead.id(), null, null, 20);
        UUID ofAnEarlierEntry = failedAction(team, lead.id(), UUID.randomUUID(), 0, 10);

        JsonNode page = json(list(team.adminUser(), ""), 200);

        assertThat(ids(page)).containsExactly(ofAnEarlierEntry, notAStep, leadless);
        assertThat(resolutions(page)).containsOnly("acknowledge");
        JsonNode lone = page.get("items").get(2);
        assertThat(lone.get("lead").isNull()).isTrue();
        for (String empty : List.of("action", "stepIndex", "stepType", "stageEntryId")) {
            assertThat(lone.get("detail").get(empty).isNull()).as(empty).isTrue();
        }
    }

    @Test
    void P11_staffSeeTheirOwnLeadsItemsAndAdminsEveryItem() {
        Team team = team();
        Lead own = lead(team, team.staff());
        Lead colleagues = lead(team, team.colleague());
        Lead unassigned = lead(team, null);
        UUID ownFailure = failedAction(team, own.id(), null, null, 60);
        UUID ownEvent = failedEvent(team, own.id(), 55);
        UUID ownDelivery = deliveryFailed(team, own, 50);
        UUID ownFollowUp = unsentFollowUp(team, own, 45);
        UUID ownStop = stoppedStep(team, own, own.entry(), 0, "no_conversation", 40);
        UUID colleagueFailure = failedAction(team, colleagues.id(), null, null, 35);
        UUID colleagueStop = stoppedStep(team, colleagues, colleagues.entry(), 0, "no_conversation", 30);
        UUID unassignedFailure = failedAction(team, unassigned.id(), null, null, 25);
        UUID leadless = failedAction(team, null, null, null, 20);
        UUID leadlessDelivery = deliveryFailed(team, null, 15);
        UUID template = categoryChanged(team, 10);

        assertThat(ids(json(list(team.adminUser(), ""), 200)))
                .as("an admin: every item, lead-less ones and templates too")
                .containsExactly(
                        template,
                        leadlessDelivery,
                        leadless,
                        unassignedFailure,
                        colleagueStop,
                        colleagueFailure,
                        ownStop,
                        ownFollowUp,
                        ownDelivery,
                        ownEvent,
                        ownFailure);
        assertThat(ids(json(list(team.staffUser(), ""), 200)))
                .as("staff: their own leads' items only")
                .containsExactly(ownStop, ownFollowUp, ownDelivery, ownEvent, ownFailure);
        assertThat(ids(json(list(team.colleagueUser(), ""), 200))).containsExactly(colleagueStop, colleagueFailure);
    }

    @Test
    void P9_anotherBusinessSeesAndAcknowledgesNone() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID failure = failedAction(team, lead.id(), null, null, 10);
        UUID template = categoryChanged(team, 5);
        Team other = team();

        assertThat(ids(json(list(other.adminUser(), ""), 200))).isEmpty();
        MvcTestResult refused = acknowledge(other.adminUser(), "failed_action", failure, key());
        assertThat(refused).hasStatus(404);
        assertThat(code(refused)).isEqualTo("not_found");
        assertThat(acknowledge(other.adminUser(), "template_category_changed", template, key()))
                .hasStatus(404);
        assertThat(acknowledgements(team)).isZero();
    }

    @Test
    void theListIsPagedByAnOpaqueCursorWithTiesBrokenByKindAndId() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        List<UUID> newestFirst = new ArrayList<>();
        for (int age = 50; age > 0; age -= 10) newestFirst.addFirst(failedAction(team, lead.id(), null, null, age));
        // Two items of two kinds at one time: the kind breaks the tie, newest first meaning the later code first.
        UUID tiedEvent = failedEvent(team, lead.id(), 60);
        UUID tiedFailure = failedAction(team, lead.id(), null, null, 60);
        admin.sql("update northstar.events set processed_at = (select updated_at from northstar.actions where id = :a)"
                        + " where id = :e")
                .param("a", tiedFailure)
                .param("e", tiedEvent)
                .update();
        newestFirst.add(tiedFailure);
        newestFirst.add(tiedEvent);

        List<UUID> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            JsonNode page = json(list(team.staffUser(), "?limit=2" + (cursor == null ? "" : "&cursor=" + cursor)), 200);
            seen.addAll(ids(page));
            cursor = page.get("nextCursor").isNull()
                    ? null
                    : page.get("nextCursor").stringValue();
            pages++;
        } while (cursor != null);

        assertThat(seen).containsExactlyElementsOf(newestFirst);
        assertThat(pages).isEqualTo(4);
        assertThat(code(list(team.staffUser(), "?cursor=not-a-cursor"))).isEqualTo("invalid_cursor");
        String approvals = ApprovalCursor.encode(
                new com.northstar.workflow.Approvals.Position(java.time.Instant.now(), UUID.randomUUID()));
        assertThat(code(list(team.staffUser(), "?cursor=" + approvals)))
                .as("another list's cursor")
                .isEqualTo("invalid_cursor");
        assertThat(list(team.staffUser(), "?limit=101")).hasStatus(400);
    }

    // Acknowledge

    @Test
    void acknowledgeRecordsWhoAndWhenAndTheItemLeavesTheList() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID event = failedEvent(team, lead.id(), 10);

        JsonNode body = json(acknowledge(team.staffUser(), "event_failed", event, key()), 200);

        UUID acknowledgement = UUID.fromString(body.get("acknowledgementId").stringValue());
        assertThat(body.get("kind").stringValue()).isEqualTo("event_failed");
        assertThat(body.get("id").stringValue()).isEqualTo(event.toString());
        assertThat(body.get("acknowledgedBy").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(body.get("acknowledgedAt").stringValue()).endsWith("Z");
        assertThat(admin.sql("""
                        select kind || '|' || ref_id || '|' || lead_id || '|' || membership_id
                        from northstar.attention_acknowledgements where id = :id""")
                        .param("id", acknowledgement)
                        .query(String.class)
                        .single())
                .isEqualTo("event_failed|" + event + "|" + lead.id() + "|" + team.staff());
        assertThat(admin.sql("""
                        select action || '|' || target_table || '|' || actor_user_id from northstar.audit_log
                        where target_id = :id""")
                        .param("id", acknowledgement)
                        .query(String.class)
                        .list())
                .containsExactly("attention.acknowledged|attention_acknowledgements|" + team.staffUser());
        assertThat(ids(json(list(team.staffUser(), ""), 200))).isEmpty();
        assertThat(ids(json(list(team.adminUser(), ""), 200))).isEmpty();
    }

    @Test
    void eachKindThatIsNotRetriedIsAcknowledged() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID leadless = failedAction(team, null, null, null, 50);
        UUID followUp = unsentFollowUp(team, lead, 40);
        UUID delivery = deliveryFailed(team, lead, 30);
        UUID template = categoryChanged(team, 20);

        assertThat(acknowledge(team.adminUser(), "failed_action", leadless, key()))
                .hasStatus(200);
        assertThat(acknowledge(team.staffUser(), "unsent_follow_up", followUp, key()))
                .hasStatus(200);
        assertThat(acknowledge(team.staffUser(), "delivery_failed", delivery, key()))
                .hasStatus(200);
        assertThat(acknowledge(team.adminUser(), "template_category_changed", template, key()))
                .hasStatus(200);

        assertThat(ids(json(list(team.adminUser(), ""), 200))).isEmpty();
        assertThat(acknowledgements(team)).isEqualTo(4);
    }

    @Test
    void aTemplateIsAcknowledgedPerChangeOfCategory() {
        Team team = team();
        UUID template = categoryChanged(team, 60);
        assertThat(acknowledge(team.adminUser(), "template_category_changed", template, key()))
                .hasStatus(200);
        assertThat(ids(json(list(team.adminUser(), ""), 200))).isEmpty();

        // Meta changes it again: a new change to acknowledge.
        admin.sql("""
                        update northstar.message_templates
                        set previous_category = 'MARKETING', category = 'UTILITY', category_changed_at = now()
                        where id = :id""").param("id", template).update();

        JsonNode page = json(list(team.adminUser(), ""), 200);
        assertThat(ids(page)).containsExactly(template);
        assertThat(page.get("items")
                        .get(0)
                        .get("detail")
                        .get("previousCategory")
                        .stringValue())
                .isEqualTo("MARKETING");
        assertThat(acknowledge(team.adminUser(), "template_category_changed", template, key()))
                .hasStatus(200);
        assertThat(acknowledgements(team)).isEqualTo(2);
    }

    @Test
    void P21_aRepeatAnswersWithTheSameAcknowledgementAndAReusedKeyIs422() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID first = failedEvent(team, lead.id(), 20);
        UUID second = failedEvent(team, lead.id(), 10);
        String key = key();

        JsonNode once = json(acknowledge(team.staffUser(), "event_failed", first, key), 200);
        JsonNode again = json(acknowledge(team.staffUser(), "event_failed", first, key), 200);

        assertThat(again.get("acknowledgementId")).isEqualTo(once.get("acknowledgementId"));
        assertThat(again.get("acknowledgedAt")).isEqualTo(once.get("acknowledgedAt"));
        assertThat(acknowledgements(team)).isOne();
        assertThat(code(acknowledge(team.staffUser(), "event_failed", second, key)))
                .as("the same key for another item")
                .isEqualTo("idempotency_key_reused");
        assertThat(code(acknowledge(team.staffUser(), "delivery_failed", first, key)))
                .as("the same key for another kind")
                .isEqualTo("idempotency_key_reused");
        // Another member's key is their own.
        assertThat(acknowledge(team.adminUser(), "event_failed", second, key)).hasStatus(200);

        assertThat(code(acknowledge(team.staffUser(), "event_failed", second, null)))
                .isEqualTo("idempotency_key_required");
        assertThat(code(acknowledge(team.staffUser(), "event_failed", second, "no spaces")))
                .isEqualTo("idempotency_key_invalid");
        // A refused acknowledgement keeps no key: the same key works once the request can succeed.
        Lead other = lead(team, team.staff());
        stoppedStep(team, other, other.entry(), 0, "action_failed", 5);
        UUID retried = failedAction(team, other.id(), other.entry(), 0, 5);
        String refusedKey = key();
        assertThat(code(acknowledge(team.staffUser(), "failed_action", retried, refusedKey)))
                .isEqualTo("retry_or_skip");
        assertThat(keys(team, refusedKey)).isZero();
    }

    @Test
    void acknowledgeRefusesWithACodeAndChangesNothing() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        stoppedStep(team, lead, lead.entry(), 0, "action_failed", 50);
        UUID toRetry = failedAction(team, lead.id(), lead.entry(), 0, 50);
        UUID stopped = stoppedStep(team, lead, lead.entry(), 1, "no_conversation", 45);
        UUID acknowledged = failedEvent(team, lead.id(), 40);
        assertThat(acknowledge(team.staffUser(), "event_failed", acknowledged, key()))
                .hasStatus(200);
        Lead replacing = lead(team, team.staff());
        stoppedStep(team, replacing, replacing.entry(), 0, "action_failed", 35);
        UUID replaced = failedAction(team, replacing.id(), replacing.entry(), 0, 35);
        replace(team, replacing, replaced);
        Lead moved = lead(team, team.staff());
        UUID leftBehind = stoppedStep(team, moved, moved.entry(), 0, "message_missing", 30);
        moveTo(moved, "work", UUID.randomUUID(), null);
        UUID succeeded = failedAction(team, lead.id(), null, null, 25);
        admin.sql("update northstar.actions set status = 'succeeded', last_error_class = null, last_error_code = null"
                        + " where id = :id")
                .param("id", succeeded)
                .update();
        UUID stoppedByItsAction = admin.sql(
                        "select id from northstar.step_runs where stage_entry_id = :e and" + " step_index = 0")
                .param("e", lead.entry())
                .query(UUID.class)
                .single();
        long before = acknowledgements(team);

        assertThat(code(acknowledge(team.staffUser(), "failed_action", toRetry, key())))
                .isEqualTo("retry_or_skip");
        assertThat(code(acknowledge(team.staffUser(), "stopped_step", stopped, key())))
                .isEqualTo("retry_or_skip");
        assertThat(code(acknowledge(team.staffUser(), "event_failed", acknowledged, key())))
                .isEqualTo("already_acknowledged");
        assertThat(code(acknowledge(team.staffUser(), "failed_action", replaced, key())))
                .isEqualTo("already_handled");
        assertThat(code(acknowledge(team.staffUser(), "stopped_step", leftBehind, key())))
                .isEqualTo("already_handled");
        for (Object[] missing : new Object[][] {
            {"failed_action", succeeded},
            {"failed_action", UUID.randomUUID()},
            {"stopped_step", stoppedByItsAction},
            {"event_failed", toRetry},
            {"failed_actions", toRetry},
            {"FAILED_ACTION", toRetry}
        }) {
            MvcTestResult result = acknowledge(team.staffUser(), (String) missing[0], (UUID) missing[1], key());
            assertThat(result).as(missing[0] + " " + missing[1]).hasStatus(404);
            assertThat(code(result)).isEqualTo("not_found");
        }
        assertThat(acknowledgements(team)).isEqualTo(before);
    }

    @Test
    void P11_staffAcknowledgeOnlyTheirOwnLeadsItemsAndTheRestIsTheSame404() {
        Team team = team();
        Lead own = lead(team, team.staff());
        Lead colleagues = lead(team, team.colleague());
        Lead unassigned = lead(team, null);
        UUID ownEvent = failedEvent(team, own.id(), 50);
        UUID colleagueEvent = failedEvent(team, colleagues.id(), 40);
        UUID unassignedEvent = failedEvent(team, unassigned.id(), 30);
        UUID leadless = failedAction(team, null, null, null, 20);
        UUID template = categoryChanged(team, 10);
        String missing = body(acknowledge(team.staffUser(), "event_failed", UUID.randomUUID(), key()));

        for (Object[] refused : new Object[][] {
            {"event_failed", colleagueEvent},
            {"event_failed", unassignedEvent},
            {"failed_action", leadless},
            {"template_category_changed", template}
        }) {
            MvcTestResult result = acknowledge(team.staffUser(), (String) refused[0], (UUID) refused[1], key());
            assertThat(result).as(refused[0] + " " + refused[1]).hasStatus(404);
            assertThat(body(result).replace(refused[1].toString(), "?"))
                    .as("the same body as a missing item's")
                    .isEqualTo(missing.replaceAll("[0-9a-f]{8}-[0-9a-f-]{27}", "?"));
        }
        assertThat(acknowledge(team.staffUser(), "event_failed", ownEvent, key()))
                .hasStatus(200);
        assertThat(acknowledge(team.adminUser(), "event_failed", colleagueEvent, key()))
                .hasStatus(200);
        assertThat(acknowledgements(team)).isEqualTo(2);
    }

    @Test
    void twoMembersAcknowledgingOneItemAtOnceStoreOneAcknowledgement() throws Exception {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID event = failedEvent(team, lead.id(), 10);

        List<MvcTestResult> results = together(List.of(
                () -> acknowledge(team.staffUser(), "event_failed", event, key()),
                () -> acknowledge(team.adminUser(), "event_failed", event, key())));

        assertThat(results.stream()
                        .map(result -> result.getMvcResult().getResponse().getStatus()))
                .containsExactlyInAnyOrder(200, 409);
        assertThat(results.stream()
                        .filter(result -> result.getMvcResult().getResponse().getStatus() == 409)
                        .map(AttentionApiTests::code))
                .containsExactly("already_acknowledged");
        assertThat(acknowledgements(team)).isOne();
    }

    @Test
    void P10_withoutATenantContextNothingIsListedOrAcknowledged() {
        assertThatThrownBy(() -> attention.items(null, 10)).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(
                        () -> attention.acknowledge(Attention.Kind.EVENT_FAILED, UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> attention.acknowledgement(UUID.randomUUID()))
                .isInstanceOf(MissingTenantContextException.class);
    }

    // Seeding, as the engine and the webhooks leave their rows

    /** A lead in Work with its stage entry, its conversation, and an outbound message in it. */
    private record Lead(UUID id, UUID contact, UUID conversation, UUID entry, UUID message) {}

    private Lead lead(Team team, UUID assignee) {
        UUID contact = data.contact(team.tenant());
        UUID conversation = data.conversation(team.tenant(), contact, assignee);
        UUID entry = UUID.randomUUID();
        UUID id = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, origin, stage_entry_id,
                           assigned_membership_id)
                        select :t, :contact, :conversation, current_version_id, 'work', 'direct', :entry, :assignee
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", team.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("entry", entry)
                .param("assignee", assignee)
                .query(UUID.class)
                .single();
        UUID message = admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, lead_id, direction, sender_type, type, body, status)
                        values (:t, :c, :lead, 'out', 'system', 'text', 'Test text', 'failed') returning id""")
                .param("t", team.tenant())
                .param("c", conversation)
                .param("lead", id)
                .query(UUID.class)
                .single();
        return new Lead(id, contact, conversation, entry, message);
    }

    /** Moves the lead to a stage with a new entry, keeping previousEntry (Needs Human's) or none. */
    private void moveTo(Lead lead, String stage, UUID entry, UUID previousEntry) {
        admin.sql("""
                        update northstar.leads
                        set stage = :stage, stage_entry_id = :entry, previous_stage_entry_id = :previous,
                            previous_stage = case when cast(:stage as text) = 'needs_human' then stage end
                        where id = :id""")
                .param("stage", stage)
                .param("entry", entry)
                .param("previous", previousEntry)
                .param("id", lead.id())
                .update();
    }

    /**
     * An action that failed for good this many minutes ago: a step's (with its entry and index) or, with no entry,
     * one no step created; lead null for a lead-less one.
     */
    private UUID failedAction(Team team, UUID lead, UUID entry, Integer index, int minutesAgo) {
        UUID id = UUID.randomUUID();
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, lead_id, type, status, idempotency_key, mode, attempts, last_attempt_at,
                           last_error_class, last_error_code, stage_entry_id, step_index, step_action, created_at,
                           updated_at)
                        values (:id, :t, :lead, 'test.fake', 'failed', :key, 'automatic', 6,
                                now() - make_interval(mins => :age), 'retryable', 'timeout', :entry, :index,
                                :name, now() - make_interval(mins => :age + 90), now() - make_interval(mins => :age))""")
                .param("id", id)
                .param("t", team.tenant())
                .param("lead", lead)
                .param("key", "test:" + id)
                .param("entry", entry)
                .param("index", index)
                .param("name", index == null ? null : "send_quote")
                .param("age", minutesAgo)
                .update();
        return id;
    }

    /**
     * An action that replaces the failed one in its step, as W33, an edit and a Retry do; succeeded already, so no
     * sweep picks it up.
     */
    private void replace(Team team, Lead lead, UUID failed) {
        admin.sql("""
                        insert into northstar.actions
                          (tenant_id, lead_id, type, status, idempotency_key, mode, stage_entry_id, step_index,
                           step_action, replaces_action_id)
                        select tenant_id, lead_id, type, 'succeeded', idempotency_key || ':template', mode,
                               stage_entry_id, step_index, step_action, id
                        from northstar.actions where id = :id""").param("id", failed).update();
    }

    /** A step run of the lead's entry, stopped (or skipped) with this reason this many minutes ago. */
    private UUID stoppedStep(Team team, Lead lead, UUID entry, int index, String reason, int minutesAgo) {
        return admin.sql("""
                        insert into northstar.step_runs
                          (tenant_id, lead_id, stage_entry_id, stage, step_index, step_type, status, reason,
                           created_at, updated_at)
                        values (:t, :lead, :entry, 'work', :index, 'close', 'stopped', :reason,
                                now() - make_interval(mins => :age + 1), now() - make_interval(mins => :age))
                        returning id""")
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("entry", entry)
                .param("index", index)
                .param("reason", reason)
                .param("age", minutesAgo)
                .query(UUID.class)
                .single();
    }

    /** A follow-up's second attempt, done this many minutes ago with nothing sent (message_missing). */
    private UUID unsentFollowUp(Team team, Lead lead, int minutesAgo) {
        return admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, started_at, due_at, fire_at,
                           job_id, status, reason, fired_at, updated_at)
                        values (:t, :lead, :entry, 'follow_up', :key, 2, now() - interval '2 days',
                                now() - make_interval(mins => :age), now() - make_interval(mins => :age),
                                gen_random_uuid(), 'done', 'message_missing', now() - make_interval(mins => :age),
                                now() - make_interval(mins => :age))
                        returning id""")
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("entry", lead.entry())
                .param("key", "follow_up:" + lead.entry() + ":entry:" + UUID.randomUUID())
                .param("age", minutesAgo)
                .query(UUID.class)
                .single();
    }

    /**
     * A failed message.status of the lead's message, received (and processed) this many minutes ago; with no lead, of
     * a message in a conversation with none.
     */
    private UUID deliveryFailed(Team team, Lead lead, int minutesAgo) {
        UUID conversation = lead == null
                ? data.conversation(team.tenant(), data.contact(team.tenant()), null)
                : lead.conversation();
        UUID message = lead == null ? data.message(team.tenant(), conversation) : lead.message();
        return admin.sql("""
                        insert into northstar.events
                          (tenant_id, lead_id, type, dedupe_key, payload, received_at, processed_at, outcome)
                        values (:t, :lead, 'message.status', :key,
                                jsonb_build_object('message_id', cast(:message as text),
                                                   'conversation_id', cast(:conversation as text),
                                                   'status', 'failed', 'error_code', 'meta_131026'),
                                now() - make_interval(mins => :age), now() - make_interval(mins => :age), 'unchanged')
                        returning id""")
                .param("t", team.tenant())
                .param("lead", lead == null ? null : lead.id())
                .param("key", "message.status:wamid." + UUID.randomUUID() + ":failed")
                .param("message", message)
                .param("conversation", conversation)
                .param("age", minutesAgo)
                .query(UUID.class)
                .single();
    }

    /** An engine event of the lead that failed for good this many minutes ago, after 6 attempts. */
    private UUID failedEvent(Team team, UUID lead, int minutesAgo) {
        return admin.sql("""
                        insert into northstar.events
                          (tenant_id, lead_id, type, dedupe_key, received_at, processed_at, outcome, attempts,
                           error_code)
                        values (:t, :lead, 'lead.created', :key, now() - make_interval(mins => :age + 90),
                                now() - make_interval(mins => :age), 'failed', 6, 'processing_failed')
                        returning id""")
                .param("t", team.tenant())
                .param("lead", lead)
                .param("key", "lead.created:" + UUID.randomUUID())
                .param("age", minutesAgo)
                .query(UUID.class)
                .single();
    }

    /** A template Meta moved from UTILITY to MARKETING this many minutes ago. */
    private UUID categoryChanged(Team team, int minutesAgo) {
        UUID template = data.messageTemplate(team.tenant());
        admin.sql("""
                        update northstar.message_templates
                        set category = 'MARKETING', previous_category = 'UTILITY',
                            category_changed_at = now() - make_interval(mins => :age)
                        where id = :id""").param("id", template).param("age", minutesAgo).update();
        return template;
    }

    // Requests

    private MvcTestResult list(UUID user, String query) {
        return mvc.get()
                .uri("/api/v1/attention" + query)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .exchange();
    }

    private MvcTestResult acknowledge(UUID user, String kind, UUID id, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/attention/" + kind + "/" + id + "/acknowledge")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID);
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    /** Runs the requests at once, each on its own thread, released together; each waits at most a minute. */
    private List<MvcTestResult> together(List<Callable<MvcTestResult>> requests) throws Exception {
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<MvcTestResult>> futures = new ArrayList<>();
        for (Callable<MvcTestResult> request : requests) {
            futures.add(threads.submit(() -> {
                ready.countDown();
                if (!go.await(1, TimeUnit.MINUTES)) throw new IllegalStateException("Never released");
                return request.call();
            }));
        }
        assertThat(ready.await(1, TimeUnit.MINUTES)).isTrue();
        go.countDown();
        List<MvcTestResult> results = new ArrayList<>();
        for (Future<MvcTestResult> future : futures) results.add(future.get(1, TimeUnit.MINUTES));
        return results;
    }

    // Reading

    private long acknowledgements(Team team) {
        return admin.sql("select count(*) from northstar.attention_acknowledgements where tenant_id = :t")
                .param("t", team.tenant())
                .query(Long.class)
                .single();
    }

    private long keys(Team team, String key) {
        return admin.sql("select count(*) from northstar.request_keys where tenant_id = :t and idempotency_key = :k")
                .param("t", team.tenant())
                .param("k", key)
                .query(Long.class)
                .single();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        for (JsonNode item : page.get("items"))
            ids.add(UUID.fromString(item.get("id").stringValue()));
        return ids;
    }

    private static List<String> kinds(JsonNode page) {
        List<String> kinds = new ArrayList<>();
        for (JsonNode item : page.get("items")) kinds.add(item.get("kind").stringValue());
        return kinds;
    }

    private static List<String> resolutions(JsonNode page) {
        List<String> resolutions = new ArrayList<>();
        for (JsonNode item : page.get("items"))
            resolutions.add(item.get("resolution").stringValue());
        return resolutions;
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).as(body(result)).hasStatus(status);
        return JSON.readTree(body(result));
    }

    private static String body(MvcTestResult result) {
        try {
            return result.getMvcResult().getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String code(MvcTestResult result) {
        return JSON.readTree(body(result)).get("code").stringValue();
    }
}
