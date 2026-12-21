package com.northstar.scheduling.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.tenancy.MissingTenantContextException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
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

/**
 * Members' skills (step 6.1b; workflow-spec.md section 5, Skills, leave and working hours) through the real login path,
 * against Postgres with RLS on: an admin sets the whole list, trimmed and named once ignoring case; every member reads
 * their own and only admins another's (P11); each change audited once; the Idempotency-Key (P21); another business's
 * member, or one not active, is a 404 (P9); nothing without a tenant context or a login (P10); and no skill in a log.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class StaffSkillsApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final StaffSkills skills;
    private final TestData data;
    private final JdbcClient admin;

    StaffSkillsApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired StaffSkills skills,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.skills = skills;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void anAdminSetsAMembersSkillsTrimmedInOrderIgnoringCaseAndEachChangeIsAuditedOnce(CapturedOutput output) {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);

        assertThat(answer(get(owner.userId(), member), 200)).isEmpty();
        assertThat(answer(put(owner.userId(), member, body("  Drone pilot ", "editing", "Colour grading"), key()), 200))
                .containsExactly("Colour grading", "Drone pilot", "editing");
        assertThat(stored(member)).containsExactlyInAnyOrder("Drone pilot", "editing", "Colour grading");
        assertThat(answer(get(owner.userId(), member), 200))
                .containsExactly("Colour grading", "Drone pilot", "editing");

        assertThat(answer(put(owner.userId(), member, body("editing", "Drone pilot", "Colour grading"), key()), 200))
                .hasSize(3);
        assertThat(audit(owner))
                .as("the same list in another order changes nothing")
                .hasSize(1);

        assertThat(answer(put(owner.userId(), member, body("Editing", "Lighting"), key()), 200))
                .as("a skill's case is kept as typed")
                .containsExactly("Editing", "Lighting");
        assertThat(answer(put(owner.userId(), member, body(), key()), 200)).isEmpty();
        assertThat(stored(member)).isEmpty();
        assertThat(audit(owner)).containsExactly(member.toString(), member.toString(), member.toString());
        assertThat(output.getOut())
                .contains("member.skills_changed membership_id=" + member)
                .doesNotContain("Drone pilot")
                .doesNotContain("Lighting");
    }

    @Test
    void aListThatBreaksARuleIsRefusedAndChangesNothing() {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        answer(put(owner.userId(), member, body("Drone"), key()), 200);

        List<String> twentyOne =
                IntStream.rangeClosed(1, 21).mapToObj(n -> "Skill " + n).toList();
        for (String body : List.of(
                "{}",
                "{\"skills\": null}",
                "{\"skills\": [null]}",
                body("Drone", "  "),
                body(""),
                body("Drone", "drone"),
                body("Drone", " DRONE "),
                body("x".repeat(51)),
                body("Line\\nbreak"),
                body(twentyOne.toArray(String[]::new)))) {
            MvcTestResult refused = put(owner.userId(), member, body, key());
            assertThat(refused).as(body).hasStatus(400);
            assertThat(code(refused)).as(body).isEqualTo("validation_failed");
        }
        MvcTestResult extra = put(owner.userId(), member, "{\"skills\": [\"Drone\"], \"membershipId\": \"x\"}", key());
        assertThat(extra).hasStatus(400);
        assertThat(code(extra)).isEqualTo("malformed_request");

        assertThat(stored(member)).containsExactly("Drone");
        assertThat(audit(owner)).hasSize(1);
        assertThat(keys(owner)).as("a refused request keeps no key").isOne();

        List<String> twenty = new ArrayList<>(twentyOne.subList(0, 20));
        twenty.set(0, "x".repeat(50));
        assertThat(answer(put(owner.userId(), member, body(twenty.toArray(String[]::new)), key()), 200))
                .as("twenty skills of fifty characters are allowed")
                .hasSize(20);
    }

    @Test
    void P21_itNeedsAKeyAndARepeatChangesNothingAgain() {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        assertThat(code(put(owner.userId(), member, body("Drone"), null))).isEqualTo("idempotency_key_required");
        assertThat(code(put(owner.userId(), member, body("Drone"), "not a key")))
                .isEqualTo("idempotency_key_invalid");
        assertThat(stored(member)).isEmpty();

        String key = key();
        answer(put(owner.userId(), member, body("Drone", "Editing"), key), 200);
        assertThat(answer(put(owner.userId(), member, body(" Editing ", "Drone"), key), 200))
                .as("the same list in another order, or with spaces around a skill, is the same request")
                .containsExactly("Drone", "Editing");
        assertThat(audit(owner)).hasSize(1);
        MvcTestResult recased = put(owner.userId(), member, body("editing", "Drone"), key);
        assertThat(recased).hasStatus(422);
        assertThat(code(recased)).as("a skill's case is part of the request").isEqualTo("idempotency_key_reused");

        MvcTestResult reused = put(owner.userId(), member, body("Lighting"), key);
        assertThat(reused).hasStatus(422);
        assertThat(code(reused)).isEqualTo("idempotency_key_reused");
        MvcTestResult otherMember = put(owner.userId(), staff(owner), body("Drone", "Editing"), key);
        assertThat(otherMember).hasStatus(422);
        assertThat(code(otherMember)).as("the member is part of the request").isEqualTo("idempotency_key_reused");

        answer(put(owner.userId(), member, body("Lighting"), key()), 200);
        assertThat(answer(put(owner.userId(), member, body("Drone", "Editing"), key), 200))
                .as("a late retry never undoes the newer change, and says how it is now")
                .containsExactly("Lighting");
        assertThat(audit(owner)).hasSize(2);
    }

    @Test
    void P21_theSameRequestTwiceAtOnceIsOneChange() throws Exception {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        String key = key();
        CyclicBarrier together = new CyclicBarrier(2);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            List<Future<MvcTestResult>> answers = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                answers.add(threads.submit(() -> {
                    together.await(10, TimeUnit.SECONDS);
                    return put(owner.userId(), member, body("Drone", "Editing"), key);
                }));
            }
            for (Future<MvcTestResult> each : answers) {
                assertThat(answer(each.get(30, TimeUnit.SECONDS), 200)).containsExactly("Drone", "Editing");
            }
        } finally {
            threads.shutdownNow();
        }
        assertThat(stored(member)).hasSize(2);
        assertThat(audit(owner)).hasSize(1);
        assertThat(keys(owner)).isOne();
    }

    @Test
    void P11_staffReadTheirOwnSkillsOnlyAndSetNone() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleague = staff(owner);
        answer(put(owner.userId(), staff, body("Drone"), key()), 200);
        answer(put(owner.userId(), colleague, body("Editing"), key()), 200);

        assertThat(answer(own(staffUser), 200)).containsExactly("Drone");
        assertThat(answer(own(owner.userId()), 200))
                .as("an admin has skills too")
                .isEmpty();
        for (UUID whose : List.of(staff, colleague)) {
            MvcTestResult refused = get(staffUser, whose);
            assertThat(refused).hasStatus(403);
            assertThat(code(refused)).isEqualTo("admin_only");
        }
        for (String key : new String[] {null, "not a key", key()}) {
            MvcTestResult refused = put(staffUser, staff, body("Drone", "Editing"), key);
            assertThat(refused).hasStatus(403);
            assertThat(code(refused)).isEqualTo("admin_only");
        }
        assertThat(stored(staff)).containsExactly("Drone");
        assertThat(audit(owner)).hasSize(2);
    }

    @Test
    void P9_anotherBusinesssMemberOrOneNotActiveIsNotFound() {
        TestData.Member mine = data.member("admin");
        TestData.Member theirs = data.member("admin");
        UUID theirStaff = staff(theirs);
        answer(put(theirs.userId(), theirStaff, body("Drone"), key()), 200);
        UUID deactivated = data.membership(mine.tenantId(), data.user(), "staff", "deactivated");
        UUID invited = data.membership(mine.tenantId(), data.user(), "staff", "invited");

        for (UUID member : List.of(theirStaff, theirs.membershipId(), deactivated, invited, UUID.randomUUID())) {
            MvcTestResult read = get(mine.userId(), member);
            assertThat(read).as(member.toString()).hasStatus(404);
            assertThat(code(read)).isEqualTo("not_found");
            MvcTestResult write = put(mine.userId(), member, body("Lighting"), key());
            assertThat(write).as(member.toString()).hasStatus(404);
            assertThat(code(write)).isEqualTo("not_found");
        }
        assertThat(stored(theirStaff)).containsExactly("Drone");
        assertThat(stored(deactivated)).isEmpty();
        assertThat(audit(mine)).isEmpty();
        assertThat(keys(mine)).as("a request that found no member keeps no key").isZero();

        String key = key();
        UUID myStaff = staff(mine);
        answer(put(theirs.userId(), theirStaff, body("Editing"), key), 200);
        assertThat(answer(put(mine.userId(), myStaff, body("Lighting"), key), 200))
                .as("the same key in another business is another request")
                .containsExactly("Lighting");
    }

    @Test
    void P10_itNeedsATenantContextAndALogin() {
        TestData.Member owner = data.member("admin");
        assertThatThrownBy(skills::own).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> skills.set(owner.membershipId(), List.of("Drone"), key()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThat(mvc.put()
                        .uri("/api/v1/members/{id}/skills", owner.membershipId())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Drone"))
                        .exchange())
                .hasStatus(401);
        assertThat(mvc.get().uri("/api/v1/me/skills").exchange()).hasStatus(401);
        assertThat(stored(owner.membershipId())).isEmpty();
    }

    // Fixtures

    private UUID staff(TestData.Member owner) {
        return data.membership(owner.tenantId(), data.user(), "staff", "active");
    }

    private static String body(String... skills) {
        StringBuilder body = new StringBuilder("{\"skills\": [");
        for (int i = 0; i < skills.length; i++) {
            if (i > 0) body.append(", ");
            body.append('"').append(skills[i]).append('"');
        }
        return body.append("]}").toString();
    }

    private MvcTestResult get(UUID user, UUID member) {
        return mvc.get()
                .uri("/api/v1/members/{id}/skills", member)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .exchange();
    }

    private MvcTestResult own(UUID user) {
        return mvc.get()
                .uri("/api/v1/me/skills")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .exchange();
    }

    private MvcTestResult put(UUID user, UUID member, String body, String idempotencyKey) {
        var put = mvc.put()
                .uri("/api/v1/members/{id}/skills", member)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) put = put.header("Idempotency-Key", idempotencyKey);
        return put.exchange();
    }

    private List<String> stored(UUID member) {
        return admin.sql("select skill from northstar.staff_skills where membership_id = :m")
                .param("m", member)
                .query(String.class)
                .list();
    }

    /** The target of each of the business's skills audit entries, oldest first. */
    private List<String> audit(TestData.Member member) {
        return admin.sql("""
                        select target_id::text from northstar.audit_log
                        where tenant_id = :t and action = 'member.skills_changed' and target_table = 'memberships'
                        order by created_at""").param("t", member.tenantId()).query(String.class).list();
    }

    private int keys(TestData.Member member) {
        return admin.sql("""
                        select count(*) from northstar.request_keys
                        where tenant_id = :t and operation = 'member.skills_set'""").param("t", member.tenantId()).query(Integer.class).single();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /** The answer's skills, after checking the status and the shape. */
    private static List<String> answer(MvcTestResult result, int status) {
        assertThat(result).as(body(result)).hasStatus(status);
        JsonNode answer = JSON.readTree(body(result));
        assertThat(answer.propertyNames()).containsExactly("membershipId", "skills");
        List<String> skills = new ArrayList<>();
        answer.get("skills").forEach(each -> skills.add(each.stringValue()));
        return skills;
    }

    private static String code(MvcTestResult result) {
        return JSON.readTree(body(result)).get("code").stringValue();
    }

    private static String body(MvcTestResult result) {
        try {
            return result.getMvcResult().getResponse().getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
