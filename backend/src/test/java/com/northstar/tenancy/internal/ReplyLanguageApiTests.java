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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code PUT /business/reply-language} (step 4.5c, W5; workflow-spec.md section 11) through the real login path, against
 * Postgres with RLS on: admins only (P11), each change audited once, the Idempotency-Key (P21), and one business's
 * setting never touching another's (P9) or changing without a tenant context (P10).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class ReplyLanguageApiTests {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ON = "{\"replyInClientLanguage\": true}";
    private static final String OFF = "{\"replyInClientLanguage\": false}";

    private final MockMvcTester mvc;
    private final TestTokens tokens;
    private final ReplyLanguage replyLanguage;
    private final TransactionTemplate transactions;
    private final TestData data;
    private final JdbcClient app;
    private final JdbcClient admin;

    ReplyLanguageApiTests(
            @Autowired MockMvcTester mvc,
            @Autowired TestTokens tokens,
            @Autowired ReplyLanguage replyLanguage,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired JdbcClient app,
            @Autowired PostgresAdmin postgres) {
        this.mvc = mvc;
        this.tokens = tokens;
        this.replyLanguage = replyLanguage;
        this.transactions = new TransactionTemplate(transactionManager);
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    @Test
    void W5_anAdminTurnsItOnAndOffAndEachChangeIsAuditedOnce(CapturedOutput output) {
        TestData.Member owner = data.member("admin");
        assertThat(setting(owner)).as("off for a new business").isFalse();
        String key = key();

        assertThat(answer(put(owner.userId(), ON, key), 200)).isTrue();
        assertThat(setting(owner)).isTrue();
        assertThat(answer(put(owner.userId(), ON, key()), 200)).as("already on").isTrue();
        assertThat(audit(owner)).as("a change that changes nothing is not one").hasSize(1);
        assertThat(answer(put(owner.userId(), OFF, key()), 200)).isFalse();

        assertThat(setting(owner)).isFalse();
        String who = "|" + owner.userId() + "|tenants|" + owner.tenantId();
        assertThat(audit(owner))
                .containsExactly("business_language|client_language" + who, "client_language|business_language" + who);
        assertThat(output.getOut())
                .contains("business.reply_language_changed to=client_language")
                .doesNotContain(key);
    }

    @Test
    void theBodySaysTrueOrFalseAndNothingElse() {
        TestData.Member owner = data.member("admin");
        for (String body : List.of(
                "{}",
                "{\"replyInClientLanguage\": null}",
                "{\"replyInClientLanguage\": \"hindi\"}",
                "{\"replyInClientLanguage\": true, \"tenantId\": \"" + UUID.randomUUID() + "\"}")) {
            assertThat(put(owner.userId(), body, key())).as(body).hasStatus(400);
        }
        assertThat(setting(owner)).isFalse();
        assertThat(audit(owner)).isEmpty();
        assertThat(keys(owner)).as("a refused request keeps no key").isZero();
    }

    @Test
    void P21_itNeedsAKeyAndARepeatChangesNothingAgain() {
        TestData.Member owner = data.member("admin");
        MvcTestResult none = put(owner.userId(), ON, null);
        assertThat(none).hasStatus(400);
        assertThat(code(none)).isEqualTo("idempotency_key_required");
        MvcTestResult malformed = put(owner.userId(), ON, "not a key");
        assertThat(malformed).hasStatus(400);
        assertThat(code(malformed)).isEqualTo("idempotency_key_invalid");
        assertThat(setting(owner)).isFalse();

        String key = key();
        assertThat(answer(put(owner.userId(), ON, key), 200)).isTrue();
        assertThat(answer(put(owner.userId(), ON, key), 200)).isTrue();
        assertThat(audit(owner)).hasSize(1);

        MvcTestResult reused = put(owner.userId(), OFF, key);
        assertThat(reused).hasStatus(422);
        assertThat(code(reused)).isEqualTo("idempotency_key_reused");
        assertThat(setting(owner)).as("the refused one changed nothing").isTrue();

        answer(put(owner.userId(), OFF, key()), 200);
        assertThat(answer(put(owner.userId(), ON, key), 200))
                .as("a late retry never undoes the newer change, and says how it is now")
                .isFalse();
        assertThat(setting(owner)).isFalse();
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
                        return put(owner.userId(), ON, key);
                    }),
                    threads.submit(() -> {
                        together.await(10, TimeUnit.SECONDS);
                        return put(owner.userId(), ON, key);
                    }));
            for (Future<MvcTestResult> each : answers) {
                assertThat(answer(each.get(30, TimeUnit.SECONDS), 200)).isTrue();
            }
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

        for (String key : new String[] {null, "not a key", key()}) {
            MvcTestResult refused = put(staff, ON, key);
            assertThat(refused).hasStatus(403);
            assertThat(code(refused)).isEqualTo("admin_only");
        }
        int updated = TenantScope.call(
                new TenantContext(owner.tenantId(), staff, Role.STAFF),
                () -> transactions.execute(
                        status -> app.sql("update northstar.tenants set reply_in_client_language = true where id = ?")
                                .param(owner.tenantId())
                                .update()));

        assertThat(updated).as("tenant_update lets only an admin").isZero();
        assertThat(setting(owner)).isFalse();
        assertThat(audit(owner)).isEmpty();
    }

    @Test
    void P9_oneBusinesssSettingNeverTouchesAnothers() {
        TestData.Member mine = data.member("admin");
        TestData.Member theirs = data.member("admin");
        String key = key();
        answer(put(theirs.userId(), ON, key), 200);

        assertThat(answer(put(mine.userId(), OFF, key), 200))
                .as("the same key in another business is another request")
                .isFalse();
        answer(put(mine.userId(), ON, key()), 200);
        answer(put(mine.userId(), OFF, key()), 200);
        int updated = TenantScope.call(
                new TenantContext(mine.tenantId(), mine.userId(), Role.ADMIN),
                () -> transactions.execute(
                        status -> app.sql("update northstar.tenants set reply_in_client_language = false where id = ?")
                                .param(theirs.tenantId())
                                .update()));

        assertThat(updated).isZero();
        assertThat(setting(theirs)).isTrue();
        assertThat(setting(mine)).isFalse();
        assertThat(audit(theirs)).hasSize(1);
    }

    @Test
    void P10_itNeedsATenantContextAndALogin() {
        TestData.Member owner = data.member("admin");
        assertThatThrownBy(() -> replyLanguage.set(true, key())).isInstanceOf(MissingTenantContextException.class);
        assertThat(mvc.put()
                        .uri("/api/v1/business/reply-language")
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(ON)
                        .exchange())
                .hasStatus(401);
        assertThat(setting(owner)).isFalse();
    }

    // Fixtures

    private MvcTestResult put(UUID user, String body, String idempotencyKey) {
        var put = mvc.put()
                .uri("/api/v1/business/reply-language")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.forUser(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (idempotencyKey != null) put = put.header("Idempotency-Key", idempotencyKey);
        return put.exchange();
    }

    private boolean setting(TestData.Member member) {
        return admin.sql("select reply_in_client_language from northstar.tenants where id = :id")
                .param("id", member.tenantId())
                .query(Boolean.class)
                .single();
    }

    /** from|to|actor|table|target of the setting's audit entries, oldest first. */
    private List<String> audit(TestData.Member member) {
        return admin.sql("""
                        select (metadata ->> 'from') || '|' || (metadata ->> 'to') || '|' || actor_user_id || '|'
                               || target_table || '|' || target_id
                        from northstar.audit_log
                        where tenant_id = :t and action = 'business.reply_language_changed'
                        order by created_at""").param("t", member.tenantId()).query(String.class).list();
    }

    private int keys(TestData.Member member) {
        return admin.sql("""
                        select count(*) from northstar.request_keys
                        where tenant_id = :t and operation = 'business.reply_language' and target_id = :t""").param("t", member.tenantId()).query(Integer.class).single();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    /** The answer's one member, after checking the status. */
    private static boolean answer(MvcTestResult result, int status) {
        assertThat(result).as(body(result)).hasStatus(status);
        JsonNode answer = JSON.readTree(body(result));
        assertThat(answer.propertyNames()).containsExactly("replyInClientLanguage");
        return answer.get("replyInClientLanguage").booleanValue();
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
