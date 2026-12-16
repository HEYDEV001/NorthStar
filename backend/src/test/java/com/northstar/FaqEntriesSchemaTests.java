package com.northstar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * What the database itself holds about {@code faq_entries} since step 4.3a (data-model.md sections 4 and 12), whatever
 * path a write takes: admins and the system actor only, the text's limits, never deleted, and only its text, state and
 * last editor updatable.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class FaqEntriesSchemaTests {

    private static final UUID SYSTEM_USER = new UUID(0, 0);

    private final AppUserDatabase app;
    private final TestData data;
    private final JdbcClient admin;

    FaqEntriesSchemaTests(@Autowired AppUserDatabase app, @Autowired PostgresAdmin postgres) {
        this.app = app;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    private static String insert(UUID tenant, String question, String answer, UUID membership) {
        return "insert into northstar.faq_entries (tenant_id, question, answer, updated_by_membership_id) values ('"
                + tenant + "', " + question + ", " + answer + ", "
                + (membership == null ? "null" : "'" + membership + "'") + ")";
    }

    private int as(TestData.Member member, String sql) {
        return app.as(
                member.tenantId(),
                member.userId(),
                "admin",
                jdbc -> jdbc.sql(sql).update());
    }

    @Test
    void P11_onlyAdminsAndTheSystemActorSeeAndWriteTheFaqAndNobodyDeletesIt() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID staff = data.user();
        data.membership(tenant, staff, "staff", "active");
        assertThat(as(owner, insert(tenant, "'Q'", "'A'", owner.membershipId())))
                .isOne();
        assertThat(app.<Integer>as(
                        tenant,
                        SYSTEM_USER,
                        "system",
                        jdbc -> jdbc.sql(insert(tenant, "'Q2'", "'A2'", null)).update()))
                .isOne();

        assertThatThrownBy(() -> app.run(
                        tenant,
                        staff,
                        "staff",
                        jdbc -> jdbc.sql(insert(tenant, "'Q'", "'A'", null)).update()))
                .rootCause()
                .hasMessageContaining("row-level security");
        assertThat(app.<Integer>as(
                        tenant,
                        staff,
                        "staff",
                        jdbc -> jdbc.sql("update northstar.faq_entries set answer = 'Mine'")
                                .update()))
                .as("staff reach no row")
                .isZero();
        assertThat(app.<Long>as(
                        tenant,
                        staff,
                        "staff",
                        jdbc -> jdbc.sql("select count(*) from northstar.faq_entries")
                                .query(Long.class)
                                .single()))
                .as("staff see none")
                .isZero();
        for (String statement : List.of(
                "delete from northstar.faq_entries",
                "truncate northstar.faq_entries",
                "update northstar.faq_entries set tenant_id = gen_random_uuid()",
                "update northstar.faq_entries set created_at = now()",
                "update northstar.faq_entries set updated_at = now()")) {
            assertThatThrownBy(() -> as(owner, statement))
                    .as(statement)
                    .rootCause()
                    .hasMessageContaining("permission denied");
        }
        assertThat(as(
                        owner,
                        "update northstar.faq_entries set question = 'Q3', is_active = false where question = 'Q'"))
                .isOne();
        assertThat(admin.sql("select updated_at > created_at from northstar.faq_entries where question = 'Q3'"
                                + " and tenant_id = :t")
                        .param("t", tenant)
                        .query(Boolean.class)
                        .single())
                .as("stamped by the database")
                .isTrue();
    }

    @Test
    void theTextIsLimitedAndTheEditorIsTheBusinessesOwn() {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        assertThat(as(owner, insert(tenant, "repeat('é', 300)", "repeat('é', 1000)", null)))
                .isOne();
        for (String[] refused : List.of(
                new String[] {"''", "'A'", "faq_entries_question_check"},
                new String[] {"repeat('q', 301)", "'A'", "faq_entries_question_check"},
                new String[] {"'Q'", "''", "faq_entries_answer_check"},
                new String[] {"'Q'", "repeat('a', 1001)", "faq_entries_answer_check"})) {
            assertThatThrownBy(() -> as(owner, insert(tenant, refused[0], refused[1], null)))
                    .rootCause()
                    .hasMessageContaining(refused[2]);
        }
        assertThatThrownBy(() -> as(
                        owner, insert(tenant, "'Q'", "'A'", data.member("admin").membershipId())))
                .as("another business's member")
                .rootCause()
                .hasMessageContaining("faq_entries_updated_by_fk");
    }

    @Test
    void P10_anotherBusinessesFaqIsNeverReadOrWritten() {
        TestData.Member mine = data.member("admin");
        TestData.Member theirs = data.member("admin");
        as(theirs, insert(theirs.tenantId(), "'Q'", "'A'", theirs.membershipId()));

        for (String role : List.of("admin", "system")) {
            UUID user = role.equals("admin") ? mine.userId() : SYSTEM_USER;
            assertThat(app.<Long>as(
                            mine.tenantId(),
                            user,
                            role,
                            jdbc -> jdbc.sql("select count(*) from northstar.faq_entries")
                                    .query(Long.class)
                                    .single()))
                    .as(role)
                    .isZero();
            assertThat(app.<Integer>as(
                            mine.tenantId(),
                            user,
                            role,
                            jdbc -> jdbc.sql("update northstar.faq_entries set is_active = false")
                                    .update()))
                    .as(role)
                    .isZero();
            assertThatThrownBy(() -> app.run(
                            mine.tenantId(),
                            user,
                            role,
                            jdbc -> jdbc.sql(insert(theirs.tenantId(), "'Q'", "'A'", null))
                                    .update()))
                    .as(role)
                    .rootCause()
                    .hasMessageContaining("row-level security");
        }
        long withoutContext = app.withoutContext(jdbc -> jdbc.sql("select count(*) from northstar.faq_entries")
                .query(Long.class)
                .single());
        assertThat(withoutContext).isZero();
    }

    @Test
    void P21_theFaqsWritesAreRequestKeyOperations() {
        TestData.Member owner = data.member("admin");
        for (String operation : List.of("faq.create", "faq.update")) {
            assertThat(requestKey(owner, operation)).as(operation).isOne();
        }
        assertThatThrownBy(() -> requestKey(owner, "faq.delete"))
                .rootCause()
                .hasMessageContaining("request_keys_operation_check");
    }

    private int requestKey(TestData.Member owner, String operation) {
        return admin.sql("""
                        insert into northstar.request_keys
                          (tenant_id, membership_id, operation, idempotency_key, request_hash, target_id)
                        values (:t, :m, :o, 'key-1', repeat('a', 64), gen_random_uuid())""")
                .param("t", owner.tenantId())
                .param("m", owner.membershipId())
                .param("o", operation)
                .update();
    }
}
