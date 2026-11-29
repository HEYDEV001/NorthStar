package com.northstar.workflow.internal;

import com.northstar.jobs.JobTenantException;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.workflow.LeadChangedConcurrentlyException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * The fixed code an engine event records when an attempt to process it fails (step 3.4a, workflow-spec.md section 10's
 * engine-event row). Every such failure is retried on the schedule; there is no permanent class, as the engine's own
 * work calls no provider. Read from the failure's SQLSTATE and class only, never its message, which may quote data.
 *
 * <ul>
 *   <li>{@value #DATABASE_UNAVAILABLE}: SQLSTATE class 08, or no connection;
 *   <li>{@value #DATABASE_CONFLICT}: serialization failure, deadlock, lock not available or a unique violation, or an
 *       optimistic lock failure;
 *   <li>{@value #DATABASE_TIMEOUT}: a cancelled statement;
 *   <li>{@value #LEAD_CHANGED_CONCURRENTLY}: the lead kept changing under the engine's move (P7, three attempts);
 *   <li>{@value #PROCESSING_FAILED}: anything else.
 * </ul>
 *
 * A missing or wrong tenant context is never recorded: the job fails loudly instead (P10).
 */
final class EventFailures {

    static final String DATABASE_UNAVAILABLE = "database_unavailable";
    static final String DATABASE_CONFLICT = "database_conflict";
    static final String DATABASE_TIMEOUT = "database_timeout";
    static final String LEAD_CHANGED_CONCURRENTLY = "lead_changed_concurrently";
    static final String PROCESSING_FAILED = "processing_failed";

    private static final Set<String> CONFLICT_STATES = Set.of("40001", "40P01", "55P03", "23505");
    private static final String QUERY_CANCELED = "57014";

    /** How deep the cause chain is followed, in case one loops. */
    private static final int MAX_CAUSES = 32;

    private EventFailures() {}

    static String code(Throwable failure) {
        String state = sqlState(failure);
        if (state != null) {
            if (state.startsWith("08")) return DATABASE_UNAVAILABLE;
            if (CONFLICT_STATES.contains(state)) return DATABASE_CONFLICT;
            if (QUERY_CANCELED.equals(state)) return DATABASE_TIMEOUT;
        }
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < MAX_CAUSES; depth++, cause = cause.getCause()) {
            if (cause instanceof LeadChangedConcurrentlyException) return LEAD_CHANGED_CONCURRENTLY;
            if (cause instanceof CannotCreateTransactionException
                    || cause instanceof CannotGetJdbcConnectionException
                    || cause instanceof SQLTransientConnectionException) {
                return DATABASE_UNAVAILABLE;
            }
            if (cause instanceof ConcurrencyFailureException) return DATABASE_CONFLICT;
            if (cause instanceof QueryTimeoutException) return DATABASE_TIMEOUT;
        }
        return PROCESSING_FAILED;
    }

    /** A missing or wrong tenant context anywhere in the cause chain: never recorded as an event failure. */
    static boolean isTenantContextFailure(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < MAX_CAUSES; depth++, cause = cause.getCause()) {
            if (cause instanceof MissingTenantContextException || cause instanceof JobTenantException) return true;
        }
        return false;
    }

    private static String sqlState(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < MAX_CAUSES; depth++, cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) return sql.getSQLState();
        }
        return null;
    }
}
