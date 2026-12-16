package com.northstar.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The FAQ's API (step 4.3a; workflow-spec.md section 11) through the real login path, against Postgres with RLS on:
 * admins only (P11), the limits, deactivating instead of deleting, the Idempotency-Key on both writes (P21), another
 * business's entry a 404 (P9), and no text in the audit log or the logs.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class FaqEndpointsTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PATH = "/api/v1/faq-entries";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final TestData data;
    private final JdbcClient admin;

    FaqEndpointsTests(@Autowired MockMvcTester mvc, @Autowired TestTokens tokens, @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void anAdminAddsEditsDeactivatesAndReactivatesAnEntry(CapturedOutput output) {
        TestData.Member owner = data.member("admin");
        UUID second = data.user();
        UUID secondMembership = data.membership(owner.tenantId(), second, "admin", "active");
        String key = key();

        JsonNode entry = json(create(owner.userId(), "Zebra question?", " Giraffe answer.\nLine two ", key), 201);

        UUID id = id(entry);
        assertThat(entry.propertyNames())
                .containsExactlyInAnyOrder(
                        "id", "question", "answer", "isActive", "updatedByMembershipId", "createdAt", "updatedAt");
        assertThat(entry.get("question").stringValue()).isEqualTo("Zebra question?");
        assertThat(entry.get("answer").stringValue()).as("kept as sent").isEqualTo(" Giraffe answer.\nLine two ");
        assertThat(entry.get("isActive").booleanValue()).isTrue();
        assertThat(entry.get("updatedByMembershipId").stringValue())
                .isEqualTo(owner.membershipId().toString());
        assertThat(entry.get("createdAt").stringValue()).endsWith("Z");

        JsonNode edited = json(update(second, id, "Zebra question?", "Okapi answer", true, key()), 200);
        assertThat(edited.get("answer").stringValue()).isEqualTo("Okapi answer");
        assertThat(edited.get("updatedByMembershipId").stringValue()).isEqualTo(secondMembership.toString());
        assertThat(edited.get("createdAt")).isEqualTo(entry.get("createdAt"));
        assertThat(edited.get("updatedAt")).isNotEqualTo(entry.get("updatedAt"));

        JsonNode same = json(update(owner.userId(), id, "Zebra question?", "Okapi answer", true, key()), 200);
        assertThat(same).as("an update that changes nothing writes nothing").isEqualTo(edited);

        JsonNode off = json(update(owner.userId(), id, "Zebra question?", "Okapi answer", false, key()), 200);
        assertThat(off.get("isActive").booleanValue()).isFalse();
        assertThat(list(owner.userId()))
                .as("an inactive entry is kept and listed")
                .containsExactly(off);
        JsonNode on = json(update(owner.userId(), id, "Zebra question?", "Lemur answer", true, key()), 200);
        assertThat(on.get("isActive").booleanValue()).isTrue();

        assertThat(audit(owner.tenantId()))
                .as("IDs and codes only")
                .containsExactlyInAnyOrder(
                        "faq_entry.created faq_entries " + id + " -",
                        "faq_entry.updated faq_entries " + id + " -",
                        "faq_entry.deactivated faq_entries " + id + " -",
                        "faq_entry.updated faq_entries " + id + " -",
                        "faq_entry.reactivated faq_entries " + id + " -");
        assertThat(output.getOut())
                .contains("faq.entry_created faq_entry_id=" + id, "faq.entry_saved faq_entry_id=" + id)
                .doesNotContain("Zebra", "Giraffe", "Okapi", "Lemur", key);
    }

    @Test
    void entriesAreListedOldestFirst() {
        UUID owner = data.member("admin").userId();
        assertThat(list(owner)).as("Northstar ships none").isEmpty();
        UUID first = id(json(create(owner, "One", "1", key()), 201));
        UUID second = id(json(create(owner, "Two", "2", key()), 201));
        UUID third = id(json(create(owner, "Three", "3", key()), 201));
        json(update(owner, first, "One", "1", false, key()), 200);

        assertThat(list(owner)).extracting(FaqEndpointsTests::id).containsExactly(first, second, third);
    }

    @Test
    void theTextsLimitsAreCountedInCharacters() {
        UUID owner = data.member("admin").userId();
        String camera = "🎥"; // one character, two UTF-16 units

        JsonNode longest = json(create(owner, camera.repeat(300), camera.repeat(1_000), key()), 201);
        assertThat(longest.get("answer").stringValue()).isEqualTo(camera.repeat(1_000));

        List<String[]> refused = List.of(
                new String[] {"", "a"},
                new String[] {" \n\t", "a"},
                new String[] {"q", ""},
                new String[] {"q", "  "},
                new String[] {"q".repeat(301), "a"},
                new String[] {camera.repeat(301), "a"},
                new String[] {"q", "a".repeat(1_001)},
                new String[] {"q\u0000", "a"},
                new String[] {"q", "a\u0000"},
                new String[] {null, "a"},
                new String[] {"q", null});
        for (String[] text : refused) {
            assertCode(create(owner, text[0], text[1], key()), 400, "validation_failed");
            assertCode(update(owner, id(longest), text[0], text[1], true, key()), 400, "validation_failed");
        }
        for (String body : List.of(
                "{\"question\": \"q\", \"answer\": \"a\"}",
                "{\"question\": \"q\", \"answer\": \"a\", \"isActive\": null}",
                "{\"question\": \"q\", \"answer\": \"a\", \"isActive\": true, \"tenantId\": \"" + UUID.randomUUID()
                        + "\"}")) {
            assertThat(call(HttpMethod.PUT, PATH + "/" + id(longest), owner, key(), body))
                    .as(body)
                    .hasStatus(400);
        }
        assertThat(list(owner)).containsExactly(longest);
    }

    @Test
    void atMost50EntriesAreActiveAndInactiveOnesAreNotCounted() {
        TestData.Member owner = data.member("admin");
        data.member("admin"); // another business, whose entries never count here
        seedActive(owner, 49);
        UUID last = id(json(create(owner.userId(), "The fiftieth", "a", key()), 201));
        String refusedKey = key();

        assertCode(create(owner.userId(), "One more", "a", refusedKey), 409, "faq_limit_reached");
        json(update(owner.userId(), last, "The fiftieth, edited", "a", true, key()), 200);
        json(update(owner.userId(), last, "The fiftieth, edited", "a", false, key()), 200);
        json(create(owner.userId(), "One more", "a", refusedKey), 201); // the refused write kept no key
        assertCode(update(owner.userId(), last, "The fiftieth, edited", "a", true, key()), 409, "faq_limit_reached");
        json(update(owner.userId(), last, "Edited while inactive", "a", false, key()), 200);

        assertThat(active(owner.tenantId())).isEqualTo(50);
        assertThat(list(owner.userId())).hasSize(51);
    }

    @Test
    void adminsSavingAtOnceCannotPassTheLimit() throws Exception {
        TestData.Member owner = data.member("admin");
        seedActive(owner, 49);
        UUID other = data.user();
        data.membership(owner.tenantId(), other, "admin", "active");
        int requests = 4;
        CyclicBarrier together = new CyclicBarrier(requests);
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Future<Integer>> answers = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                UUID user = i % 2 == 0 ? owner.userId() : other;
                String question = "Together " + i;
                answers.add(pool.submit(() -> {
                    together.await(30, TimeUnit.SECONDS);
                    return create(user, question, "a", key()).getResponse().getStatus();
                }));
            }
            for (Future<Integer> answer : answers) statuses.add(answer.get(60, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409);
        assertThat(active(owner.tenantId())).isEqualTo(50);
    }

    @Test
    void P21_aRepeatedCreateAddsOneEntry() {
        TestData.Member owner = data.member("admin");
        UUID second = data.user();
        data.membership(owner.tenantId(), second, "admin", "active");
        String key = key();

        JsonNode first = json(create(owner.userId(), "Question", "Answer", key), 201);
        JsonNode again = json(create(owner.userId(), "Question", "Answer", key), 200);

        assertThat(again).isEqualTo(first);
        assertThat(list(owner.userId())).containsExactly(first);
        assertCode(create(owner.userId(), "Question", "Another", key), 422, "idempotency_key_reused");
        assertCode(create(owner.userId(), "QuestionA", "nswer", key), 422, "idempotency_key_reused");
        assertCode(create(owner.userId(), "Question", "Answer", null), 400, "idempotency_key_required");
        assertCode(create(owner.userId(), "Question", "Answer", "has space"), 400, "idempotency_key_invalid");
        JsonNode theirs = json(create(second, "Question", "Answer", key), 201);
        assertThat(id(theirs)).as("another admin's key is their own").isNotEqualTo(id(first));
    }

    @Test
    void P21_aLateUpdateRetryNeverOverwritesANewerEdit() {
        TestData.Member owner = data.member("admin");
        UUID user = owner.userId();
        UUID id = id(json(create(user, "Question", "Answer", key()), 201));
        String key = key();
        json(update(user, id, "Question", "First edit", true, key), 200);
        JsonNode newer = json(update(user, id, "Question", "Second edit", false, key()), 200);
        int audited = audit(owner.tenantId()).size();

        assertThat(json(update(user, id, "Question", "First edit", true, key), 200))
                .as("the entry as it is now")
                .isEqualTo(newer);
        assertThat(audit(owner.tenantId())).hasSize(audited);
        assertCode(update(user, id, "Question", "First edit", false, key), 422, "idempotency_key_reused");
        assertCode(update(user, id, "Question", "First edit", true, null), 400, "idempotency_key_required");
    }

    @Test
    void P11_staffAreRefusedEverywhereBeforeTheKeyIsLookedAt() {
        TestData.Member owner = data.member("admin");
        UUID staff = data.user();
        data.membership(owner.tenantId(), staff, "staff", "active");
        JsonNode entry = json(create(owner.userId(), "Question", "Answer", key()), 201);

        for (MvcTestResult attempt : List.of(
                call(HttpMethod.GET, PATH, staff, null, null),
                create(staff, "Mine", "a", null),
                create(staff, "Mine", "a", key()),
                update(staff, id(entry), "Mine", "a", false, null),
                update(staff, id(entry), "Mine", "a", false, key()),
                update(staff, UUID.randomUUID(), "Mine", "a", false, key()))) {
            assertCode(attempt, 403, "admin_only");
        }
        assertThat(list(owner.userId())).containsExactly(entry);
        assertThat(mvc.get().uri(PATH).exchange()).as("no token").hasStatus(401);
    }

    @Test
    void P9_anotherBusinessesEntryIsA404AndNeverListed() {
        TestData.Member mine = data.member("admin");
        TestData.Member theirs = data.member("admin");
        JsonNode entry = json(create(theirs.userId(), "Their question", "Their answer", key()), 201);

        assertCode(update(mine.userId(), id(entry), "Mine now", "a", false, key()), 404, "not_found");
        assertCode(update(mine.userId(), UUID.randomUUID(), "Mine now", "a", false, key()), 404, "not_found");

        assertThat(list(mine.userId())).isEmpty();
        assertThat(list(theirs.userId())).containsExactly(entry);
        assertThat(admin.sql("select count(*) from northstar.request_keys where tenant_id = :t")
                        .param("t", mine.tenantId())
                        .query(Long.class)
                        .single())
                .as("a write that found nothing keeps no key")
                .isZero();
        assertThat(audit(mine.tenantId())).isEmpty();
    }

    @Test
    void thereIsNoDelete() {
        UUID owner = data.member("admin").userId();
        JsonNode entry = json(create(owner, "Question", "Answer", key()), 201);

        assertThat(call(HttpMethod.DELETE, PATH + "/" + id(entry), owner, key(), null))
                .hasStatus(405);
        assertThat(list(owner)).containsExactly(entry);
    }

    // Helpers.

    private void seedActive(TestData.Member owner, int count) {
        admin.sql("""
                        insert into northstar.faq_entries (tenant_id, question, answer, updated_by_membership_id)
                        select :t, 'Question ' || n, 'Answer', :m from generate_series(1, :n) n""")
                .param("t", owner.tenantId())
                .param("m", owner.membershipId())
                .param("n", count)
                .update();
    }

    private long active(UUID tenant) {
        return admin.sql("select count(*) from northstar.faq_entries where tenant_id = :t and is_active")
                .param("t", tenant)
                .query(Long.class)
                .single();
    }

    private List<String> audit(UUID tenant) {
        return admin.sql("""
                        select action || ' ' || target_table || ' ' || target_id || ' ' || coalesce(metadata::text, '-')
                        from northstar.audit_log where tenant_id = :t and action like 'faq%'""").param("t", tenant).query(String.class).list();
    }

    private List<JsonNode> list(UUID user) {
        List<JsonNode> items = new ArrayList<>();
        json(call(HttpMethod.GET, PATH, user, null, null), 200).get("items").forEach(items::add);
        return items;
    }

    private MvcTestResult create(UUID user, String question, String answer, String key) {
        return call(HttpMethod.POST, PATH, user, key, body(question, answer).toString());
    }

    private MvcTestResult update(UUID user, UUID id, String question, String answer, boolean active, String key) {
        return call(
                HttpMethod.PUT,
                PATH + "/" + id,
                user,
                key,
                body(question, answer).put("isActive", active).toString());
    }

    private static ObjectNode body(String question, String answer) {
        return JSON.createObjectNode().put("question", question).put("answer", answer);
    }

    private MvcTestResult call(HttpMethod method, String uri, UUID user, String key, String body) {
        var request = mvc.method(method).uri(uri).header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user));
        if (key != null) request = request.header("Idempotency-Key", key);
        if (body != null)
            request = request.contentType(MediaType.APPLICATION_JSON).content(body);
        return request.exchange();
    }

    private static String key() {
        return "faq-" + UUID.randomUUID();
    }

    private static UUID id(JsonNode entry) {
        return UUID.fromString(entry.get("id").stringValue());
    }

    private static JsonNode json(MvcTestResult result, int status) {
        assertThat(result).hasStatus(status);
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private static void assertCode(MvcTestResult result, int status, String code) {
        assertThat(json(result, status).get("code").stringValue()).isEqualTo(code);
    }
}
