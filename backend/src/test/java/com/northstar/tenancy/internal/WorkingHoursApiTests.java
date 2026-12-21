package com.northstar.tenancy.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestTokens;
import com.northstar.TestcontainersConfiguration;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.tenancy.WorkingHours;
import java.time.DayOfWeek;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code GET} and {@code PUT /business/working-hours} (step 6.1b; workflow-spec.md section 5) through the real login
 * path, against Postgres with RLS on: the starting value, several ranges a day and closed days, what a week may not be,
 * admins only (P11), each change audited once, the Idempotency-Key (P21), one business's hours never touching another's
 * (P9) and nothing without a tenant context (P10).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class WorkingHoursApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Mondays split for lunch and to midnight, Sundays closed, the rest 10:00 to 18:00. */
    private static final String WEEK = week(
            "[{\"start\": \"09:00\", \"end\": \"13:00\"}, {\"start\": \"14:00\", \"end\": \"24:00\"}]",
            "[{\"start\": \"10:00\", \"end\": \"18:00\"}]",
            "[]");

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final WorkingHoursSetting setting;
    private final TenantSettings settings;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient admin;
    private final JdbcClient app;

    WorkingHoursApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired WorkingHoursSetting setting,
            @Autowired TenantSettings settings,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired JdbcClient app,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.setting = setting;
        this.settings = settings;
        this.transactions = new TransactionTemplate(transactionManager);
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void aBusinessStartsOnNineToNineEveryDayInItsTimezone() {
        TestData.Member owner = data.member("admin");
        JsonNode hours = answer(get(owner.userId()), 200);

        assertThat(hours.get("timezone").stringValue()).isEqualTo("Asia/Kolkata");
        for (String day : List.of("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")) {
            assertThat(hours.get("days").get(day).toString()).isEqualTo("[{\"start\":\"09:00\",\"end\":\"21:00\"}]");
        }
        assertThat(stored(owner)).isNull();
        assertThat(inScope(owner, settings::workingHours)).isEqualTo(WorkingHours.DEFAULT);
    }

    @Test
    void anAdminSetsSeveralRangesADayAndClosedDaysAndEachChangeIsAuditedOnce() {
        TestData.Member owner = data.member("admin");
        admin.sql("update northstar.tenants set timezone = 'Europe/London' where id = :t")
                .param("t", owner.tenantId())
                .update();

        JsonNode hours = answer(put(owner.userId(), WEEK, key()), 200);

        assertThat(hours.get("timezone").stringValue()).isEqualTo("Europe/London");
        assertThat(hours.get("days").get("monday").toString())
                .isEqualTo("[{\"start\":\"09:00\",\"end\":\"13:00\"},{\"start\":\"14:00\",\"end\":\"24:00\"}]");
        assertThat(hours.get("days").get("sunday").toString()).isEqualTo("[]");
        assertThat(answer(get(owner.userId()), 200)).isEqualTo(hours);
        WorkingHours read = inScope(owner, settings::workingHours);
        assertThat(read.on(DayOfWeek.MONDAY)).hasSize(2);
        assertThat(read.on(DayOfWeek.SUNDAY)).isEmpty();
        assertThat(read.on(DayOfWeek.TUESDAY)).containsExactly(WorkingHours.Range.of("10:00", "18:00"));

        answer(put(owner.userId(), WEEK, key()), 200);
        assertThat(audit(owner)).as("setting what is in force changes nothing").hasSize(1);
        answer(put(owner.userId(), week("[]", "[{\"start\": \"08:00\", \"end\": \"20:00\"}]", "[]"), key()), 200);
        assertThat(audit(owner))
                .containsExactly(
                        owner.userId() + "|tenants|" + owner.tenantId(),
                        owner.userId() + "|tenants|" + owner.tenantId());
    }

    @Test
    void aWeekThatBreaksARuleIsRefusedAndChangesNothing() {
        TestData.Member owner = data.member("admin");
        for (String body : List.of(
                "{}",
                "{\"days\": null}",
                WEEK.replace("\"tuesday\": [{\"start\": \"10:00\", \"end\": \"18:00\"}], ", ""),
                WEEK.replace("\"09:00\"", "\"9:00\""),
                WEEK.replace("\"13:00\"", "\"25:00\""),
                WEEK.replace("\"09:00\"", "\"24:00\""),
                WEEK.replace("\"sunday\": []", "\"sunday\": [null]"))) {
            MvcTestResult refused = put(owner.userId(), body, key());
            assertThat(refused).as(body).hasStatus(400);
            assertThat(code(refused)).as(body).isEqualTo("validation_failed");
        }
        for (String body : List.of(
                WEEK.replace("\"sunday\": []", "\"sunday\": [], \"holiday\": []"),
                WEEK.replace("\"end\": \"13:00\"", "\"end\": \"13:00\", \"note\": \"lunch\""),
                WEEK.replace("}}", "}, \"tenantId\": \"" + UUID.randomUUID() + "\"}"))) {
            MvcTestResult refused = put(owner.userId(), body, key());
            assertThat(refused).as(body).hasStatus(400);
            assertThat(code(refused)).as(body).isEqualTo("malformed_request");
        }
        for (String body : List.of(
                WEEK.replace("\"14:00\"", "\"12:00\""),
                WEEK.replace("\"14:00\"", "\"13:00\""),
                WEEK.replace("\"09:00\", \"end\": \"13:00\"", "\"15:00\", \"end\": \"16:00\""),
                WEEK.replace("\"10:00\", \"end\": \"18:00\"", "\"18:00\", \"end\": \"10:00\""),
                week("[]", "[]", "[]"))) {
            MvcTestResult refused = put(owner.userId(), body, key());
            assertThat(refused).as(body).hasStatus(400);
            assertThat(code(refused)).as(body).isEqualTo("working_hours_invalid");
        }
        assertThat(stored(owner)).isNull();
        assertThat(audit(owner)).isEmpty();
        assertThat(keys(owner)).as("a refused request keeps no key").isZero();
    }

    @Test
    void P21_itNeedsAKeyAndARepeatChangesNothingAgain() {
        TestData.Member owner = data.member("admin");
        assertThat(code(put(owner.userId(), WEEK, null))).isEqualTo("idempotency_key_required");
        assertThat(code(put(owner.userId(), WEEK, "not a key"))).isEqualTo("idempotency_key_invalid");
        assertThat(stored(owner)).isNull();

        String key = key();
        answer(put(owner.userId(), WEEK, key), 200);
        answer(put(owner.userId(), WEEK, key), 200);
        assertThat(audit(owner)).hasSize(1);

        String other = week("[]", "[{\"start\": \"08:00\", \"end\": \"20:00\"}]", "[]");
        MvcTestResult reused = put(owner.userId(), other, key);
        assertThat(reused).hasStatus(422);
        assertThat(code(reused)).isEqualTo("idempotency_key_reused");

        answer(put(owner.userId(), other, key()), 200);
        assertThat(answer(put(owner.userId(), WEEK, key), 200)
                        .get("days")
                        .get("tuesday")
                        .toString())
                .as("a late retry never undoes the newer change, and says how it is now")
                .isEqualTo("[{\"start\":\"08:00\",\"end\":\"20:00\"}]");
        assertThat(audit(owner)).hasSize(2);
    }

    @Test
    void P21_theSameRequestTwiceAtOnceIsOneChange() throws Exception {
        TestData.Member owner = data.member("admin");
        String key = key();
        CyclicBarrier together = new CyclicBarrier(2);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            List<Future<MvcTestResult>> answers = List.of(
                    threads.submit(() -> {
                        together.await(10, TimeUnit.SECONDS);
                        return put(owner.userId(), WEEK, key);
                    }),
                    threads.submit(() -> {
                        together.await(10, TimeUnit.SECONDS);
                        return put(owner.userId(), WEEK, key);
                    }));
            for (Future<MvcTestResult> each : answers) answer(each.get(30, TimeUnit.SECONDS), 200);
        } finally {
            threads.shutdownNow();
        }
        assertThat(audit(owner)).hasSize(1);
        assertThat(keys(owner)).isOne();
    }

    @Test
    void P11_staffAreRefusedBeforeTheKeyIsLookedAtAndByTheDatabaseToo() {
        TestData.Member owner = data.member("admin");
        UUID staff = data.user();
        data.membership(owner.tenantId(), staff, "staff", "active");

        assertThat(code(get(staff))).isEqualTo("admin_only");
        for (String key : new String[] {null, "not a key", key()}) {
            MvcTestResult refused = put(staff, WEEK, key);
            assertThat(refused).hasStatus(403);
            assertThat(code(refused)).isEqualTo("admin_only");
        }
        int updated = TenantScope.call(
                new TenantContext(owner.tenantId(), staff, Role.STAFF),
                () -> transactions.execute(
                        status -> app.sql("update northstar.tenants set working_hours = cast(? as jsonb) where id = ?")
                                .param(WEEK.substring(WEEK.indexOf(':') + 1, WEEK.length() - 1))
                                .param(owner.tenantId())
                                .update()));
        assertThat(updated).as("tenant_update lets only an admin").isZero();
        assertThat(stored(owner)).isNull();
    }

    @Test
    void P9_oneBusinesssHoursNeverTouchAnothers() {
        TestData.Member mine = data.member("admin");
        TestData.Member theirs = data.member("admin");
        String key = key();
        answer(put(theirs.userId(), WEEK, key), 200);

        assertThat(answer(
                                put(
                                        mine.userId(),
                                        week("[]", "[{\"start\": \"08:00\", \"end\": \"20:00\"}]", "[]"),
                                        key),
                                200)
                        .get("days")
                        .get("tuesday")
                        .toString())
                .as("the same key in another business is another request")
                .isEqualTo("[{\"start\":\"08:00\",\"end\":\"20:00\"}]");
        assertThat(answer(get(theirs.userId()), 200).get("days").get("tuesday").toString())
                .isEqualTo("[{\"start\":\"10:00\",\"end\":\"18:00\"}]");
        assertThat(audit(theirs)).hasSize(1);
    }

    @Test
    void P10_itNeedsATenantContextAndALogin() {
        TestData.Member owner = data.member("admin");
        assertThatThrownBy(setting::get).isInstanceOf(MissingTenantContextException.class);
        assertThat(mvc.put()
                        .uri("/api/v1/business/working-hours")
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(WEEK)
                        .exchange())
                .hasStatus(401);
        assertThat(stored(owner)).isNull();
    }

    // Fixtures

    /** A request body: Monday, then Tuesday to Saturday alike, then Sunday. */
    private static String week(String monday, String weekday, String sunday) {
        return "{\"days\": {\"monday\": " + monday + ", \"tuesday\": " + weekday + ", \"wednesday\": " + weekday
                + ", \"thursday\": " + weekday + ", \"friday\": " + weekday + ", \"saturday\": " + weekday
                + ", \"sunday\": " + sunday + "}}";
    }

    private MvcTestResult get(UUID user) {
        return mvc.get()
                .uri("/api/v1/business/working-hours")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .exchange();
    }

    private MvcTestResult put(UUID user, String body, String idempotencyKey) {
        var put = mvc.put()
                .uri("/api/v1/business/working-hours")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) put = put.header("Idempotency-Key", idempotencyKey);
        return put.exchange();
    }

    private <T> T inScope(TestData.Member member, java.util.function.Supplier<T> work) {
        return TenantScope.call(
                new TenantContext(member.tenantId(), member.userId(), Role.ADMIN),
                () -> transactions.execute(status -> work.get()));
    }

    private String stored(TestData.Member member) {
        return admin.sql("select working_hours::text from northstar.tenants where id = :id")
                .param("id", member.tenantId())
                .query(String.class)
                .optional()
                .orElse(null);
    }

    /** actor|table|target of the business's working-hours audit entries, oldest first. */
    private List<String> audit(TestData.Member member) {
        return admin.sql("""
                        select actor_user_id || '|' || target_table || '|' || target_id
                        from northstar.audit_log
                        where tenant_id = :t and action = 'business.working_hours_changed'
                        order by created_at""").param("t", member.tenantId()).query(String.class).list();
    }

    private int keys(TestData.Member member) {
        return admin.sql("""
                        select count(*) from northstar.request_keys
                        where tenant_id = :t and operation = 'business.working_hours'""").param("t", member.tenantId()).query(Integer.class).single();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static JsonNode answer(MvcTestResult result, int status) {
        assertThat(result).as(body(result)).hasStatus(status);
        JsonNode answer = JSON.readTree(body(result));
        assertThat(answer.propertyNames()).containsExactly("timezone", "days");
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
