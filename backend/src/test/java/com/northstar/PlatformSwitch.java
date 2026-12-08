package com.northstar;

import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Test-only flips of the platform's automation switch (step 3.8d), committed so the app's claims and timer jobs see
 * them. {@link #set} runs it the way docs/staging-runbook.md does: postgres acting as app_admin, calling
 * northstar.set_platform_automation. The switch holds every business, so a test that pauses it must put it back with
 * {@link #reset} in an {@code @AfterEach}, whatever the test's outcome.
 */
public final class PlatformSwitch {

    private PlatformSwitch() {}

    /** Pauses (true) or resumes (false) the platform's automation as an operator; returns whether it changed. */
    public static boolean set(PostgresAdmin postgres, boolean paused) {
        TransactionTemplate transactions =
                new TransactionTemplate(new DataSourceTransactionManager(postgres.dataSource()));
        return Boolean.TRUE.equals(transactions.execute(status -> {
            postgres.jdbc().sql("set local role app_admin").update();
            return postgres.jdbc()
                    .sql("""
                            select changed
                            from northstar.set_platform_automation(:paused, 'Test operator', 'Test reason')""")
                    .param("paused", paused)
                    .query(Boolean.class)
                    .single();
        }));
    }

    /** Puts the platform's switch back to running, without a history row: a test's clean-up, never an operator's. */
    public static void reset(PostgresAdmin postgres) {
        postgres.jdbc()
                .sql("update northstar.platform_automation set paused_at = null")
                .update();
    }
}
