package com.northstar.workflow.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.workflow.LeadChangedConcurrentlyException;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;

/** The fixed codes a failed engine event records (step 3.4a), read from SQLSTATEs and classes, never messages. */
class EventFailuresTests {

    @Test
    void eachFailureHasItsFixedCode() {
        assertThat(EventFailures.code(sql("08006"))).isEqualTo(EventFailures.DATABASE_UNAVAILABLE);
        for (String state : new String[] {"40001", "40P01", "55P03", "23505"}) {
            assertThat(EventFailures.code(sql(state))).as(state).isEqualTo(EventFailures.DATABASE_CONFLICT);
        }
        assertThat(EventFailures.code(sql("57014"))).isEqualTo(EventFailures.DATABASE_TIMEOUT);
        assertThat(EventFailures.code(sql("P0001"))).isEqualTo(EventFailures.PROCESSING_FAILED);
        assertThat(EventFailures.code(new CannotGetJdbcConnectionException("no connection")))
                .isEqualTo(EventFailures.DATABASE_UNAVAILABLE);
        assertThat(EventFailures.code(new CannotAcquireLockException("lock")))
                .isEqualTo(EventFailures.DATABASE_CONFLICT);
        assertThat(EventFailures.code(new QueryTimeoutException("slow"))).isEqualTo(EventFailures.DATABASE_TIMEOUT);
        assertThat(EventFailures.code(new LeadChangedConcurrentlyException(UUID.randomUUID(), 3)))
                .isEqualTo(EventFailures.LEAD_CHANGED_CONCURRENTLY);
        assertThat(EventFailures.code(new IllegalStateException("a bug"))).isEqualTo(EventFailures.PROCESSING_FAILED);
    }

    @Test
    void aTenantContextFailureAnywhereInTheChainIsNeverRecorded() {
        assertThat(EventFailures.isTenantContextFailure(new MissingTenantContextException("none")))
                .isTrue();
        assertThat(EventFailures.isTenantContextFailure(
                        new IllegalStateException("wrapped", new MissingTenantContextException("none"))))
                .isTrue();
        assertThat(EventFailures.isTenantContextFailure(sql("40001"))).isFalse();
    }

    private static RuntimeException sql(String state) {
        return new UncategorizedSQLException("test", "select 1", new SQLException("test failure", state));
    }
}
