package com.northstar.crm.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The approvals API (step 3.7b, workflow-spec.md section 9) through the real login path, against Postgres with RLS on:
 * the list of waiting actions for each role, oldest first, paged, with a send's draft; approve and reject with an
 * Idempotency-Key (P21); who decides which action (P9, P11); every refusal with its code, in order; and two members
 * deciding one action at once.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ApprovalApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "approval-api-test";

    // Work's quote, as the engine creates a step's action; Needs Human for a rejection, Lost to close a lead.
    private static final String CONFIG = """
            {"schema_version": 2, "template": "shoot_production",
             "stages": [
               {"key": "new", "name": "New", "exits": [{"to": "work", "on": "message.received"}]},
               {"key": "work", "name": "Work"},
               {"key": "lost"},
               {"key": "needs_human"}
             ]}""";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;
    private final ExecutorService threads = Executors.newCachedThreadPool();

    ApprovalApiTests(@Autowired MockMvcTester mvc, @Autowired TestTokens tokens, @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    /** A business on {@link #CONFIG}, with an admin, a second admin and two staff members. */
    private record Team(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID secondAdminUser,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague) {}

    private Team team() {
        TestData.Member owner = data.member("admin");
        data.workflow(owner.tenantId(), CONFIG);
        UUID secondAdminUser = data.user();
        data.membership(owner.tenantId(), secondAdminUser, "admin", "active");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        return new Team(
                owner.tenantId(),
                owner.userId(),
                owner.membershipId(),
                secondAdminUser,
                staffUser,
                staff,
                colleagueUser,
                colleague);
    }

    // The list

    @Test
    void eachMemberListsWhatTheyMayDecideOldestFirstWithEveryField() {
        Team team = team();
        Lead own = lead(team, team.staff());
        Lead colleagues = lead(team, team.colleague());
        Lead unassigned = lead(team, null);
        UUID ownStaff = waiting(team, own, "staff", 50);
        UUID ownAdmin = waiting(team, own, "admin", 40);
        UUID colleagueStaff = waiting(team, colleagues, "staff", 30);
        UUID unassignedStaff = waiting(team, unassigned, "staff", 20);
        UUID leadless = leadless(team, 10);
        UUID decided = waiting(team, own, "staff", 5);
        as(team.adminUser(), decided, "approve", key());
        // ownStaff's reminders (step 3.7d): the first reminded its approver, the second still to come.
        admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, type, timer_key, attempt, action_id, started_at, due_at, fire_at, job_id,
                           status, fired_at)
                        select tenant_id, lead_id, 'approval_reminder', 'approval:' || id || ':' || a.attempt,
                               a.attempt, id, created_at, created_at + a.delay, created_at + a.delay,
                               gen_random_uuid(), a.status, case when a.status = 'done' then created_at + a.delay end
                        from northstar.actions,
                             (values (1, interval '30 minutes', 'done'), (2, interval '2 hours', 'scheduled'))
                               as a (attempt, delay, status)
                        where id = :id""").param("id", ownStaff).update();

        assertThat(ids(json(list(team.adminUser(), ""), 200)))
                .as("an admin: every waiting one, a lead-less one too, oldest first")
                .containsExactly(ownStaff, ownAdmin, colleagueStaff, unassignedStaff, leadless);
        assertThat(ids(json(list(team.staffUser(), ""), 200)))
                .as("staff: their own leads' staff actions only (P11)")
                .containsExactly(ownStaff);
        assertThat(ids(json(list(team.colleagueUser(), ""), 200))).containsExactly(colleagueStaff);
        TestData.Member other = data.member("admin");
        assertThat(ids(json(list(other.userId(), ""), 200)))
                .as("another business's admin: none (P9)")
                .isEmpty();

        JsonNode item = json(list(team.staffUser(), ""), 200).get("items").get(0);
        assertThat(item.get("leadId").stringValue()).isEqualTo(own.id().toString());
        assertThat(item.get("stage").stringValue()).isEqualTo("work");
        assertThat(item.get("stageName").stringValue()).isEqualTo("Work");
        assertThat(item.get("action").stringValue()).isEqualTo("send_quote");
        assertThat(item.get("type").stringValue()).isEqualTo("test.fake");
        assertThat(item.get("approval").stringValue()).isEqualTo("staff");
        assertThat(item.get("mode").stringValue()).isEqualTo("approval");
        assertThat(item.get("createdAt").stringValue()).endsWith("Z");
        assertThat(item.get("draft").isNull())
                .as("a type that sends nothing to show")
                .isTrue();
        JsonNode reminders = item.get("reminders");
        assertThat(reminders.size()).isEqualTo(2);
        assertThat(reminders.get(0).get("attempt").intValue()).isEqualTo(1);
        assertThat(reminders.get(0).get("to").stringValue()).isEqualTo("assignee");
        assertThat(reminders.get(0).get("membershipId").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(reminders.get(0).get("fireAt").stringValue()).endsWith("Z");
        assertThat(reminders.get(0).get("status").stringValue()).isEqualTo("done");
        assertThat(reminders.get(0).get("firedAt").stringValue()).endsWith("Z");
        assertThat(reminders.get(1).get("attempt").intValue()).isEqualTo(2);
        assertThat(reminders.get(1).get("to").stringValue()).isEqualTo("admins");
        assertThat(reminders.get(1).get("membershipId").isNull()).isTrue();
        assertThat(reminders.get(1).get("status").stringValue()).isEqualTo("scheduled");
        assertThat(reminders.get(1).get("firedAt").isNull()).isTrue();
        JsonNode lone = json(list(team.adminUser(), ""), 200).get("items").get(4);
        for (String empty : List.of("leadId", "stage", "stageName", "action", "draft")) {
            assertThat(lone.get(empty).isNull()).as(empty).isTrue();
        }
        assertThat(lone.get("reminders").isArray() && lone.get("reminders").isEmpty())
                .as("a lead-less action has no reminders")
                .isTrue();
    }

    @Test
    void theListIsPagedByAnOpaqueCursor() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        List<UUID> waiting = new ArrayList<>();
        for (int age = 50; age > 0; age -= 10) waiting.add(waiting(team, lead, "staff", age));

        JsonNode first = json(list(team.staffUser(), "?limit=2"), 200);
        JsonNode second = json(
                list(
                        team.staffUser(),
                        "?limit=2&cursor=" + first.get("nextCursor").stringValue()),
                200);
        JsonNode last = json(
                list(
                        team.staffUser(),
                        "?limit=2&cursor=" + second.get("nextCursor").stringValue()),
                200);

        assertThat(ids(first)).containsExactly(waiting.get(0), waiting.get(1));
        assertThat(ids(second)).containsExactly(waiting.get(2), waiting.get(3));
        assertThat(ids(last)).containsExactly(waiting.get(4));
        assertThat(last.get("nextCursor").isNull()).isTrue();
        assertThat(code(list(team.staffUser(), "?cursor=not-a-cursor"))).isEqualTo("invalid_cursor");
        assertThat(list(team.staffUser(), "?limit=0")).hasStatus(400);
        assertThat(list(team.staffUser(), "?limit=101")).hasStatus(400);
    }

    @Test
    void aSendsDraftIsShownUnderTheMembersOwnAccess() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID text = send(team, lead, "text", "Your quote is ready", null, 20);
        UUID template = send(team, lead, "template", "Hello Asha", data.messageTemplate(team.tenant()), 10);

        JsonNode items = json(list(team.staffUser(), ""), 200).get("items");

        assertThat(ids(json(list(team.staffUser(), ""), 200))).containsExactly(text, template);
        JsonNode textDraft = items.get(0).get("draft");
        assertThat(textDraft.get("kind").stringValue()).isEqualTo("text");
        assertThat(textDraft.get("text").stringValue()).isEqualTo("Your quote is ready");
        assertThat(textDraft.get("template").isNull()).isTrue();
        JsonNode templateDraft = items.get(1).get("draft");
        assertThat(templateDraft.get("kind").stringValue()).isEqualTo("template");
        assertThat(templateDraft.get("text").stringValue()).isEqualTo("Hello Asha");
        assertThat(templateDraft.get("template").get("name").stringValue()).startsWith("fixture_");
        assertThat(templateDraft.get("template").get("language").stringValue()).isEqualTo("en");
    }

    // Deciding

    @Test
    void approvingAnswersWithTheActionAsDecidedAndALaterRequestIsRefused() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID action = waiting(team, lead, "staff", 10);

        JsonNode approved = json(as(team.staffUser(), action, "approve", key()), 200);

        assertThat(approved.get("action").get("id").stringValue()).isEqualTo(action.toString());
        assertThat(approved.get("action").get("status").stringValue()).isEqualTo("pending");
        assertThat(approved.get("action").get("reviewDecision").stringValue()).isEqualTo("approved");
        assertThat(approved.get("action").get("approverMembershipId").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(approved.get("action").get("decidedAt").stringValue()).endsWith("Z");
        assertThat(approved.get("lead").get("stage").stringValue()).isEqualTo("work");
        assertThat(code(as(team.adminUser(), action, "approve", key()))).isEqualTo("already_decided");
        assertThat(code(reject(team.adminUser(), action, "other", key()))).isEqualTo("already_decided");
    }

    @Test
    void rejectingMovesTheLeadToNeedsHumanWithItsReason() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID action = waiting(team, lead, "staff", 10);

        JsonNode rejected = json(reject(team.staffUser(), action, "price_too_high", key()), 200);

        assertThat(rejected.get("action").get("status").stringValue()).isEqualTo("cancelled");
        assertThat(rejected.get("action").get("cancelReason").stringValue()).isEqualTo("review_rejected");
        assertThat(rejected.get("action").get("reviewDecision").stringValue()).isEqualTo("rejected");
        assertThat(rejected.get("lead").get("stage").stringValue()).isEqualTo("needs_human");
        assertThat(rejected.get("lead").get("previousStage").stringValue()).isEqualTo("work");
        assertThat(rejected.get("lead").get("version").intValue()).isOne();
    }

    @Test
    void editingAnswersWithTheDraftAsDecidedAndItsReplacement() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        windowOpen(lead);
        UUID draft = send(team, lead, "text", "Your quote is ready", null, 10);

        JsonNode edited = json(edit(team.staffUser(), draft, "{\"text\": \"Test edited text\"}", key()), 200);

        assertThat(edited.get("action").get("id").stringValue()).isEqualTo(draft.toString());
        assertThat(edited.get("action").get("status").stringValue()).isEqualTo("cancelled");
        assertThat(edited.get("action").get("cancelReason").stringValue()).isEqualTo("review_edited");
        assertThat(edited.get("action").get("reviewDecision").stringValue()).isEqualTo("edited");
        assertThat(edited.get("action").get("approverMembershipId").stringValue())
                .isEqualTo(team.staff().toString());
        JsonNode replacement = edited.get("replacement");
        assertThat(replacement.get("type").stringValue()).isEqualTo("whatsapp.send");
        assertThat(replacement.get("status").stringValue()).isEqualTo("pending");
        assertThat(replacement.get("approval").isNull()).isTrue();
        assertThat(replacement.get("mode").stringValue()).isEqualTo("approval");
        assertThat(replacement.get("leadId").stringValue()).isEqualTo(lead.id().toString());
        assertThat(edited.get("lead").get("stage").stringValue()).isEqualTo("work");
        assertThat(code(as(team.staffUser(), draft, "approve", key()))).isEqualTo("already_decided");
        assertThat(code(edit(team.adminUser(), draft, "{\"text\": \"Again\"}", key())))
                .isEqualTo("already_decided");
    }

    @Test
    void anEditSaysOneThingAndAnotherBusinesssDraftIsNotFound() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        windowOpen(lead);
        UUID draft = send(team, lead, "text", "Your quote is ready", null, 10);

        assertThat(code(edit(team.staffUser(), draft, "{}", key()))).isEqualTo("edit_invalid");
        assertThat(code(edit(team.staffUser(), draft, "{\"text\": \"Hi\", \"values\": []}", key())))
                .isEqualTo("edit_invalid");
        assertThat(code(edit(team.staffUser(), draft, "{\"text\": \"  \"}", key())))
                .isEqualTo("edit_invalid");
        assertThat(code(edit(team.staffUser(), draft, "{\"text\": \"Hi\"}", null)))
                .isEqualTo("idempotency_key_required");
        assertThat(code(edit(team.staffUser(), draft, "{\"values\": [\"Hi\"]}", key())))
                .isEqualTo("edit_shape_invalid");
        Team other = team();
        assertThat(code(edit(other.adminUser(), draft, "{\"text\": \"Hi\"}", key())))
                .as("P9")
                .isEqualTo("not_found");
        assertThat(status(draft)).isEqualTo("needs_review");
        assertThat(auditCount(draft)).isZero();
    }

    @Test
    void P21_doubleEditWithOneKeyEditsOnce() throws Exception {
        Team team = team();
        Lead lead = lead(team, team.staff());
        windowOpen(lead);
        UUID draft = send(team, lead, "text", "Your quote is ready", null, 10);
        String key = key();
        String body = "{\"text\": \"Test edited text\"}";

        List<MvcTestResult> results = together(2, () -> edit(team.staffUser(), draft, body, key));

        List<String> replacements = new ArrayList<>();
        for (MvcTestResult result : results) {
            assertThat(result).hasStatus(200);
            replacements.add(json(result).get("replacement").get("id").stringValue());
        }
        assertThat(replacements)
                .as("the repeat answers with the same replacement")
                .containsOnly(replacements.getFirst());
        assertThat(admin.sql("select count(*) from northstar.actions where replaces_action_id = :id")
                        .param("id", draft)
                        .query(Long.class)
                        .single())
                .isOne();
        assertThat(auditCount(draft)).isOne();
        assertThat(keyCount(team, key)).isOne();
        assertThat(code(edit(team.staffUser(), draft, "{\"text\": \"Other text\"}", key)))
                .as("the same key with another edit")
                .isEqualTo("idempotency_key_reused");
    }

    @Test
    void P21_doubleApproveWithOneKeyDecidesOnce() throws Exception {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID action = waiting(team, lead, "staff", 10);
        String key = key();

        List<MvcTestResult> results = together(2, () -> as(team.staffUser(), action, "approve", key));

        for (MvcTestResult result : results) {
            assertThat(result).hasStatus(200);
            assertThat(json(result).get("action").get("status").stringValue()).isEqualTo("pending");
        }
        assertThat(json(as(team.staffUser(), action, "approve", key), 200)
                        .get("action")
                        .get("reviewDecision")
                        .stringValue())
                .as("a repeat answers with the action as it is now")
                .isEqualTo("approved");
        assertThat(auditCount(action)).isOne();
        assertThat(keyCount(team, key)).isOne();
        UUID another = waiting(team, lead, "staff", 5);
        assertThat(code(as(team.staffUser(), another, "approve", key)))
                .as("the same key for another action")
                .isEqualTo("idempotency_key_reused");
        assertThat(reject(team.staffUser(), another, "other", key))
                .as("a key belongs to one operation: rejecting with it is a new request")
                .hasStatus(200);
    }

    @Test
    void P21_aReusedRejectKeyAndAMissingKeyAreRefusedAndARefusedDecisionKeepsNoKey() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID action = waiting(team, lead, "admin", 10);
        String key = key();

        assertThat(code(reject(team.staffUser(), action, "other", key))).isEqualTo("admin_only");
        assertThat(keyCount(team, key)).as("a refused decision keeps no key").isZero();
        assertThat(reject(team.adminUser(), action, "other", key)).hasStatus(200);
        assertThat(code(reject(team.adminUser(), action, "price_too_high", key)))
                .isEqualTo("idempotency_key_reused");
        assertThat(code(as(team.adminUser(), action, "approve", null))).isEqualTo("idempotency_key_required");
    }

    @Test
    void P11_staffDecideOnlyTheirOwnLeadsStaffActionsAndTheRestIsNotFound() {
        Team team = team();
        Lead own = lead(team, team.staff());
        UUID ownAdmin = waiting(team, own, "admin", 40);
        UUID colleagues = waiting(team, lead(team, team.colleague()), "staff", 30);
        UUID unassigned = waiting(team, lead(team, null), "staff", 20);
        UUID leadless = leadless(team, 10);
        String missing = notFoundBody(team.staffUser(), UUID.randomUUID());

        assertThat(code(as(team.staffUser(), ownAdmin, "approve", key())))
                .as("an admin action of their own lead")
                .isEqualTo("admin_only");
        for (UUID hidden : List.of(colleagues, unassigned, leadless)) {
            assertThat(notFoundBody(team.staffUser(), hidden))
                    .as("the same as a missing one")
                    .isEqualTo(missing);
            assertThat(reject(team.staffUser(), hidden, "other", key())).hasStatus(404);
        }
        for (UUID any : List.of(ownAdmin, colleagues, unassigned, leadless)) {
            assertThat(as(team.adminUser(), any, "approve", key()))
                    .as("an admin decides any")
                    .hasStatus(200);
        }
    }

    @Test
    void P9_anotherBusinesssActionIsNotFoundAndUnchanged() {
        Team team = team();
        UUID action = waiting(team, lead(team, team.staff()), "staff", 10);
        TestData.Member other = data.member("admin");

        assertThat(as(other.userId(), action, "approve", key())).hasStatus(404);
        assertThat(reject(other.userId(), action, "other", key())).hasStatus(404);

        assertThat(status(action)).isEqualTo("needs_review");
    }

    @Test
    void theChecksComeInOrder() {
        Team team = team();
        Lead lead = lead(team, team.staff());
        UUID action = waiting(team, lead, "admin", 10);

        assertThat(code(reject(team.staffUser(), UUID.randomUUID(), "not_a_reason", null)))
                .as("the reason first, before the key and the action")
                .isEqualTo("reason_invalid");
        assertThat(code(reject(team.staffUser(), UUID.randomUUID(), "other", null)))
                .as("then the key")
                .isEqualTo("idempotency_key_required");
        assertThat(as(team.staffUser(), UUID.randomUUID(), "approve", key()))
                .as("then the action")
                .hasStatus(404);
        admin.sql(
                        "update northstar.actions set status = 'cancelled', cancel_reason = 'contact_opted_out' where id = :id")
                .param("id", action)
                .update();
        assertThat(code(as(team.staffUser(), action, "approve", key())))
                .as("who may decide before whether it still waits")
                .isEqualTo("admin_only");
        assertThat(code(as(team.adminUser(), action, "approve", key()))).isEqualTo("already_decided");

        UUID closed = waiting(team, lead(team, team.staff()), "staff", 5);
        data.closeLead(leadOf(closed), "lost");
        assertThat(code(as(team.staffUser(), closed, "approve", key()))).isEqualTo("lead_closed");
        UUID stale = waiting(team, lead, "staff", 4);
        admin.sql("update northstar.leads set stage_entry_id = gen_random_uuid() where id = :id")
                .param("id", lead.id())
                .update();
        assertThat(code(as(team.staffUser(), stale, "approve", key()))).isEqualTo("action_stale");
    }

    @Test
    void ofTwoMembersDecidingAtOnceOneWinsAndTheOtherIsTold() throws Exception {
        Team team = team();
        for (int round = 0; round < 5; round++) {
            Lead lead = lead(team, team.staff());
            UUID twice = waiting(team, lead, "staff", 10);
            List<MvcTestResult> approvals = together(2, () -> as(team.adminUser(), twice, "approve", key()));
            assertThat(statuses(approvals)).as("round %d", round).containsExactlyInAnyOrder(200, 409);

            UUID contested = waiting(team, lead, "staff", 5);
            CountDownLatch go = new CountDownLatch(1);
            Future<MvcTestResult> approve = threads.submit(() -> {
                go.await();
                return as(team.secondAdminUser(), contested, "approve", key());
            });
            Future<MvcTestResult> reject = threads.submit(() -> {
                go.await();
                return reject(team.staffUser(), contested, "other", key());
            });
            go.countDown();
            List<MvcTestResult> both = List.of(approve.get(60, TimeUnit.SECONDS), reject.get(60, TimeUnit.SECONDS));
            assertThat(statuses(both)).as("round %d", round).containsExactlyInAnyOrder(200, 409);
            assertThat(auditCount(contested)).isOne();
        }
    }

    // Helpers

    private record Lead(UUID id, UUID contact, UUID conversation, UUID entry) {}

    /** A lead in Work assigned to the membership (null: unassigned), with its own conversation and stage entry. */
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
        return new Lead(id, contact, conversation, entry);
    }

    /** A step's action of the lead's entry waiting for this approver, created this many minutes ago. */
    private UUID waiting(Team team, Lead lead, String approval, int minutesAgo) {
        UUID id = UUID.randomUUID();
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, lead_id, type, status, idempotency_key, mode, approval, stage_entry_id,
                           step_index, step_action, created_at)
                        values (:id, :t, :lead, 'test.fake', 'needs_review', :key, 'approval', :approval, :entry, 0,
                                'send_quote', now() - make_interval(mins => :age))""")
                .param("id", id)
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("key", "test:" + id)
                .param("approval", approval)
                .param("entry", lead.entry())
                .param("age", minutesAgo)
                .update();
        return id;
    }

    /** A lead-less action waiting for an admin, created this many minutes ago. */
    private UUID leadless(Team team, int minutesAgo) {
        UUID id = UUID.randomUUID();
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, type, status, idempotency_key, mode, approval, created_at)
                        values (:id, :t, 'test.fake', 'needs_review', :key, 'approval', 'admin',
                                now() - make_interval(mins => :age))""")
                .param("id", id)
                .param("t", team.tenant())
                .param("key", "test:" + id)
                .param("age", minutesAgo)
                .update();
        return id;
    }

    /** A WhatsApp send of the lead waiting for staff, its message queued with this type, text and template. */
    private UUID send(Team team, Lead lead, String type, String body, UUID template, int minutesAgo) {
        UUID message = admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, lead_id, direction, sender_type, type, body, template_id, status)
                        values (:t, :c, :lead, 'out', 'system', :type, :body, :template, 'queued') returning id""")
                .param("t", team.tenant())
                .param("c", lead.conversation())
                .param("lead", lead.id())
                .param("type", type)
                .param("body", body)
                .param("template", template)
                .query(UUID.class)
                .single();
        UUID id = UUID.randomUUID();
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, lead_id, type, status, idempotency_key, mode, approval, payload,
                           recipient_contact_id, stage_entry_id, step_index, step_action, created_at)
                        values (:id, :t, :lead, 'whatsapp.send', 'needs_review', :key, 'approval', 'staff',
                                jsonb_build_object('messageId', cast(:message as text)), :contact, :entry, 0,
                                :name, now() - make_interval(mins => :age))""")
                .param("id", id)
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("key", "test:" + id)
                .param("message", message)
                .param("contact", lead.contact())
                .param("entry", lead.entry())
                .param("name", "send_quote")
                .param("age", minutesAgo)
                .update();
        return id;
    }

    private MvcTestResult list(UUID user, String query) {
        return mvc.get()
                .uri("/api/v1/approvals" + query)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .exchange();
    }

    /** POST /approvals/{action}/{decision} with no body, as approve is sent. */
    private MvcTestResult as(UUID user, UUID action, String decision, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/approvals/" + action + "/" + decision)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID);
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    private MvcTestResult reject(UUID user, UUID action, String reason, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/approvals/" + action + "/reject")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\": \"" + reason + "\"}");
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    private MvcTestResult edit(UUID user, UUID action, String body, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/approvals/" + action + "/edit")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    /** The client wrote an hour ago: the 24-hour window is open. */
    private void windowOpen(Lead lead) {
        admin.sql("update northstar.conversations set last_inbound_at = now() - interval '1 hour',"
                        + " last_contact_message_at = now() - interval '1 hour' where id = :id")
                .param("id", lead.conversation())
                .update();
    }

    /** A 404 to an approve, with its request ID left out, so two can be compared. */
    private String notFoundBody(UUID user, UUID action) {
        MvcTestResult result = as(user, action, "approve", key());
        assertThat(result).hasStatus(404);
        JsonNode body = json(result);
        return body.get("code").stringValue() + "|" + body.get("message").stringValue();
    }

    /** Runs the requests on their own threads, all released at once, and returns their results. */
    private List<MvcTestResult> together(int count, Callable<MvcTestResult> request) throws Exception {
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<MvcTestResult>> submitted = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            submitted.add(threads.submit(() -> {
                ready.countDown();
                go.await();
                return request.call();
            }));
        }
        assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        List<MvcTestResult> results = new ArrayList<>();
        for (Future<MvcTestResult> result : submitted) results.add(result.get(60, TimeUnit.SECONDS));
        return results;
    }

    private static List<Integer> statuses(List<MvcTestResult> results) {
        return results.stream().map(result -> result.getResponse().getStatus()).toList();
    }

    private static List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        for (JsonNode item : page.get("items"))
            ids.add(UUID.fromString(item.get("id").stringValue()));
        return ids;
    }

    private static String key() {
        return "approval-api-" + UUID.randomUUID();
    }

    private String status(UUID action) {
        return admin.sql("select status from northstar.actions where id = :id")
                .param("id", action)
                .query(String.class)
                .single();
    }

    private UUID leadOf(UUID action) {
        return admin.sql("select lead_id from northstar.actions where id = :id")
                .param("id", action)
                .query(UUID.class)
                .single();
    }

    private long auditCount(UUID action) {
        return admin.sql("select count(*) from northstar.audit_log where target_id = :id")
                .param("id", action)
                .query(Long.class)
                .single();
    }

    private long keyCount(Team team, String key) {
        return admin.sql("select count(*) from northstar.request_keys where tenant_id = :t and idempotency_key = :k")
                .param("t", team.tenant())
                .param("k", key)
                .query(Long.class)
                .single();
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).hasStatus(status);
        return json(result);
    }

    private static JsonNode json(MvcTestResult result) {
        return JSON.readTree(body(result));
    }

    private static String body(MvcTestResult result) {
        try {
            return result.getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String code(MvcTestResult result) {
        return json(result).get("code").stringValue();
    }
}
