package com.northstar.tenancy.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.PlatformSwitch;
import com.northstar.PostgresAdmin;
import com.northstar.TestData;
import com.northstar.TestcontainersConfiguration;
import com.northstar.jobs.SystemScope;
import com.northstar.tenancy.AutomationSwitch;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The platform's automation switch in the database (step 3.8d, data-model.md sections 3 and 12; workflow-spec.md
 * section 13): northstar.set_platform_automation is locked down and only app_admin may execute it; run as the runbook
 * runs it (postgres acting as app_admin), it pauses and resumes, records each change once with who, why and the login,
 * and changes nothing when the switch is already as asked; it checks its arguments before anything changes; the switch
 * is one row that app_user only reads, and app_user has nothing at all on its history; every app caller reads it, and
 * neither a read nor a business's own pause and resume waits on a change in progress (workflow-spec.md section 6). Probes are rolled back; the one committed pause is reset after each test.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PlatformAutomationTests {

    private static final String SET =
            "select platform_paused || '|' || (platform_paused_at is not null) || '|' || changed"
                    + " from northstar.set_platform_automation(:paused, :operator, :reason)";

    private final AutomationSwitch automation;
    private final TransactionTemplate transactions;
    private final PostgresAdmin postgres;
    private final TestData data;
    private final JdbcClient admin;

    PlatformAutomationTests(
            @Autowired AutomationSwitch automation,
            @Autowired PlatformTransactionManager transactionManager,
            @Autowired PostgresAdmin postgres) {
        this.automation = automation;
        this.transactions = new TransactionTemplate(transactionManager);
        this.postgres = postgres;
        this.data = new TestData(postgres);
        this.admin = postgres.jdbc();
    }

    /** Jobs run on worker threads with no web request; Spring's test support binds one to the test thread. */
    @BeforeEach
    void runLikeAWorkerThread() {
        RequestContextHolder.resetRequestAttributes();
    }

    @AfterEach
    void platformRuns() {
        PlatformSwitch.reset(postgres);
    }

    @Test
    void theFunctionIsLockedDownAndOnlyAppAdminMayExecuteIt() {
        assertThat(admin.sql("""
                        select pg_get_userbyid(p.proowner) || ',' || p.prosecdef || ',' || array_to_string(p.proconfig, ';')
                        from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                        where n.nspname = 'northstar' and p.proname = 'set_platform_automation'""").query(String.class).single())
                .isEqualTo("migrator,true,search_path=pg_catalog, pg_temp");
        assertThat(admin.sql("""
                        select string_agg(r, ',' order by r)
                        from unnest(array['app_user', 'app_admin', 'jobrunr_user', 'secrets_user', 'public', 'anon',
                                          'authenticated']) r
                        where has_function_privilege(
                                r, 'northstar.set_platform_automation(boolean, text, text)', 'EXECUTE')""").query(String.class).single()).isEqualTo("app_admin");

        assertThatThrownBy(() -> postgres.rolledBack(jdbc -> {
                    jdbc.sql("set local role app_user").update();
                    return set(jdbc, true, "Test operator", "Test reason");
                }))
                .rootCause()
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("42501"));
        assertThat(platformRunning()).as("nothing changed").isTrue();
    }

    @Test
    void anOperatorPausesAndResumesAsAppAdminAndEachChangeIsRecordedOnce() {
        String operator = "Test operator " + UUID.randomUUID();
        List<String> answers = postgres.rolledBack(jdbc -> {
            String login = jdbc.sql("select session_user").query(String.class).single();
            jdbc.sql("set local role app_admin").update();
            String paused = set(jdbc, true, "  " + operator + " ", " Test reason ");
            String pausedAgain = set(jdbc, true, operator, "Test reason again");
            List<String> afterPause = history(jdbc, operator);
            String resumed = set(jdbc, false, operator, "Test fixed");
            String resumedAgain = set(jdbc, false, operator, "Test fixed again");
            List<String> afterResume = history(jdbc, operator);
            return List.of(
                    paused,
                    pausedAgain,
                    String.join(";", afterPause),
                    resumed,
                    resumedAgain,
                    String.join(";", afterResume),
                    login);
        });

        String login = answers.get(6);
        assertThat(answers.get(0)).as("paused, with its time, changed").isEqualTo("true|true|true");
        assertThat(answers.get(1)).as("already paused: nothing changed").isEqualTo("true|true|false");
        assertThat(answers.get(2))
                .as("one change recorded, the name and reason trimmed, with the session's login")
                .isEqualTo("running|paused|" + operator + "|Test reason|" + login);
        assertThat(answers.get(3)).isEqualTo("false|false|true");
        assertThat(answers.get(4)).as("already running: nothing changed").isEqualTo("false|false|false");
        assertThat(answers.get(5).split(";"))
                .containsExactlyInAnyOrder(
                        "running|paused|" + operator + "|Test reason|" + login,
                        "paused|running|" + operator + "|Test fixed|" + login);
    }

    @Test
    void theArgumentsAreCheckedBeforeAnythingChanges() {
        String operator = "Test operator " + UUID.randomUUID();
        for (Object[] wrong : new Object[][] {
            {null, operator, "Test reason"},
            {true, "   ", "Test reason"},
            {true, null, "Test reason"},
            {true, "x".repeat(101), "Test reason"},
            {true, operator, ""},
            {true, operator, null},
            {true, operator, "x".repeat(501)}
        }) {
            assertThatThrownBy(() -> postgres.rolledBack(jdbc -> {
                        jdbc.sql("set local role app_admin").update();
                        return set(jdbc, (Boolean) wrong[0], (String) wrong[1], (String) wrong[2]);
                    }))
                    .rootCause()
                    .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("22023"));
        }
        assertThat(platformRunning()).as("nothing changed").isTrue();
        Function<JdbcClient, String> longest = jdbc -> {
            jdbc.sql("set local role app_admin").update();
            return set(jdbc, true, "x".repeat(100), "x".repeat(500));
        };
        String answer = postgres.rolledBack(longest);
        assertThat(answer).as("the longest name and reason are allowed").isEqualTo("true|true|true");
    }

    @Test
    void theSwitchIsOneRowAppUserOnlyReadsAndItsHistoryIsNotAppUsers() {
        assertThat(privileges("app_user", "northstar.platform_automation")).isEqualTo("SELECT");
        assertThat(privileges("app_user", "northstar.platform_automation_changes"))
                .isEmpty();
        assertThat(privileges("app_admin", "northstar.platform_automation")).isEqualTo("SELECT");
        assertThat(privileges("app_admin", "northstar.platform_automation_changes"))
                .isEqualTo("SELECT");

        Consumer<JdbcClient> secondRow =
                jdbc -> jdbc.sql("insert into northstar.platform_automation (id) values (false)")
                        .update();
        Consumer<JdbcClient> sameRow = jdbc -> jdbc.sql("insert into northstar.platform_automation (id) values (true)")
                .update();
        assertThatThrownBy(() -> postgres.rolledBack(secondRow))
                .rootCause()
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23514"));
        assertThatThrownBy(() -> postgres.rolledBack(sameRow))
                .rootCause()
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo("23505"));
        assertThat(admin.sql("select count(*) from northstar.platform_automation")
                        .query(Long.class)
                        .single())
                .isOne();
    }

    @Test
    void everyAppCallerReadsTheSwitchAndAChangeInProgressNeverMakesItWait() throws SQLException {
        TestData.Member owner = data.member("admin");
        UUID tenant = owner.tenantId();
        UUID staffUser = data.user();
        data.membership(tenant, staffUser, "staff", "active");

        // An operator's pause, its row locked and not yet committed, on a connection of its own.
        try (Connection operator = postgres.dataSource().getConnection();
                Statement statement = operator.createStatement()) {
            operator.setAutoCommit(false);
            statement.execute("set local role app_admin");
            statement.execute("select * from northstar.set_platform_automation(true, 'Test operator', 'Test reason')");

            boolean heldMeanwhile = SystemScope.call(tenant, () -> transactions.execute(status -> automation.held()));
            assertThat(heldMeanwhile)
                    .as("read without a lock: the uncommitted pause neither blocks nor shows")
                    .isFalse();
            TenantContext asOwner = new TenantContext(tenant, owner.userId(), Role.ADMIN);
            assertThat(TenantScope.call(asOwner, () -> transactions.execute(status -> automation.pause()))
                            .changed())
                    .as("the business's own pause locks its row only, never the platform's")
                    .isTrue();
            assertThat(TenantScope.call(asOwner, () -> transactions.execute(status -> automation.resume()))
                            .changed())
                    .isTrue();
            operator.rollback();
            operator.setAutoCommit(true);
        }

        PlatformSwitch.set(postgres, true);
        boolean held = SystemScope.call(tenant, () -> transactions.execute(status -> automation.held()));
        assertThat(held).isTrue();
        AutomationSwitch.State seenByStaff = TenantScope.call(
                new TenantContext(tenant, staffUser, Role.STAFF),
                () -> transactions.execute(status -> automation.state()));
        assertThat(seenByStaff)
                .as("the business's own switch is untouched")
                .isEqualTo(new AutomationSwitch.State(false, null, null, true));
        assertThat(seenByStaff.held()).isTrue();
        assertThat(admin.sql("select automation_paused_at is null from northstar.tenants where id = :t")
                        .param("t", tenant)
                        .query(Boolean.class)
                        .single())
                .isTrue();
    }

    // Helpers

    /** platform_paused|has a time|changed, as the function answers. */
    private static String set(JdbcClient jdbc, Boolean paused, String operator, String reason) {
        return jdbc.sql(SET)
                .param("paused", paused, java.sql.Types.BOOLEAN)
                .param("operator", operator, java.sql.Types.VARCHAR)
                .param("reason", reason, java.sql.Types.VARCHAR)
                .query(String.class)
                .single();
    }

    /** from|to|operator|reason|login of the operator's changes, as app_admin reads them. */
    private static List<String> history(JdbcClient jdbc, String operator) {
        return jdbc.sql("""
                        select from_state || '|' || to_state || '|' || operator || '|' || reason || '|' || database_login
                        from northstar.platform_automation_changes where operator = :operator order by from_state desc""").param("operator", operator).query(String.class).list();
    }

    private boolean platformRunning() {
        return admin.sql("select paused_at is null from northstar.platform_automation")
                .query(Boolean.class)
                .single();
    }

    /** The role's privileges on the table, comma-separated, table-level or on any column. */
    private String privileges(String role, String table) {
        return admin.sql("""
                        select coalesce(string_agg(p, ',' order by p), '')
                        from unnest(array['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']) p
                        where has_table_privilege(:role, cast(:table as regclass), p)
                           or (p in ('SELECT', 'INSERT', 'UPDATE', 'REFERENCES')
                               and has_any_column_privilege(:role, cast(:table as regclass), p))""")
                .param("role", role)
                .param("table", table)
                .query(String.class)
                .single();
    }
}
