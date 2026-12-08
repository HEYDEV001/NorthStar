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
 * An admin's reassignment (P5) and soft deletion (P6) of a lead, and the lead's open timers on its page (step 3.9a,
 * workflow-spec.md sections 3 and 8), through the real login path against Postgres with RLS on: what each changes and
 * cancels, every refusal with its code and in order, the Idempotency-Key (P21), and who may do it to which lead (P9,
 * P11). Since step 3.9b, the lead's open tasks: the previous assignee's move with a reassignment, and every one is
 * cancelled with a deletion.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class LeadAdministrationApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "lead-admin-api-test";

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

    LeadAdministrationApiTests(
            @Autowired MockMvcTester mvc, @Autowired TestTokens tokens, @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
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

    // Reassigning

    @Test
    void P5_anAdminReassignsTheLeadAndItsConversationWithATimelineRow() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        assertThat(get(team.staffUser(), "/api/v1/leads/" + lead.id())).hasStatus(200);

        JsonNode reassigned = json(reassign(team.adminUser(), lead.id(), team.colleague(), "member_left", key()), 200);

        assertThat(reassigned.get("assignedMembershipId").stringValue())
                .isEqualTo(team.colleague().toString());
        assertThat(reassigned.get("version").intValue())
                .as("the lead's version goes up")
                .isOne();
        assertThat(conversationAssignee(lead)).isEqualTo(team.colleague());
        JsonNode row = timeline(team.adminUser(), lead.id()).get("items").get(0);
        assertThat(row.get("type").stringValue()).isEqualTo("reassigned");
        assertThat(row.get("summary").stringValue()).isEqualTo("reassigned");
        assertThat(row.get("actorType").stringValue()).isEqualTo("staff");
        assertThat(row.get("actorMembershipId").stringValue())
                .isEqualTo(team.adminMembership().toString());
        assertThat(row.get("refTable").isNull()).isTrue();
        assertThat(row.get("data").get("from").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(row.get("data").get("to").stringValue())
                .isEqualTo(team.colleague().toString());
        assertThat(row.get("data").get("reason").stringValue()).isEqualTo("member_left");

        // The previous assignee no longer sees the lead (P11); the new one does.
        assertThat(get(team.staffUser(), "/api/v1/leads/" + lead.id())).hasStatus(404);
        assertThat(json(get(team.colleagueUser(), "/api/v1/leads/" + lead.id()), 200)
                        .get("assignedMembershipId")
                        .stringValue())
                .isEqualTo(team.colleague().toString());

        // A move decided on the old version is now stale (P7).
        assertThat(code(post(
                        team.colleagueUser(),
                        "/api/v1/leads/" + lead.id() + "/stage",
                        "{\"to\": \"lost\", \"expectedVersion\": 0, \"reason\": \"other\"}",
                        key())))
                .isEqualTo("stale_lead");
    }

    @Test
    void P5_anUnassignedLeadWithNoConversationIsAssignedFromNull() {
        Team team = team();
        UUID lead = data.leadInStage(team.tenant(), workflowVersion(team), null, "new", null);

        json(reassign(team.adminUser(), lead, team.staff(), "workload", key()), 200);

        JsonNode row = timeline(team.adminUser(), lead).get("items").get(0);
        assertThat(row.get("data").get("from").isNull()).isTrue();
        assertThat(row.get("data").get("to").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(get(team.staffUser(), "/api/v1/leads/" + lead)).hasStatus(200);
    }

    @Test
    void P5_aTakeOverIsKeptThroughAReassignment() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        admin.sql("""
                        update northstar.conversations
                        set automation_paused = true, taken_over_by_membership_id = :m, taken_over_at = now()
                        where id = :id""").param("m", team.staff()).param("id", lead.conversation()).update();

        json(reassign(team.adminUser(), lead.id(), team.colleague(), "workload", key()), 200);

        assertThat(admin.sql("""
                                select automation_paused || '|' || taken_over_by_membership_id
                                from northstar.conversations where id = :id""")
                        .param("id", lead.conversation())
                        .query(String.class)
                        .single())
                .isEqualTo("true|" + team.staff());
        assertThat(conversationAssignee(lead)).isEqualTo(team.colleague());
    }

    @Test
    void P5_reassigningToTheCurrentAssigneeWritesNothing() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");

        JsonNode same = json(reassign(team.adminUser(), lead.id(), team.staff(), "workload", key()), 200);

        assertThat(same.get("version").intValue()).isZero();
        assertThat(rowCount(lead.id(), "reassigned")).isZero();
    }

    @Test
    void P21_aRepeatedReassignmentAnswersWithTheLeadAsItIsNowAndChangesNothingAgain() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        String key = key();

        JsonNode first = json(reassign(team.adminUser(), lead.id(), team.colleague(), "workload", key), 200);
        JsonNode again = json(reassign(team.adminUser(), lead.id(), team.colleague(), "workload", key), 200);

        assertThat(again).isEqualTo(first);
        assertThat(rowCount(lead.id(), "reassigned")).isOne();
        assertThat(keyCount(team, key)).isOne();
        assertThat(code(reassign(team.adminUser(), lead.id(), team.staff(), "workload", key)))
                .as("the same key with another request")
                .isEqualTo("idempotency_key_reused");
        assertThat(timelineRowKeyed(team, key))
                .as("the key records the timeline row")
                .isTrue();
    }

    @Test
    void P5_aReassignmentMovesThePreviousAssigneesOpenTasksAndNoOthers() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        UUID staffs = task(team.staffUser(), lead.id(), null);
        UUID admins = task(team.adminUser(), lead.id(), null);
        UUID done = task(team.staffUser(), lead.id(), null);
        assertThat(post(team.staffUser(), "/api/v1/tasks/" + done + "/complete", "{}", key()))
                .hasStatus(200);
        long rows = rowCount(lead.id(), "task");

        json(reassign(team.adminUser(), lead.id(), team.colleague(), "member_left", key()), 200);

        assertThat(taskState(staffs)).isEqualTo("open|" + team.colleague());
        assertThat(taskState(admins)).as("an admin's task stays theirs").isEqualTo("open|" + team.adminMembership());
        assertThat(taskState(done)).as("a closed task keeps its owner").isEqualTo("done|" + team.staff());
        assertThat(rowCount(lead.id(), "task"))
                .as("no task row: the reassigned row says it")
                .isEqualTo(rows);
        assertThat(json(post(team.colleagueUser(), "/api/v1/tasks/" + staffs + "/complete", "{}", key()), 200)
                        .get("status")
                        .stringValue())
                .as("the new assignee owns it now")
                .isEqualTo("done");
    }

    @Test
    void reassignRefusalsAnswerWithTheirCodeInOrderAndKeepNoKey() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        UUID invited = data.membership(team.tenant(), data.user(), "staff", "invited");
        UUID deactivated = data.membership(team.tenant(), data.user(), "staff", "deactivated");
        TestData.Member outsider = data.member("admin");
        String path = "/api/v1/leads/" + lead.id() + "/reassign";

        // The body first, then a staff member (before the key), then the key.
        assertThat(code(post(team.staffUser(), path, "{\"reason\": \"workload\"}", null)))
                .isEqualTo("validation_failed");
        assertThat(code(post(team.staffUser(), path, body(team.colleague(), "bored"), null)))
                .isEqualTo("reason_invalid");
        assertThat(code(post(team.staffUser(), path, body(team.colleague(), "workload"), null)))
                .as("staff, before the key")
                .isEqualTo("admin_only");
        assertThat(post(team.staffUser(), path, body(team.colleague(), "workload"), null))
                .hasStatus(403);
        assertThat(code(post(team.adminUser(), path, body(team.colleague(), "workload"), null)))
                .isEqualTo("idempotency_key_required");

        for (UUID notActive : List.of(invited, deactivated, outsider.membershipId(), UUID.randomUUID())) {
            String key = key();
            MvcTestResult refused = reassign(team.adminUser(), lead.id(), notActive, "workload", key);
            assertThat(refused).hasStatus(422);
            assertThat(code(refused)).isEqualTo("assignee_not_active");
            assertThat(keyCount(team, key)).isZero();
        }

        Lead closed = lead(team, team.staff(), "lost");
        String key = key();
        MvcTestResult closedLead = reassign(team.adminUser(), closed.id(), team.colleague(), "workload", key);
        assertThat(closedLead).hasStatus(409);
        assertThat(code(closedLead)).isEqualTo("lead_closed");
        assertThat(keyCount(team, key)).isZero();
        assertThat(assignee(lead.id())).isEqualTo(team.staff());
    }

    // Deleting

    @Test
    void P6_aDeletedLeadIs404EverywhereAndItsClientFacingWorkIsCancelled() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        UUID send = send(team, lead);
        UUID internal = internalAction(team, lead);
        UUID followUp = timer(team, lead, "follow_up", null, 1, 60);
        UUID reminder = timer(team, lead, "approval_reminder", send, 1, 30);
        long timelineRows = rowCount(lead.id(), null);

        assertThat(delete(team.adminUser(), lead.id(), "duplicate_lead", key())).hasStatus(204);

        assertThat(admin.sql("select deleted_at is not null from northstar.leads where id = :id")
                        .param("id", lead.id())
                        .query(Boolean.class)
                        .single())
                .isTrue();
        for (UUID user : List.of(team.adminUser(), team.staffUser())) {
            assertThat(get(user, "/api/v1/leads/" + lead.id())).hasStatus(404);
            assertThat(get(user, "/api/v1/leads/" + lead.id() + "/timeline")).hasStatus(404);
        }
        assertThat(code(post(
                        team.adminUser(),
                        "/api/v1/leads/" + lead.id() + "/stage",
                        "{\"to\": \"lost\", \"expectedVersion\": 0, \"reason\": \"other\"}",
                        key())))
                .isEqualTo("not_found");
        assertThat(reassign(team.adminUser(), lead.id(), team.colleague(), "workload", key()))
                .hasStatus(404);
        assertThat(delete(team.adminUser(), lead.id(), "duplicate_lead", key()))
                .as("a new key for a lead already deleted")
                .hasStatus(404);

        assertThat(actionState(send)).isEqualTo("cancelled|lead_deleted|failed|lead_deleted");
        assertThat(admin.sql("select status from northstar.actions where id = :id")
                        .param("id", internal)
                        .query(String.class)
                        .single())
                .as("an action that messages nobody finishes")
                .isEqualTo("pending");
        assertThat(timerState(followUp)).isEqualTo("cancelled|lead_deleted");
        assertThat(timerState(reminder)).as("an approval reminder too").isEqualTo("cancelled|lead_deleted");
        assertThat(rowCount(lead.id(), null)).as("no timeline row").isEqualTo(timelineRows);
        assertThat(admin.sql("""
                                select action || '|' || target_table || '|' || (metadata ->> 'from') || '|'
                                       || (metadata ->> 'to') || '|' || (metadata ->> 'reason') || '|' || actor_user_id
                                from northstar.audit_log where target_id = :id""").param("id", lead.id()).query(String.class).list())
                .containsExactly("lead.deleted|leads|active|deleted|duplicate_lead|" + team.adminUser());
        assertThat(json(get(team.adminUser(), "/api/v1/approvals"), 200).get("items"))
                .as("the approvals list")
                .isEmpty();
    }

    @Test
    void P6_deletingALeadInNeedsHumanClearsTheInboxFlagUnlessTakenOver() {
        Team team = team();
        Lead escalated = lead(team, team.staff(), "needs_human");
        Lead takenOver = lead(team, team.staff(), "needs_human");
        admin.sql(
                        "update northstar.conversations set needs_human = true, automation_paused = true where id in (:a, :b)")
                .param("a", escalated.conversation())
                .param("b", takenOver.conversation())
                .update();
        admin.sql("""
                        update northstar.conversations set taken_over_by_membership_id = :m, taken_over_at = now()
                        where id = :id""")
                .param("m", team.staff())
                .param("id", takenOver.conversation())
                .update();

        assertThat(delete(team.adminUser(), escalated.id(), "test_or_spam", key()))
                .hasStatus(204);
        assertThat(delete(team.adminUser(), takenOver.id(), "test_or_spam", key()))
                .hasStatus(204);

        assertThat(flags(escalated)).isEqualTo("false|false");
        assertThat(flags(takenOver)).as("the take over keeps automation paused").isEqualTo("false|true");
    }

    @Test
    void P6_theDeletedLeadsContactMayOpenANewLead() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        String phone = admin.sql("select normalized_phone from northstar.contacts where id = :id")
                .param("id", lead.contact())
                .query(String.class)
                .single();
        assertThat(code(enter(team.adminUser(), phone, key()))).isEqualTo("contact_exists");

        assertThat(delete(team.adminUser(), lead.id(), "entered_by_mistake", key()))
                .hasStatus(204);

        JsonNode next = json(enter(team.adminUser(), phone, key()), 201);
        assertThat(next.get("contact").get("id").stringValue())
                .isEqualTo(lead.contact().toString());
        assertThat(next.get("id").stringValue()).isNotEqualTo(lead.id().toString());
    }

    @Test
    void P6_deletingALeadCancelsItsOpenTasksWithNoTimelineRow() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        UUID open = task(team.staffUser(), lead.id(), null);
        UUID admins = task(team.adminUser(), lead.id(), null);
        UUID done = task(team.staffUser(), lead.id(), null);
        assertThat(post(team.staffUser(), "/api/v1/tasks/" + done + "/complete", "{}", key()))
                .hasStatus(200);
        long rows = rowCount(lead.id(), null);

        assertThat(delete(team.adminUser(), lead.id(), "duplicate_lead", key())).hasStatus(204);

        assertThat(taskState(open)).isEqualTo("cancelled|" + team.staff() + "|lead_deleted");
        assertThat(taskState(admins)).isEqualTo("cancelled|" + team.adminMembership() + "|lead_deleted");
        assertThat(taskState(done)).isEqualTo("done|" + team.staff());
        assertThat(rowCount(lead.id(), null)).as("no timeline row").isEqualTo(rows);
        assertThat(post(team.adminUser(), "/api/v1/tasks/" + admins + "/complete", "{}", key()))
                .as("gone with its lead")
                .hasStatus(404);
    }

    @Test
    void P21_aRepeatedDeletionAnswers204AgainAndAuditsOnce() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        String key = key();

        assertThat(delete(team.adminUser(), lead.id(), "other", key)).hasStatus(204);
        assertThat(delete(team.adminUser(), lead.id(), "other", key)).hasStatus(204);

        assertThat(admin.sql("select count(*) from northstar.audit_log where target_id = :id")
                        .param("id", lead.id())
                        .query(Long.class)
                        .single())
                .isOne();
        assertThat(keyCount(team, key)).isOne();
        assertThat(code(delete(team.adminUser(), lead.id(), "client_request", key)))
                .as("the same key with another request")
                .isEqualTo("idempotency_key_reused");
    }

    @Test
    void deleteRefusalsAnswerWithTheirCodeInOrderAndKeepNoKey() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        String path = "/api/v1/leads/" + lead.id() + "/delete";

        assertThat(code(post(team.staffUser(), path, "{}", null))).isEqualTo("validation_failed");
        assertThat(code(post(team.staffUser(), path, "{\"reason\": \"bored\"}", null)))
                .isEqualTo("reason_invalid");
        assertThat(code(post(team.staffUser(), path, "{\"reason\": \"other\"}", null)))
                .as("staff, before the key")
                .isEqualTo("admin_only");
        assertThat(code(post(team.adminUser(), path, "{\"reason\": \"other\"}", null)))
                .isEqualTo("idempotency_key_required");
        String key = key();
        assertThat(delete(team.adminUser(), UUID.randomUUID(), "other", key)).hasStatus(404);
        assertThat(keyCount(team, key)).isZero();
        assertThat(get(team.adminUser(), "/api/v1/leads/" + lead.id())).hasStatus(200);
    }

    // Open timers on the lead's page

    @Test
    void aLeadsPageShowsItsScheduledTimersByFireTime() {
        Team team = team();
        Lead lead = lead(team, team.staff(), "work");
        UUID later = timer(team, lead, "follow_up", null, 2, 120);
        UUID sooner = timer(team, lead, "review_request", null, 1, 30);
        UUID done = timer(team, lead, "follow_up", null, 1, 10);
        admin.sql("update northstar.timers set status = 'fired', fired_at = now() where id = :id")
                .param("id", done)
                .update();
        admin.sql("update northstar.timers set held_since = now() where id = :id")
                .param("id", later)
                .update();

        JsonNode timers =
                json(get(team.staffUser(), "/api/v1/leads/" + lead.id()), 200).get("openTimers");

        assertThat(timers.size()).isEqualTo(2);
        assertThat(timers.get(0).get("id").stringValue()).isEqualTo(sooner.toString());
        assertThat(timers.get(0).get("type").stringValue()).isEqualTo("review_request");
        assertThat(timers.get(0).get("attempt").intValue()).isOne();
        assertThat(timers.get(0).get("dueAt").stringValue()).endsWith("Z");
        assertThat(timers.get(0).get("fireAt").stringValue()).endsWith("Z");
        assertThat(timers.get(0).has("heldSince")
                        && timers.get(0).get("heldSince").isNull())
                .isTrue();
        assertThat(timers.get(1).get("id").stringValue()).isEqualTo(later.toString());
        assertThat(timers.get(1).get("attempt").intValue()).isEqualTo(2);
        assertThat(timers.get(1).get("heldSince").stringValue()).endsWith("Z");

        JsonNode none = json(
                        get(
                                team.adminUser(),
                                "/api/v1/leads/" + lead(team, null, "new").id()),
                        200)
                .get("openTimers");
        assertThat(none.isArray() && none.isEmpty()).isTrue();
    }

    // Who may do it to which lead

    @Test
    void P9_anotherBusinesssLeadIsTheSame404AsAMissingOne() {
        Team team = team();
        Team other = team();
        Lead foreign = lead(other, other.staff(), "work");

        assertThat(answers(team, foreign.id())).isEqualTo(answers(team, UUID.randomUUID()));
        assertThat(assignee(foreign.id())).isEqualTo(other.staff());
        assertThat(admin.sql("select deleted_at is null from northstar.leads where id = :id")
                        .param("id", foreign.id())
                        .query(Boolean.class)
                        .single())
                .isTrue();
    }

    @Test
    void P11_staffReassignAndDeleteNothingNotEvenTheirOwnLeads() {
        Team team = team();
        Lead own = lead(team, team.staff(), "work");

        assertThat(code(reassign(team.staffUser(), own.id(), team.colleague(), "workload", key())))
                .isEqualTo("admin_only");
        assertThat(code(delete(team.staffUser(), own.id(), "other", key()))).isEqualTo("admin_only");

        assertThat(assignee(own.id())).isEqualTo(team.staff());
        assertThat(get(team.staffUser(), "/api/v1/leads/" + own.id())).hasStatus(200);
    }

    // Helpers

    private record Lead(UUID id, UUID contact, UUID conversation, UUID entry) {}

    /** A lead in this stage assigned to the membership (null: unassigned), with its own conversation. */
    private Lead lead(Team team, UUID assignee, String stage) {
        UUID contact = data.contact(team.tenant());
        UUID conversation = data.conversation(team.tenant(), contact, assignee);
        UUID entry = UUID.randomUUID();
        UUID id = admin.sql("""
                        insert into northstar.leads
                          (tenant_id, contact_id, conversation_id, workflow_version_id, stage, previous_stage, origin,
                           stage_entry_id, assigned_membership_id, closed_at)
                        select :t, :contact, :conversation, current_version_id, :stage,
                               case when :stage = 'needs_human' then 'work' end, 'direct', :entry, :assignee,
                               case when :stage = 'lost' then now() end
                        from northstar.workflows where tenant_id = :t
                        returning id""")
                .param("t", team.tenant())
                .param("contact", contact)
                .param("conversation", conversation)
                .param("stage", stage)
                .param("entry", entry)
                .param("assignee", assignee)
                .query(UUID.class)
                .single();
        return new Lead(id, contact, conversation, entry);
    }

    private UUID workflowVersion(Team team) {
        return admin.sql("select current_version_id from northstar.workflows where tenant_id = :t")
                .param("t", team.tenant())
                .query(UUID.class)
                .single();
    }

    /** A WhatsApp send of the lead waiting for staff, its message queued. */
    private UUID send(Team team, Lead lead) {
        UUID message = admin.sql("""
                        insert into northstar.messages
                          (tenant_id, conversation_id, lead_id, direction, sender_type, type, body, status)
                        values (:t, :c, :lead, 'out', 'system', 'text', 'Your quote', 'queued') returning id""")
                .param("t", team.tenant())
                .param("c", lead.conversation())
                .param("lead", lead.id())
                .query(UUID.class)
                .single();
        UUID id = UUID.randomUUID();
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, lead_id, type, status, idempotency_key, mode, approval, payload,
                           recipient_contact_id, stage_entry_id, step_index, step_action)
                        values (:id, :t, :lead, 'whatsapp.send', 'needs_review', :key, 'approval', 'staff',
                                jsonb_build_object('messageId', cast(:message as text)), :contact, :entry, 0,
                                'send_quote')""")
                .param("id", id)
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("key", "test:" + id)
                .param("message", message)
                .param("contact", lead.contact())
                .param("entry", lead.entry())
                .update();
        return id;
    }

    /** A pending action of the lead that messages nobody, due tomorrow. */
    private UUID internalAction(Team team, Lead lead) {
        UUID id = UUID.randomUUID();
        admin.sql("""
                        insert into northstar.actions
                          (id, tenant_id, lead_id, type, status, idempotency_key, mode, next_attempt_at)
                        values (:id, :t, :lead, 'test.fake', 'pending', :key, 'automatic', now() + interval '1 day')""")
                .param("id", id)
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("key", "test:" + id)
                .update();
        return id;
    }

    /** A scheduled timer of the lead (an approval reminder names its action), firing in this many minutes. */
    private UUID timer(Team team, Lead lead, String type, UUID action, int attempt, int minutes) {
        return admin.sql("""
                        insert into northstar.timers
                          (tenant_id, lead_id, stage_entry_id, type, timer_key, attempt, action_id, step_index,
                           step_action, started_at, due_at, fire_at, job_id)
                        values (:t, :lead, case when cast(:action as uuid) is null then cast(:entry as uuid) end,
                                :type, :key, :attempt, cast(:action as uuid),
                                case when :type = 'review_request' then 0 end,
                                case when :type = 'review_request' then 'request_review' end,
                                now(), now() + make_interval(mins => :minutes),
                                now() + make_interval(mins => :minutes), gen_random_uuid())
                        returning id""")
                .param("t", team.tenant())
                .param("lead", lead.id())
                .param("entry", lead.entry())
                .param("type", type)
                .param("key", "test:" + UUID.randomUUID())
                .param("attempt", attempt)
                .param("action", action)
                .param("minutes", minutes)
                .query(UUID.class)
                .single();
    }

    /** An open task on the lead, opened through the API by this member (owner null: themselves). */
    private UUID task(UUID user, UUID lead, UUID owner) {
        String body = owner == null
                ? "{\"title\": \"Call back\"}"
                : "{\"title\": \"Call back\", \"ownerMembershipId\": \"" + owner + "\"}";
        return UUID.fromString(json(post(user, "/api/v1/leads/" + lead + "/tasks", body, key()), 201)
                .get("id")
                .stringValue());
    }

    /** status|owner, then |cancel reason when it has one, for a task. */
    private String taskState(UUID task) {
        return admin.sql("""
                        select status || '|' || owner_membership_id || coalesce('|' || cancel_reason, '')
                        from northstar.tasks where id = :id""").param("id", task).query(String.class).single();
    }

    /** status|reason, for a timer. */
    private String timerState(UUID timer) {
        return admin.sql("select status || '|' || coalesce(reason, '') from northstar.timers where id = :id")
                .param("id", timer)
                .query(String.class)
                .single();
    }

    /** action status|cancel_reason|message status|error_code, for a send. */
    private String actionState(UUID action) {
        return admin.sql("""
                        select a.status || '|' || coalesce(a.cancel_reason, '') || '|' || m.status || '|'
                               || coalesce(m.error_code, '')
                        from northstar.actions a
                        join northstar.messages m on m.id = cast(a.payload ->> 'messageId' as uuid)
                        where a.id = :id""").param("id", action).query(String.class).single();
    }

    /** needs_human|automation_paused, for the lead's conversation. */
    private String flags(Lead lead) {
        return admin.sql("select needs_human || '|' || automation_paused from northstar.conversations where id = :id")
                .param("id", lead.conversation())
                .query(String.class)
                .single();
    }

    private UUID assignee(UUID lead) {
        return admin.sql("select assigned_membership_id from northstar.leads where id = :id")
                .param("id", lead)
                .query(UUID.class)
                .single();
    }

    private UUID conversationAssignee(Lead lead) {
        return admin.sql("select assigned_membership_id from northstar.conversations where id = :id")
                .param("id", lead.conversation())
                .query(UUID.class)
                .single();
    }

    /** The lead's timeline rows of this type (null: every type). */
    private long rowCount(UUID lead, String type) {
        return admin.sql("""
                        select count(*) from northstar.timeline_events
                        where lead_id = :lead and (cast(:type as text) is null or type = :type)""")
                .param("lead", lead)
                .param("type", type)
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

    private boolean timelineRowKeyed(Team team, String key) {
        return admin.sql("""
                        select exists (
                          select from northstar.request_keys k
                          join northstar.timeline_events e on e.id = k.target_id
                          where k.tenant_id = :t and k.idempotency_key = :k and e.type = 'reassigned')""")
                .param("t", team.tenant())
                .param("k", key)
                .query(Boolean.class)
                .single();
    }

    /** status|body of GET lead, reassign and delete, the request ID fixed so bodies compare. */
    private List<String> answers(Team team, UUID lead) {
        List<String> answers = new ArrayList<>();
        for (MvcTestResult result : List.of(
                get(team.adminUser(), "/api/v1/leads/" + lead),
                reassign(team.adminUser(), lead, team.colleague(), "workload", key()),
                delete(team.adminUser(), lead, "other", key()))) {
            answers.add(result.getResponse().getStatus() + "|" + body(result));
        }
        return answers;
    }

    private JsonNode timeline(UUID user, UUID lead) {
        return json(get(user, "/api/v1/leads/" + lead + "/timeline"), 200);
    }

    private static String body(UUID membership, String reason) {
        return "{\"membershipId\": \"" + membership + "\", \"reason\": \"" + reason + "\"}";
    }

    private MvcTestResult reassign(UUID user, UUID lead, UUID membership, String reason, String key) {
        return post(user, "/api/v1/leads/" + lead + "/reassign", body(membership, reason), key);
    }

    private MvcTestResult delete(UUID user, UUID lead, String reason, String key) {
        return post(user, "/api/v1/leads/" + lead + "/delete", "{\"reason\": \"" + reason + "\"}", key);
    }

    private MvcTestResult enter(UUID user, String phone, String key) {
        return post(user, "/api/v1/leads", "{\"phone\": \"" + phone + "\"}", key);
    }

    private MvcTestResult post(UUID user, String uri, String body, String idempotencyKey) {
        var post = mvc.post()
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    private MvcTestResult get(UUID user, String uri) {
        return mvc.get()
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .header(LogContext.REQUEST_ID_HEADER, REQUEST_ID)
                .exchange();
    }

    private static String key() {
        return "lead-admin-" + UUID.randomUUID();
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
