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
 * A lead's notes (step 3.9b, workflow-spec.md section 3), through the real login path against Postgres with RLS on: a
 * note or a logged call written with a timeline row that never carries its text; the notes listed newest first by pages,
 * a deleted one as a tombstone; deletion by the author or an admin, once; every refusal with its code and in order; the
 * Idempotency-Key (P21); who may do it to which lead (P9, P11); a deleted lead's notes gone with it; the text never in
 * a log.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class LeadNotesApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "lead-notes-api-test";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;

    LeadNotesApiTests(@Autowired MockMvcTester mvc, @Autowired TestTokens tokens, @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** A business with an admin and two staff members, each staff member with a lead of their own. */
    private record Team(
            UUID tenant,
            UUID adminUser,
            UUID adminMembership,
            UUID staffUser,
            UUID staff,
            UUID colleagueUser,
            UUID colleague,
            UUID lead,
            UUID colleaguesLead) {}

    private Team team() {
        TestData.Member owner = data.member("admin");
        UUID version = data.workflowVersion(owner.tenantId());
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleagueUser = data.user();
        UUID colleague = data.membership(owner.tenantId(), colleagueUser, "staff", "active");
        return new Team(
                owner.tenantId(),
                owner.userId(),
                owner.membershipId(),
                staffUser,
                staff,
                colleagueUser,
                colleague,
                data.lead(owner.tenantId(), version, staff),
                data.lead(owner.tenantId(), version, colleague));
    }

    // Writing

    @Test
    void aMemberWritesANoteOrALoggedCallWithATimelineRowThatNeverCarriesItsText() {
        Team team = team();

        JsonNode note = json(add(team.staffUser(), team.lead(), "note", "Prefers a morning shoot", key()), 201);
        JsonNode call = json(add(team.adminUser(), team.lead(), "call", "Rang: wants two cameras", key()), 201);

        assertThat(note.get("leadId").stringValue()).isEqualTo(team.lead().toString());
        assertThat(note.get("kind").stringValue()).isEqualTo("note");
        assertThat(note.get("body").stringValue()).isEqualTo("Prefers a morning shoot");
        assertThat(note.get("authorMembershipId").stringValue())
                .isEqualTo(team.staff().toString());
        assertThat(note.get("createdAt").stringValue()).endsWith("Z");
        assertThat(note.get("deletedAt").isNull()).isTrue();
        assertThat(note.get("deletedByMembershipId").isNull()).isTrue();
        assertThat(call.get("kind").stringValue()).isEqualTo("call");
        assertThat(call.get("authorMembershipId").stringValue())
                .isEqualTo(team.adminMembership().toString());

        JsonNode rows = timeline(team.staffUser(), team.lead()).get("items");
        assertThat(rows.size()).isEqualTo(2);
        assertThat(row(rows.get(0)))
                .isEqualTo(
                        "note|added|staff|" + team.adminMembership() + "|notes|" + id(call) + "|{\"kind\":\"call\"}");
        assertThat(row(rows.get(1)))
                .isEqualTo("note|added|staff|" + team.staff() + "|notes|" + id(note) + "|{\"kind\":\"note\"}");
    }

    @Test
    void notesAreListedNewestFirstByPagesWithADeletedOneAsATombstone() {
        Team team = team();
        UUID first = id(json(add(team.staffUser(), team.lead(), "note", "First", key()), 201));
        UUID second = id(json(add(team.staffUser(), team.lead(), "call", "Second", key()), 201));
        UUID third = id(json(add(team.adminUser(), team.lead(), "note", "Third", key()), 201));
        assertThat(delete(team.adminUser(), second, key())).hasStatus(204);

        JsonNode page = json(get(team.staffUser(), "/api/v1/leads/" + team.lead() + "/notes?limit=2"), 200);

        assertThat(ids(page)).containsExactly(third, second);
        JsonNode tombstone = page.get("items").get(1);
        assertThat(tombstone.get("kind").stringValue()).isEqualTo("call");
        assertThat(tombstone.get("body").isNull()).as("its text is gone").isTrue();
        assertThat(tombstone.get("deletedAt").stringValue()).endsWith("Z");
        assertThat(tombstone.get("deletedByMembershipId").stringValue())
                .isEqualTo(team.adminMembership().toString());
        String cursor = page.get("nextCursor").stringValue();

        JsonNode last =
                json(get(team.staffUser(), "/api/v1/leads/" + team.lead() + "/notes?limit=2&cursor=" + cursor), 200);
        assertThat(ids(last)).containsExactly(first);
        assertThat(last.get("nextCursor").isNull()).isTrue();

        JsonNode all = json(get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/notes"), 200);
        assertThat(ids(all)).as("50 by default").containsExactly(third, second, first);
        JsonNode none = json(get(team.adminUser(), "/api/v1/leads/" + team.colleaguesLead() + "/notes"), 200);
        assertThat(none.get("items").isEmpty()).isTrue();
        assertThat(none.get("nextCursor").isNull()).isTrue();

        for (String bad : List.of("?limit=0", "?limit=101", "?cursor=nonsense", "?cursor=" + cursor + "x")) {
            assertThat(get(team.adminUser(), "/api/v1/leads/" + team.lead() + "/notes" + bad))
                    .as(bad)
                    .hasStatus(400);
        }
        assertThat(code(get(team.adminUser(), "/api/v1/leads/" + team.colleaguesLead() + "/notes?cursor=" + cursor)))
                .as("another lead's cursor")
                .isEqualTo(InboxCursor.INVALID);
    }

    @Test
    void aNoteIsDeletedByItsAuthorOrAnAdminOnceWithATimelineRow() {
        Team team = team();
        UUID staffs = id(json(add(team.staffUser(), team.lead(), "call", "Rang twice", key()), 201));
        UUID admins = id(json(add(team.adminUser(), team.lead(), "note", "Discount asked", key()), 201));
        UUID another = id(json(add(team.staffUser(), team.lead(), "note", "Another", key()), 201));

        MvcTestResult notAuthor = delete(team.staffUser(), admins, key());
        assertThat(notAuthor).hasStatus(403);
        assertThat(code(notAuthor)).isEqualTo("not_note_author");
        assertThat(noteBody(admins)).isEqualTo("Discount asked");

        assertThat(delete(team.staffUser(), staffs, key())).hasStatus(204);
        assertThat(delete(team.adminUser(), another, key()))
                .as("an admin, any note")
                .hasStatus(204);

        assertThat(noteBody(staffs)).isEqualTo("null");
        assertThat(deletedBy(staffs)).isEqualTo(team.staff());
        assertThat(deletedBy(another)).isEqualTo(team.adminMembership());
        JsonNode deleted = timeline(team.adminUser(), team.lead()).get("items").get(1);
        assertThat(row(deleted))
                .isEqualTo("note|deleted|staff|" + team.staff() + "|notes|" + staffs + "|{\"kind\":\"call\"}");

        long rows = rowCount(team.lead());
        assertThat(delete(team.adminUser(), staffs, key()))
                .as("already deleted: done, and nothing changes")
                .hasStatus(204);
        assertThat(rowCount(team.lead())).isEqualTo(rows);
        assertThat(deletedBy(staffs)).isEqualTo(team.staff());
    }

    // Refusals

    @Test
    void writeRefusalsAnswerWithTheirCodeInOrderAndKeepNoKey() {
        Team team = team();
        String path = "/api/v1/leads/" + team.lead() + "/notes";

        for (String body : List.of(
                "{\"body\": \"x\"}",
                "{\"kind\": \"note\"}",
                "{\"kind\": \"email\", \"body\": \"x\"}",
                "{\"kind\": \"note\", \"body\": \"\"}",
                "{\"kind\": \"note\", \"body\": \" \\n\\t \"}",
                "{\"kind\": \"note\", \"body\": \"a\\u0000b\"}",
                body("note", "x".repeat(4001)))) {
            assertThat(code(post(team.staffUser(), path, body, null))).as(body).isEqualTo("validation_failed");
        }
        assertThat(code(post(team.staffUser(), path, body("note", "x"), null))).isEqualTo("idempotency_key_required");

        assertThat(json(add(team.staffUser(), team.lead(), "note", "😀".repeat(4000), key()), 201)
                        .get("body")
                        .stringValue())
                .as("4000 characters, not UTF-16 units")
                .hasSize(8000);

        String key = key();
        assertThat(add(team.staffUser(), UUID.randomUUID(), "note", "x", key)).hasStatus(404);
        assertThat(keyCount(team, key)).isZero();
        assertThat(code(post(team.staffUser(), "/api/v1/notes/" + UUID.randomUUID() + "/delete", "{}", null)))
                .isEqualTo("idempotency_key_required");
    }

    @Test
    void P21_aRepeatedWriteOrDeletionAnswersAsBeforeAndChangesNothingAgain() {
        Team team = team();
        String key = key();

        JsonNode first = json(add(team.staffUser(), team.lead(), "note", "Once", key), 201);
        JsonNode again = json(add(team.staffUser(), team.lead(), "note", "Once", key), 200);

        assertThat(again).isEqualTo(first);
        assertThat(noteCount(team.lead())).isOne();
        assertThat(code(add(team.staffUser(), team.lead(), "note", "Twice", key)))
                .as("the same key with another request")
                .isEqualTo("idempotency_key_reused");
        assertThat(code(add(team.staffUser(), team.lead(), "call", "Once", key)))
                .isEqualTo("idempotency_key_reused");

        String deletion = key();
        assertThat(delete(team.staffUser(), id(first), deletion)).hasStatus(204);
        long rows = rowCount(team.lead());
        assertThat(delete(team.staffUser(), id(first), deletion)).hasStatus(204);
        assertThat(rowCount(team.lead())).isEqualTo(rows);
        UUID other = id(json(add(team.staffUser(), team.lead(), "note", "Other", key()), 201));
        assertThat(code(delete(team.staffUser(), other, deletion)))
                .as("the same key for another note")
                .isEqualTo("idempotency_key_reused");
        assertThat(noteBody(other)).isEqualTo("Other");
    }

    // Who may do it to which lead

    @Test
    void P9_anotherBusinesssLeadAndNoteAreTheSame404AsMissingOnes() {
        Team team = team();
        Team other = team();
        UUID foreign = id(json(add(other.adminUser(), other.lead(), "note", "Theirs", key()), 201));

        assertThat(answers(team, other.lead(), foreign)).isEqualTo(answers(team, UUID.randomUUID(), UUID.randomUUID()));
        assertThat(noteBody(foreign)).isEqualTo("Theirs");
        assertThat(noteCount(other.lead())).isOne();
    }

    @Test
    void P11_aStaffMemberSeesAndWritesOnlyTheNotesOfTheirOwnLeads() {
        Team team = team();
        UUID colleagues = id(json(add(team.colleagueUser(), team.colleaguesLead(), "note", "Mine", key()), 201));

        assertThat(get(team.staffUser(), "/api/v1/leads/" + team.colleaguesLead() + "/notes"))
                .hasStatus(404);
        assertThat(add(team.staffUser(), team.colleaguesLead(), "note", "x", key()))
                .hasStatus(404);
        assertThat(delete(team.staffUser(), colleagues, key())).hasStatus(404);
        assertThat(noteBody(colleagues)).isEqualTo("Mine");
        assertThat(noteCount(team.colleaguesLead())).isOne();

        // A reassignment takes the notes with the lead.
        json(
                post(
                        team.adminUser(),
                        "/api/v1/leads/" + team.colleaguesLead() + "/reassign",
                        "{\"membershipId\": \"" + team.staff() + "\", \"reason\": \"workload\"}",
                        key()),
                200);
        assertThat(ids(json(get(team.staffUser(), "/api/v1/leads/" + team.colleaguesLead() + "/notes"), 200)))
                .containsExactly(colleagues);
        assertThat(code(delete(team.staffUser(), colleagues, key())))
                .as("still another author's")
                .isEqualTo("not_note_author");
    }

    @Test
    void aDeletedLeadsNotesAre404WithIt() {
        Team team = team();
        UUID note = id(json(add(team.staffUser(), team.lead(), "note", "Kept", key()), 201));
        assertThat(post(
                        team.adminUser(),
                        "/api/v1/leads/" + team.lead() + "/delete",
                        "{\"reason\": \"duplicate_lead\"}",
                        key()))
                .hasStatus(204);

        for (UUID user : List.of(team.adminUser(), team.staffUser())) {
            assertThat(get(user, "/api/v1/leads/" + team.lead() + "/notes")).hasStatus(404);
            assertThat(add(user, team.lead(), "note", "x", key())).hasStatus(404);
            assertThat(delete(user, note, key())).hasStatus(404);
        }
        assertThat(noteBody(note)).as("kept, as the lead is").isEqualTo("Kept");
    }

    @Test
    void logsCarryIdsAndCodesButNeverANotesTextOrTheKey(CapturedOutput output) {
        Team team = team();
        String text = "Client's budget is 4,20,000 and their cousin's number is 98765 43210";
        String key = "secret-key-" + UUID.randomUUID();

        UUID note = id(json(add(team.staffUser(), team.lead(), "call", text, key), 201));
        json(add(team.staffUser(), team.lead(), "call", text, key), 200);
        assertThat(delete(team.adminUser(), note, key())).hasStatus(204);

        assertThat(output.getAll())
                .contains("note.added note_id=" + note)
                .contains("note.deleted note_id=" + note)
                .doesNotContain("budget is")
                .doesNotContain("98765")
                .doesNotContain(key);
    }

    // Helpers

    /** status|body of listing, writing and deleting, the request ID fixed so bodies compare. */
    private List<String> answers(Team team, UUID lead, UUID note) {
        List<String> answers = new ArrayList<>();
        for (MvcTestResult result : List.of(
                get(team.adminUser(), "/api/v1/leads/" + lead + "/notes"),
                add(team.adminUser(), lead, "note", "x", key()),
                delete(team.adminUser(), note, key()))) {
            answers.add(result.getResponse().getStatus() + "|" + body(result));
        }
        return answers;
    }

    /** type|summary|actor type|actor|ref table|ref ID|data of a timeline row. */
    private static String row(JsonNode row) {
        return row.get("type").stringValue() + "|" + row.get("summary").stringValue() + "|"
                + row.get("actorType").stringValue() + "|"
                + row.get("actorMembershipId").stringValue() + "|"
                + row.get("refTable").stringValue() + "|" + row.get("refId").stringValue() + "|"
                + row.get("data");
    }

    private static List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(id(item)));
        return ids;
    }

    private static UUID id(JsonNode node) {
        return UUID.fromString(node.get("id").stringValue());
    }

    /** The note's text as stored, or "null" once cleared. */
    private String noteBody(UUID note) {
        return admin.sql("select coalesce(body, 'null') from northstar.notes where id = :id")
                .param("id", note)
                .query(String.class)
                .single();
    }

    private UUID deletedBy(UUID note) {
        return admin.sql("select deleted_by_membership_id from northstar.notes where id = :id")
                .param("id", note)
                .query(UUID.class)
                .single();
    }

    private long noteCount(UUID lead) {
        return admin.sql("select count(*) from northstar.notes where lead_id = :lead")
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

    private static String body(String kind, String text) {
        ObjectNode body = JSON.createObjectNode();
        body.put("kind", kind);
        body.put("body", text);
        return body.toString();
    }

    private MvcTestResult add(UUID user, UUID lead, String kind, String text, String key) {
        return post(user, "/api/v1/leads/" + lead + "/notes", body(kind, text), key);
    }

    private MvcTestResult delete(UUID user, UUID note, String key) {
        return post(user, "/api/v1/notes/" + note + "/delete", "{}", key);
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
        return "lead-notes-" + UUID.randomUUID();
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
