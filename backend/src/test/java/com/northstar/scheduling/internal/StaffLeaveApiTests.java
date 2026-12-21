package com.northstar.scheduling.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.tenancy.MissingTenantContextException;
import java.time.LocalDate;
import java.time.ZoneId;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Members' leave (step 6.1b; workflow-spec.md section 5, Skills, leave and working hours) through the real login path,
 * against Postgres with RLS on: an admin marks a member on leave and cancels it; a leave ends today or later in the
 * business's timezone (P22), lasts at most 366 days and never overlaps another; every member lists their own, reason
 * included, and only admins everyone's (P11); each write takes the Idempotency-Key (P21) and is audited once; another
 * business's member or leave is a 404 (P9); nothing without a tenant context or a login (P10); and no reason in a log.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class StaffLeaveApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final StaffLeave leave;
    private final TestData data;
    private final JdbcClient admin;

    StaffLeaveApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired StaffLeave leave,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.leave = leave;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void anAdminMarksAMemberOnLeaveAndCancelsItEachAuditedOnce(CapturedOutput output) {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        LocalDate today = LocalDate.now(KOLKATA);

        JsonNode created = answer(
                create(owner.userId(), member, body(today.plusDays(3), today.plusDays(5), "Family wedding"), key()),
                201);
        UUID id = UUID.fromString(created.get("id").stringValue());
        assertThat(created.get("membershipId").stringValue()).isEqualTo(member.toString());
        assertThat(created.get("startsOn").stringValue())
                .isEqualTo(today.plusDays(3).toString());
        assertThat(created.get("endsOn").stringValue())
                .isEqualTo(today.plusDays(5).toString());
        assertThat(created.get("reason").stringValue()).isEqualTo("Family wedding");
        assertThat(created.get("createdBy").stringValue())
                .isEqualTo(owner.membershipId().toString());
        assertThat(created.get("cancelledAt").isNull()).isTrue();

        assertThat(ids(list(owner.userId(), "/api/v1/staff-leave"))).containsExactly(id);
        assertThat(ids(list(owner.userId(), "/api/v1/staff-leave?membershipId=" + member)))
                .containsExactly(id);
        assertThat(ids(list(owner.userId(), "/api/v1/staff-leave?membershipId=" + owner.membershipId())))
                .isEmpty();
        assertThat(ids(list(owner.userId(), "/api/v1/staff-leave?from=" + today.plusDays(6))))
                .as("a list holds the leave ending on or after from")
                .isEmpty();

        JsonNode cancelled = answer(cancel(owner.userId(), id, key()), 200);
        assertThat(cancelled.get("cancelledAt").isNull()).isFalse();
        assertThat(cancelled.get("cancelledBy").stringValue())
                .isEqualTo(owner.membershipId().toString());
        JsonNode again = answer(cancel(owner.userId(), id, key()), 200);
        assertThat(again.get("cancelledAt"))
                .as("cancelling it again changes nothing")
                .isEqualTo(cancelled.get("cancelledAt"));
        assertThat(ids(list(owner.userId(), "/api/v1/staff-leave")))
                .as("cancelled leave is still listed")
                .containsExactly(id);

        JsonNode readded =
                answer(create(owner.userId(), member, body(today.plusDays(4), today.plusDays(8), null), key()), 201);
        assertThat(readded.get("reason").isNull()).as("the reason is optional").isTrue();
        assertThat(audit(owner, StaffLeave.CREATED))
                .containsExactly(id.toString(), readded.get("id").stringValue());
        assertThat(audit(owner, StaffLeave.CANCELLED)).containsExactly(id.toString());
        assertThat(output.getOut())
                .contains("leave.created leave_id=" + id)
                .contains("leave.cancelled leave_id=" + id)
                .doesNotContain("Family wedding");
    }

    @Test
    void datesAndReasonsThatBreakARuleAreRefusedAndChangeNothing() {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        LocalDate today = LocalDate.now(KOLKATA);
        String start = "\"" + today.plusDays(1) + "\"";

        for (String body : List.of(
                "{}",
                "{\"startsOn\": " + start + "}",
                "{\"startsOn\": \"2099-1-01\", \"endsOn\": \"2099-01-02\"}",
                "{\"startsOn\": \"2099-02-30\", \"endsOn\": \"2099-03-02\"}",
                "{\"startsOn\": " + start + ", \"endsOn\": \"tomorrow\"}",
                "{\"startsOn\": " + start + ", \"endsOn\": " + start + ", \"reason\": \"  \"}",
                "{\"startsOn\": " + start + ", \"endsOn\": " + start + ", \"reason\": \"" + "x".repeat(201) + "\"}")) {
            MvcTestResult refused = create(owner.userId(), member, body, key());
            assertThat(refused).as(body).hasStatus(400);
            assertThat(code(refused)).as(body).isEqualTo("validation_failed");
        }
        MvcTestResult extra = create(
                owner.userId(),
                member,
                "{\"startsOn\": " + start + ", \"endsOn\": " + start + ", \"membershipId\": \"" + member + "\"}",
                key());
        assertThat(code(extra)).isEqualTo("malformed_request");

        MvcTestResult backwards =
                create(owner.userId(), member, body(today.plusDays(2), today.plusDays(1), null), key());
        assertThat(backwards).hasStatus(400);
        assertThat(code(backwards)).isEqualTo("leave_dates_invalid");
        MvcTestResult tooLong = create(owner.userId(), member, body(today, today.plusDays(366), null), key());
        assertThat(tooLong).hasStatus(400);
        assertThat(code(tooLong)).isEqualTo("leave_too_long");
        MvcTestResult past = create(owner.userId(), member, body(today.minusDays(5), today.minusDays(1), null), key());
        assertThat(past).hasStatus(422);
        assertThat(code(past)).isEqualTo("leave_in_past");
        assertThat(stored(member)).isZero();
        assertThat(audit(owner, StaffLeave.CREATED)).isEmpty();
        assertThat(keys(owner, "leave.create"))
                .as("a refused request keeps no key")
                .isZero();

        answer(create(owner.userId(), member, body(today.minusDays(3), today, "x".repeat(200)), key()), 201);
        answer(create(owner.userId(), member, body(today.plusDays(1), today.plusDays(366), null), key()), 201);
        assertThat(stored(member))
                .as("one that started earlier and ends today, and one of 366 days")
                .isEqualTo(2);
    }

    @Test
    void aLeaveNeverOverlapsAnotherOfTheMemberThatIsNotCancelled() {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        UUID colleague = staff(owner);
        LocalDate day = LocalDate.now(KOLKATA).plusDays(10);
        UUID first =
                UUID.fromString(answer(create(owner.userId(), member, body(day, day.plusDays(4), null), key()), 201)
                        .get("id")
                        .stringValue());

        for (LocalDate[] clash : new LocalDate[][] {
            {day.minusDays(2), day},
            {day.plusDays(4), day.plusDays(6)},
            {day.plusDays(1), day.plusDays(2)},
            {day.minusDays(1), day.plusDays(9)}
        }) {
            MvcTestResult refused = create(owner.userId(), member, body(clash[0], clash[1], null), key());
            assertThat(refused).as(clash[0] + " to " + clash[1]).hasStatus(409);
            assertThat(code(refused)).isEqualTo("leave_overlaps");
            assertThat(JSON.readTree(body(refused))
                            .get("details")
                            .get("leaveId")
                            .stringValue())
                    .isEqualTo(first.toString());
        }
        answer(create(owner.userId(), member, body(day.minusDays(2), day.minusDays(1), null), key()), 201);
        answer(create(owner.userId(), member, body(day.plusDays(5), day.plusDays(5), null), key()), 201);
        answer(create(owner.userId(), colleague, body(day, day.plusDays(4), null), key()), 201);

        answer(cancel(owner.userId(), first, key()), 200);
        answer(create(owner.userId(), member, body(day.plusDays(1), day.plusDays(2), null), key()), 201);
        assertThat(stored(member)).isEqualTo(4);
    }

    @Test
    void aLeaveThatHasEndedCannotBeCancelled() {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        LocalDate today = LocalDate.now(KOLKATA);
        UUID ended = storedLeave(owner, member, today.minusDays(4), today.minusDays(1));
        UUID longAgo = storedLeave(owner, member, today.minusDays(14), today.minusDays(10));

        MvcTestResult refused = cancel(owner.userId(), ended, key());
        assertThat(refused).hasStatus(409);
        assertThat(code(refused)).isEqualTo("leave_ended");
        assertThat(code(cancel(owner.userId(), longAgo, key()))).isEqualTo("leave_ended");
        assertThat(audit(owner, StaffLeave.CANCELLED)).isEmpty();
        assertThat(keys(owner, "leave.cancel")).isZero();

        UUID current = storedLeave(owner, staff(owner), today.minusDays(2), today);
        assertThat(answer(cancel(owner.userId(), current, key()), 200)
                        .get("cancelledAt")
                        .isNull())
                .as("a leave ending today can still be cancelled")
                .isFalse();
    }

    @Test
    void P22_todayIsTheBusinesssDay() {
        LocalDate kiritimati = LocalDate.now(ZoneId.of("Pacific/Kiritimati"));
        LocalDate pagoPago = LocalDate.now(ZoneId.of("Pacific/Pago_Pago"));
        assertThat(pagoPago).as("UTC+14 and UTC-11 are never on the same day").isBefore(kiritimati);
        TestData.Member east = business("Pacific/Kiritimati");
        TestData.Member west = business("Pacific/Pago_Pago");

        MvcTestResult past = create(east.userId(), staff(east), body(pagoPago, pagoPago, null), key());
        assertThat(past).hasStatus(422);
        assertThat(code(past)).isEqualTo("leave_in_past");
        answer(create(west.userId(), staff(west), body(pagoPago, pagoPago, null), key()), 201);
        answer(create(east.userId(), staff(east), body(kiritimati, kiritimati, null), key()), 201);

        UUID westMember = staff(west);
        UUID yesterday = storedLeave(west, westMember, pagoPago.minusDays(1), pagoPago.minusDays(1));
        assertThat(code(cancel(west.userId(), yesterday, key()))).isEqualTo("leave_ended");
        assertThat(ids(list(west.userId(), "/api/v1/staff-leave")))
                .as("today is the default from")
                .hasSize(1);
    }

    @Test
    void P21_eachWriteNeedsAKeyAndARepeatChangesNothingAgain() {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        LocalDate day = LocalDate.now(KOLKATA).plusDays(2);
        String request = body(day, day.plusDays(1), "Exam");
        assertThat(code(create(owner.userId(), member, request, null))).isEqualTo("idempotency_key_required");
        assertThat(code(create(owner.userId(), member, request, "not a key"))).isEqualTo("idempotency_key_invalid");
        assertThat(stored(member)).isZero();

        String key = key();
        JsonNode first = answer(create(owner.userId(), member, request, key), 201);
        JsonNode repeat = answer(create(owner.userId(), member, request, key), 200);
        assertThat(repeat).as("the same leave, not an overlap").isEqualTo(first);
        for (String other : List.of(
                body(day, day.plusDays(2), "Exam"),
                body(day, day.plusDays(1), "Exams"),
                body(day, day.plusDays(1), null))) {
            MvcTestResult reused = create(owner.userId(), member, other, key);
            assertThat(reused).as(other).hasStatus(422);
            assertThat(code(reused)).isEqualTo("idempotency_key_reused");
        }
        assertThat(code(create(owner.userId(), staff(owner), request, key))).isEqualTo("idempotency_key_reused");

        UUID id = UUID.fromString(first.get("id").stringValue());
        assertThat(code(cancel(owner.userId(), id, null))).isEqualTo("idempotency_key_required");
        String cancelKey = key();
        JsonNode cancelled = answer(cancel(owner.userId(), id, cancelKey), 200);
        assertThat(answer(cancel(owner.userId(), id, cancelKey), 200)).isEqualTo(cancelled);
        UUID another = UUID.fromString(answer(
                        create(owner.userId(), member, body(day.plusDays(5), day.plusDays(5), null), key()), 201)
                .get("id")
                .stringValue());
        assertThat(code(cancel(owner.userId(), another, cancelKey))).isEqualTo("idempotency_key_reused");
        assertThat(answer(create(owner.userId(), member, request, key), 200)
                        .get("cancelledAt")
                        .isNull())
                .as("a late retry answers the leave as it is now")
                .isFalse();

        assertThat(stored(member)).isEqualTo(2);
        assertThat(audit(owner, StaffLeave.CREATED)).hasSize(2);
        assertThat(audit(owner, StaffLeave.CANCELLED)).containsExactly(id.toString());
    }

    @Test
    void P21_theSameRequestTwiceAtOnceIsOneLeave() throws Exception {
        TestData.Member owner = data.member("admin");
        UUID member = staff(owner);
        LocalDate day = LocalDate.now(KOLKATA).plusDays(2);
        String key = key();
        CyclicBarrier together = new CyclicBarrier(2);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Future<MvcTestResult>> answers = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                answers.add(threads.submit(() -> {
                    together.await(10, TimeUnit.SECONDS);
                    return create(owner.userId(), member, body(day, day, null), key);
                }));
            }
            for (Future<MvcTestResult> each : answers) {
                statuses.add(each.get(30, TimeUnit.SECONDS).getResponse().getStatus());
            }
        } finally {
            threads.shutdownNow();
        }
        assertThat(statuses).containsExactlyInAnyOrder(201, 200);
        assertThat(stored(member)).isOne();
        assertThat(audit(owner, StaffLeave.CREATED)).hasSize(1);
    }

    @Test
    void P11_staffListTheirOwnLeaveWithItsReasonAndWriteNone() {
        TestData.Member owner = data.member("admin");
        UUID staffUser = data.user();
        UUID staff = data.membership(owner.tenantId(), staffUser, "staff", "active");
        UUID colleague = staff(owner);
        LocalDate day = LocalDate.now(KOLKATA).plusDays(1);
        UUID mine = UUID.fromString(answer(create(owner.userId(), staff, body(day, day, "Doctor"), key()), 201)
                .get("id")
                .stringValue());
        UUID theirs = UUID.fromString(answer(create(owner.userId(), colleague, body(day, day, "Private"), key()), 201)
                .get("id")
                .stringValue());

        JsonNode own = list(staffUser, "/api/v1/me/leave");
        assertThat(ids(own)).containsExactly(mine);
        assertThat(own.get("items").get(0).get("reason").stringValue()).isEqualTo("Doctor");
        assertThat(ids(list(owner.userId(), "/api/v1/me/leave")))
                .as("an admin's own")
                .isEmpty();

        for (String path : List.of("/api/v1/staff-leave", "/api/v1/staff-leave?membershipId=" + colleague)) {
            MvcTestResult refused = mvc.get()
                    .uri(path)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(staffUser))
                    .exchange();
            assertThat(refused).hasStatus(403);
            assertThat(code(refused)).isEqualTo("admin_only");
        }
        for (String key : new String[] {null, "not a key", key()}) {
            MvcTestResult created = create(staffUser, staff, body(day.plusDays(3), day.plusDays(3), null), key);
            assertThat(created).hasStatus(403);
            assertThat(code(created)).isEqualTo("admin_only");
            MvcTestResult cancelled = cancel(staffUser, theirs, key);
            assertThat(cancelled).hasStatus(403);
            assertThat(code(cancelled)).isEqualTo("admin_only");
        }
        assertThat(stored(staff)).isOne();
        assertThat(audit(owner, StaffLeave.CANCELLED)).isEmpty();
    }

    @Test
    void P9_anotherBusinesssMemberOrLeaveIsNotFound() {
        TestData.Member mine = data.member("admin");
        TestData.Member theirs = data.member("admin");
        UUID theirStaff = staff(theirs);
        LocalDate day = LocalDate.now(KOLKATA).plusDays(1);
        String key = key();
        UUID theirLeave =
                UUID.fromString(answer(create(theirs.userId(), theirStaff, body(day, day, "Theirs"), key), 201)
                        .get("id")
                        .stringValue());
        UUID deactivated = data.membership(mine.tenantId(), data.user(), "staff", "deactivated");
        UUID invited = data.membership(mine.tenantId(), data.user(), "staff", "invited");

        for (UUID member : List.of(theirStaff, theirs.membershipId(), deactivated, invited, UUID.randomUUID())) {
            MvcTestResult refused = create(mine.userId(), member, body(day, day, null), key());
            assertThat(refused).as(member.toString()).hasStatus(404);
            assertThat(code(refused)).isEqualTo("not_found");
        }
        for (UUID leaveId : List.of(theirLeave, UUID.randomUUID())) {
            MvcTestResult refused = cancel(mine.userId(), leaveId, key());
            assertThat(refused).hasStatus(404);
            assertThat(code(refused)).isEqualTo("not_found");
        }
        assertThat(ids(list(mine.userId(), "/api/v1/staff-leave"))).isEmpty();
        assertThat(ids(list(mine.userId(), "/api/v1/staff-leave?membershipId=" + theirStaff)))
                .isEmpty();
        assertThat(keys(mine, "leave.create") + keys(mine, "leave.cancel"))
                .as("no key kept")
                .isZero();
        assertThat(audit(mine, StaffLeave.CREATED)).isEmpty();
        assertThat(answer(cancel(theirs.userId(), theirLeave, key()), 200)
                        .get("cancelledAt")
                        .isNull())
                .as("their leave was not cancelled by the other business")
                .isFalse();

        assertThat(create(mine.userId(), staff(mine), body(day, day, null), key))
                .as("the same key in another business is another request")
                .hasStatus(201);
    }

    @Test
    void P10_itNeedsATenantContextAndALogin() {
        TestData.Member owner = data.member("admin");
        assertThatThrownBy(() -> leave.own(null)).isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> leave.create(owner.membershipId(), "2099-01-01", "2099-01-01", null, key()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> leave.cancel(UUID.randomUUID(), key()))
                .isInstanceOf(MissingTenantContextException.class);
        assertThat(mvc.post()
                        .uri("/api/v1/members/{id}/leave", owner.membershipId())
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(LocalDate.of(2099, 1, 1), LocalDate.of(2099, 1, 1), null))
                        .exchange())
                .hasStatus(401);
        assertThat(mvc.get().uri("/api/v1/me/leave").exchange()).hasStatus(401);
        assertThat(stored(owner.membershipId())).isZero();
    }

    // Fixtures

    private UUID staff(TestData.Member owner) {
        return data.membership(owner.tenantId(), data.user(), "staff", "active");
    }

    private TestData.Member business(String timezone) {
        TestData.Member owner = data.member("admin");
        admin.sql("update northstar.tenants set timezone = :zone where id = :t")
                .param("zone", timezone)
                .param("t", owner.tenantId())
                .update();
        return owner;
    }

    /** A leave written straight to the database, as one made earlier would be. */
    private UUID storedLeave(TestData.Member owner, UUID member, LocalDate starts, LocalDate ends) {
        return admin.sql("""
                        insert into northstar.staff_leave (tenant_id, membership_id, starts_on, ends_on, created_by)
                        values (:t, :m, :s, :e, :by) returning id""")
                .param("t", owner.tenantId())
                .param("m", member)
                .param("s", starts)
                .param("e", ends)
                .param("by", owner.membershipId())
                .query(UUID.class)
                .single();
    }

    private static String body(LocalDate starts, LocalDate ends, String reason) {
        return "{\"startsOn\": \"" + starts + "\", \"endsOn\": \"" + ends + "\""
                + (reason == null ? "" : ", \"reason\": \"" + reason + "\"") + "}";
    }

    private MvcTestResult create(UUID user, UUID member, String body, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/members/{id}/leave", member)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    private MvcTestResult cancel(UUID user, UUID leaveId, String idempotencyKey) {
        var post = mvc.post()
                .uri("/api/v1/staff-leave/{id}/cancel", leaveId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user));
        if (idempotencyKey != null) post = post.header("Idempotency-Key", idempotencyKey);
        return post.exchange();
    }

    private JsonNode list(UUID user, String path) {
        MvcTestResult result = mvc.get()
                .uri(path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .exchange();
        assertThat(result).as(body(result)).hasStatus(200);
        JsonNode list = JSON.readTree(body(result));
        assertThat(list.propertyNames()).containsExactly("items");
        return list;
    }

    private static List<UUID> ids(JsonNode list) {
        List<UUID> ids = new ArrayList<>();
        list.get("items").forEach(each -> ids.add(UUID.fromString(each.get("id").stringValue())));
        return ids;
    }

    private int stored(UUID member) {
        return admin.sql("select count(*) from northstar.staff_leave where membership_id = :m")
                .param("m", member)
                .query(Integer.class)
                .single();
    }

    /** The target of each of the business's audit entries with this action, oldest first. */
    private List<String> audit(TestData.Member member, String action) {
        return admin.sql("""
                        select target_id::text from northstar.audit_log
                        where tenant_id = :t and action = :a and target_table = 'staff_leave'
                        order by created_at""")
                .param("t", member.tenantId())
                .param("a", action)
                .query(String.class)
                .list();
    }

    private int keys(TestData.Member member, String operation) {
        return admin.sql("select count(*) from northstar.request_keys where tenant_id = :t and operation = :o")
                .param("t", member.tenantId())
                .param("o", operation)
                .query(Integer.class)
                .single();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /** The answer's leave, after checking the status and the shape. */
    private static JsonNode answer(MvcTestResult result, int status) {
        assertThat(result).as(body(result)).hasStatus(status);
        JsonNode answer = JSON.readTree(body(result));
        assertThat(answer.propertyNames())
                .containsExactly(
                        "id",
                        "membershipId",
                        "startsOn",
                        "endsOn",
                        "reason",
                        "createdBy",
                        "createdAt",
                        "cancelledAt",
                        "cancelledBy");
        return answer;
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
