package com.northstar.crm.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.api.LogContext;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Members' tasks on a lead (step 3.9b, workflow-spec.md section 3), through the real login path against Postgres with
 * RLS on: a staff member's task for themselves, an admin's for the lead's assignee or any admin; done or cancelled once,
 * by the owner or an admin, each with a timeline row; the lead's open tasks on its page, by due time; every refusal with
 * its code and in order; the Idempotency-Key (P21); who may do it to which lead (P9, P11); the title never in a log.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class LeadTasksApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "lead-tasks-api-test";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;

    LeadTasksApiTests(@Autowired MockMvcTester mvc, @Autowired TestTokens tokens, @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with two admins and two staff members, each staff member with a lead of their own. */
    private record Team(
            UUID tenant,
            UUID version,
            UUID adminUser,
            UUID adminMembership,
            UUID secondAdminUser,
            UUID secondAdmin,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague,
            UUID lead,
            UUID colleaguesLead) {}

    private Team team() {
        TestData.Member owner = data.member("admin");
        UUID version = data.workflowVersion(owner.tenantId());
        UUID secondAdminUser = data.user();
        UUID secondAdmin = data.membership(owner.tenantId(), secondAdminUser, "admin", "active");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        return new Team(
                owner.tenantId(),
                version,
                owner.userId(),
                owner.membershipId(),
                secondAdminUser,
                secondAdmin,
                staffUser,
                staff,
                colleagueUser,
                colleague,
                data.lead(owner.tenantId(), version, staff),
                data.lead(owner.tenantId(), version, colleague));
    }

    // Opening

    @Test
    void aStaffMemberOpensATaskForThemselvesWithATimelineRow() {
        Team team = team();
        Instant due = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        JsonNode task = json(open(team.staffUser(), team.lead(), "Call back about the date", due, null, key()), 201);

        assertThat(task.get("leadId").stringValue()).isEqualTo(team.lead().toString());
        assertThat(task.get("title").stringValue()).isEqualTo("Call back about the date");
        assertThat(task.get("ownerMembershipId").stringValue())
                .as("the caller when left out")
                .isEqualTo(team.staff().toString());
        assertThat(task.get("createdByMembershipId").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(Instant.parse(task.get("dueAt").stringValue())).isEqualTo(due);
        assertThat(task.get("status").stringValue()).isEqualTo("open");
        assertThat(task.get("completedAt").isNull()).isTrue();
        assertThat(task.get("cancelReason").isNull()).isTrue();
        assertThat(task.get("createdAt").stringValue()).endsWith("Z");

        JsonNode row = timeline(team.staffUser(), team.lead()).get("items").get(0);
        assertThat(row(row)).isEqualTo("task|opened|staff|" + team.staff() + "|tasks|" + id(task));
        assertThat(row.get("data").get("owner").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(Instant.parse(row.get("data").get("due_at").stringValue())).isEqualTo(due);
        assertThat(row.get("data").has("title")).as("never the title").isFalse();

        JsonNode untimed =
                json(open(team.staffUser(), team.lead(), "Send the brochure", null, team.staff(), key()), 201);
        assertThat(untimed.get("dueAt").isNull()).isTrue();
        assertThat(timeline(team.staffUser(), team.lead())
                        .get("items")
                        .get(0)
                        .get("data")
                        .get("due_at")
                        .isNull())
                .isTrue();
    }

    @Test
    void anAdminGivesATaskToTheLeadsAssigneeOrToAnyAdminButNoOtherStaffMember() {
        Team team = team();

        JsonNode assignees = json(open(team.adminUser(), team.lead(), "Confirm", null, team.staff(), key()), 201);
        JsonNode admins = json(open(team.adminUser(), team.lead(), "Approve", null, team.secondAdmin(), key()), 201);
        JsonNode own = json(open(team.adminUser(), team.lead(), "Check", null, null, key()), 201);

        assertThat(assignees.get("ownerMembershipId").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(assignees.get("createdByMembershipId").stringValue())
                .isEqualTo(team.adminMembership().toString());
        assertThat(admins.get("ownerMembershipId").stringValue())
                .isEqualTo(team.secondAdmin().toString());
        assertThat(own.get("ownerMembershipId").stringValue())
                .isEqualTo(team.adminMembership().toString());
        UUID unassigned = data.lead(team.tenant(), team.version(), null);
        assertThat(open(team.adminUser(), unassigned, "Find an owner", null, team.secondAdmin(), key()))
                .as("an unassigned lead, for an admin")
                .hasStatus(201);

        String key = key();
        MvcTestResult colleague = open(team.adminUser(), team.lead(), "x", null, team.colleague(), key);
        assertThat(colleague).hasStatus(422);
        assertThat(code(colleague)).isEqualTo("owner_cannot_see_lead");
        assertThat(keyCount(team, key)).isZero();
        assertThat(code(open(team.adminUser(), unassigned, "x", null, team.staff(), key())))
                .as("nobody's lead, for a staff member")
                .isEqualTo("owner_cannot_see_lead");

        UUID invited = data.membership(team.tenant(), data.user(), "admin", "invited");
        UUID deactivated = data.membership(team.tenant(), data.user(), "admin", "deactivated");
        TestData.Member outsider = data.member("admin");
        for (UUID notActive : List.of(invited, deactivated, outsider.membershipId(), UUID.randomUUID())) {
            String attempt = key();
            MvcTestResult refused = open(team.adminUser(), team.lead(), "x", null, notActive, attempt);
            assertThat(refused).hasStatus(422);
            assertThat(code(refused)).isEqualTo("owner_not_active");
            assertThat(keyCount(team, attempt)).isZero();
        }
        assertThat(taskCount(team.lead())).isEqualTo(3);
    }

    @Test
    void openRefusalsAnswerWithTheirCodeInOrderAndKeepNoKey() {
        Team team = team();
        String path = "/api/v1/leads/" + team.lead() + "/tasks";

        for (String body : List.of(
                "{}",
                "{\"title\": \"\"}",
                "{\"title\": \"  \"}",
                "{\"title\": \"Two\\nlines\"}",
                body("x".repeat(201), null, null))) {
            assertThat(code(post(team.staffUser(), path, body, null))).as(body).isEqualTo("validation_failed");
        }
        assertThat(code(post(team.staffUser(), path, "{\"title\": \"x\", \"dueAt\": \"tomorrow\"}", null)))
                .isEqualTo("malformed_request");
        assertThat(json(open(team.staffUser(), team.lead(), "é".repeat(200), null, null, key()), 201)
                        .get("title")
                        .stringValue())
                .as("200 characters")
                .hasSize(200);
        MvcTestResult notAllowed = post(team.staffUser(), path, body("x", null, team.adminMembership()), null);
        assertThat(notAllowed)
                .as("a staff member naming another owner, before the key")
                .hasStatus(403);
        assertThat(code(notAllowed)).isEqualTo("owner_not_allowed");
        assertThat(code(post(team.staffUser(), path, body("x", null, team.staff()), null)))
                .as("naming themselves is fine")
                .isEqualTo("idempotency_key_required");

        String key = key();
        assertThat(open(team.adminUser(), UUID.randomUUID(), "x", null, null, key))
                .hasStatus(404);
        assertThat(keyCount(team, key)).isZero();

        for (String closing : List.of("lost", "junk", "cancelled")) {
            UUID closed = data.lead(team.tenant(), team.version(), team.staff());
            data.closeLead(closed, closing);
            String attempt = key();
            MvcTestResult refused = open(team.adminUser(), closed, "x", null, team.colleague(), attempt);
            assertThat(refused).as(closing + ", before the owner").hasStatus(409);
            assertThat(code(refused)).isEqualTo("lead_closed");
            assertThat(keyCount(team, attempt)).isZero();
        }
        UUID completed = data.lead(team.tenant(), team.version(), team.staff());
        data.closeLead(completed, "completed");
        assertThat(open(team.staffUser(), completed, "Ask for a review", null, null, key()))
                .as("a completed lead still takes work")
                .hasStatus(201);
    }

    // Completing and cancelling

    @Test
    void theOwnerOrAnAdminCompletesOrCancelsAnOpenTaskOnceWithATimelineRow() {
        Team team = team();
        UUID staffs = id(json(open(team.staffUser(), team.lead(), "Call", null, null, key()), 201));
        UUID admins = id(json(open(team.adminUser(), team.lead(), "Approve", null, null, key()), 201));
        UUID cancelled = id(json(open(team.staffUser(), team.lead(), "Visit", null, null, key()), 201));

        MvcTestResult notOwner = complete(team.staffUser(), admins, key());
        assertThat(notOwner).hasStatus(403);
        assertThat(code(notOwner)).isEqualTo("not_task_owner");
        assertThat(code(cancel(team.staffUser(), admins, key()))).isEqualTo("not_task_owner");

        JsonNode done = json(complete(team.staffUser(), staffs, key()), 200);
        assertThat(done.get("status").stringValue()).isEqualTo("done");
        assertThat(done.get("completedAt").stringValue()).endsWith("Z");
        JsonNode row = timeline(team.adminUser(), team.lead()).get("items").get(0);
        assertThat(row(row)).isEqualTo("task|done|staff|" + team.staff() + "|tasks|" + staffs);
        assertThat(row.get("data").get("owner").stringValue())
                .isEqualTo(team.staff().toString());

        JsonNode byAdmin = json(cancel(team.adminUser(), cancelled, key()), 200);
        assertThat(byAdmin.get("status").stringValue()).as("an admin, any task").isEqualTo("cancelled");
        assertThat(byAdmin.get("cancelReason").stringValue()).isEqualTo("member_cancelled");
        assertThat(byAdmin.get("completedAt").isNull()).isTrue();
        row = timeline(team.adminUser(), team.lead()).get("items").get(0);
        assertThat(row(row)).isEqualTo("task|cancelled|staff|" + team.adminMembership() + "|tasks|" + cancelled);
        assertThat(row.get("data").get("owner").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(row.get("data").get("reason").stringValue()).isEqualTo("member_cancelled");

        long rows = rowCount(team.lead());
        for (UUID closed : List.of(staffs, cancelled)) {
            for (MvcTestResult again :
                    List.of(complete(team.adminUser(), closed, key()), cancel(team.adminUser(), closed, key()))) {
                assertThat(again).hasStatus(409);
                assertThat(code(again)).isEqualTo("task_closed");
            }
        }
        assertThat(rowCount(team.lead())).isEqualTo(rows);
        assertThat(json(complete(team.adminUser(), admins, key()), 200)
                        .get("status")
                        .stringValue())
                .isEqualTo("done");
        assertThat(complete(team.adminUser(), UUID.randomUUID(), key())).hasStatus(404);
        assertThat(code(post(team.adminUser(), "/api/v1/tasks/" + admins + "/complete", "{}", null)))
                .isEqualTo("idempotency_key_required");
    }

    @Test
    void aLeadsPageShowsItsOpenTasksByDueTimeThoseWithNoneLast() {
        Team team = team();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        UUID later = id(json(open(team.adminUser(), team.lead(), "b", now.plus(3, ChronoUnit.DAYS), null, key()), 201));
        UUID untimed = id(json(open(team.staffUser(), team.lead(), "c", null, null, key()), 201));
        UUID sooner =
                id(json(open(team.staffUser(), team.lead(), "a", now.plus(1, ChronoUnit.HOURS), null, key()), 201));
        UUID alsoUntimed = id(json(open(team.staffUser(), team.lead(), "d", null, null, key()), 201));
        UUID done = id(json(open(team.staffUser(), team.lead(), "e", now, null, key()), 201));
        json(complete(team.staffUser(), done, key()), 200);

        JsonNode tasks =
                json(get(team.staffUser(), "/api/v1/leads/" + team.lead()), 200).get("openTasks");

        List<UUID> ids = new ArrayList<>();
        tasks.forEach(task -> ids.add(id(task)));
        assertThat(ids).containsExactly(sooner, later, untimed, alsoUntimed);
        assertThat(tasks.get(0).get("title").stringValue()).isEqualTo("a");
        assertThat(tasks.get(1).get("ownerMembershipId").stringValue())
                .isEqualTo(team.adminMembership().toString());

        JsonNode none = json(get(team.adminUser(), "/api/v1/leads/" + team.colleaguesLead()), 200)
                .get("openTasks");
        assertThat(none.isArray() && none.isEmpty()).isTrue();
    }

    @Test
    void P21_aRepeatedRequestAnswersWithTheTaskAsItIsNowAndChangesNothingAgain() {
        Team team = team();
        String key = key();

        JsonNode first = json(open(team.staffUser(), team.lead(), "Once", null, null, key), 201);
        JsonNode again = json(open(team.staffUser(), team.lead(), "Once", null, null, key), 200);

        assertThat(again).isEqualTo(first);
        assertThat(taskCount(team.lead())).isOne();
        assertThat(code(open(team.staffUser(), team.lead(), "Twice", null, null, key)))
                .as("the same key with another request")
                .isEqualTo("idempotency_key_reused");
        assertThat(code(open(team.staffUser(), team.lead(), "Once", null, team.staff(), key)))
                .as("naming the owner is another request too")
                .isEqualTo("idempotency_key_reused");

        String completion = key();
        JsonNode done = json(complete(team.staffUser(), id(first), completion), 200);
        long rows = rowCount(team.lead());
        assertThat(json(complete(team.staffUser(), id(first), completion), 200))
                .as("a repeat, not task_closed")
                .isEqualTo(done);
        assertThat(rowCount(team.lead())).isEqualTo(rows);
        assertThat(code(cancel(team.staffUser(), id(first), completion)))
                .as("a key belongs to one operation: cancelling with it is a new request")
                .isEqualTo("task_closed");
    }

    // Who may do it to which lead

    @Test
    void P9_anotherBusinesssLeadAndTaskAreTheSame404AsMissingOnes() {
        Team team = team();
        Team other = team();
        UUID foreign = id(json(open(other.adminUser(), other.lead(), "Theirs", null, null, key()), 201));

        assertThat(answers(team, other.lead(), foreign)).isEqualTo(answers(team, UUID.randomUUID(), UUID.randomUUID()));
        assertThat(admin.sql("select status from northstar.tasks where id = :id")
                        .param("id", foreign)
                        .query(String.class)
                        .single())
                .isEqualTo("open");
        assertThat(taskCount(other.lead())).isOne();
    }

    @Test
    void P11_aStaffMemberOpensAndClosesOnlyTheTasksOfTheirOwnLeads() {
        Team team = team();
        UUID colleagues = id(json(open(team.colleagueUser(), team.colleaguesLead(), "Mine", null, null, key()), 201));

        assertThat(open(team.staffUser(), team.colleaguesLead(), "x", null, null, key()))
                .hasStatus(404);
        assertThat(complete(team.staffUser(), colleagues, key())).hasStatus(404);
        assertThat(cancel(team.staffUser(), colleagues, key())).hasStatus(404);
        assertThat(taskCount(team.colleaguesLead())).isOne();
        assertThat(json(get(team.colleagueUser(), "/api/v1/leads/" + team.colleaguesLead()), 200)
                        .get("openTasks")
                        .size())
                .isOne();
    }

    @Test
    void logsCarryIdsAndCodesButNeverATasksTitleOrTheKey(CapturedOutput output) {
        Team team = team();
        String title = "Collect the 50,000 advance from Mrs Iyer";
        String key = "secret-key-" + UUID.randomUUID();

        UUID task = id(json(open(team.staffUser(), team.lead(), title, null, null, key), 201));
        json(open(team.staffUser(), team.lead(), title, null, null, key), 200);
        json(cancel(team.staffUser(), task, key()), 200);

        assertThat(output.getAll())
                .contains("task.opened task_id=" + task)
                .contains("task.cancelled task_id=" + task)
                .doesNotContain("50,000")
                .doesNotContain("Iyer")
                .doesNotContain(key);
    }

    // Helpers

    /** status|body of opening, completing and cancelling, the request ID fixed so bodies compare. */
    private List<String> answers(Team team, UUID lead, UUID task) {
        List<String> answers = new ArrayList<>();
        for (MvcTestResult result : List.of(
                open(team.adminUser(), lead, "x", null, null, key()),
                complete(team.adminUser(), task, key()),
                cancel(team.adminUser(), task, key()))) {
            answers.add(result.getResponse().getStatus() + "|" + body(result));
        }
        return answers;
    }

    /** type|summary|actor type|actor|ref table|ref ID of a timeline row. */
    private static String row(JsonNode row) {
        return row.get("type").stringValue() + "|" + row.get("summary").stringValue() + "|"
                + row.get("actorType").stringValue() + "|"
                + row.get("actorMembershipId").stringValue() + "|"
                + row.get("refTable").stringValue() + "|" + row.get("refId").stringValue();
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").stringValue());
    }

    private long taskCount(UUID lead) {
        return admin.sql("select count(*) from northstar.tasks where lead_id = :lead")
                .param("lead", lead)
                .query(Long.class)
                .single();
    }

    private long rowCount(UUID lead) {
        return admin.sql("select count(*) from northstar.timeline_events where lead_id = :lead")
                .param("lead", lead)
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

    private JsonNode timeline(UUID user, UUID lead) {
        return json(get(user, "/api/v1/leads/" + lead + "/timeline"), 200);
    }

    private static String body(String title, Instant dueAt, UUID owner) {
        ObjectNode body = JSON.createObjectNode();
        body.put("title", title);
        if (dueAt != null) body.put("dueAt", dueAt.toString());
        if (owner != null) body.put("ownerMembershipId", owner.toString());
        return body.toString();
    }

    private MvcTestResult open(UUID user, UUID lead, String title, Instant dueAt, UUID owner, String key) {
        return post(user, "/api/v1/leads/" + lead + "/tasks", body(title, dueAt, owner), key);
    }

    private MvcTestResult complete(UUID user, UUID task, String key) {
        return post(user, "/api/v1/tasks/" + task + "/complete", "{}", key);
    }

    private MvcTestResult cancel(UUID user, UUID task, String key) {
        return post(user, "/api/v1/tasks/" + task + "/cancel", "{}", key);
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
        return "lead-tasks-" + UUID.randomUUID();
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
