package com.northstar.integrations.internal;

import com.northstar.jobs.TenantJobHandler;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.TenantDirectory;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One tenant's Google connect attempts' sweep, run by the worker as the system actor in that tenant (step 6.2a;
 * integration-specs.md section 4), in one transaction:
 *
 * <ul>
 *   <li>expires started attempts whose state passed its 10 minutes, clearing the verifier;
 *   <li>fails attempts whose code passed its 10 minutes before the worker took it ({@value
 *       GoogleConnectAttempts#CODE_EXPIRED}), clearing the code: a final failure, so an ERROR line each;
 *   <li>fails exchanges still running after 15 minutes ({@value GoogleConnectAttempts#EXCHANGE_INTERRUPTED}): the worker
 *       stopped mid-exchange, and a credential it may have stored has no connection, so an ERROR line each;
 *   <li>deletes finished attempts more than 30 days old.
 * </ul>
 *
 * <p>Each failure is audited. Logs carry counts, attempt IDs and fixed codes only.
 */
@Component
public class TenantGoogleConnectSweeper extends TenantJobHandler<SweepTenantGoogleConnectAttempts> {

    private static final Logger log = LoggerFactory.getLogger(TenantGoogleConnectSweeper.class);

    private final GoogleConnectAttempts attempts;
    private final AuditTrail audit;
    private final TransactionTemplate transactions;

    TenantGoogleConnectSweeper(
            TenantDirectory tenants,
            GoogleConnectAttempts attempts,
            AuditTrail audit,
            PlatformTransactionManager transactionManager) {
        super(tenants);
        this.attempts = attempts;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    private record Swept(int expired, List<UUID> codesExpired, List<UUID> interrupted, int deleted) {}

    @Override
    protected void runForTenant(SweepTenantGoogleConnectAttempts request) {
        Swept swept = transactions.execute(status -> {
            int expired = attempts.expireStates();
            List<UUID> codes = attempts.failExpiredCodes();
            for (UUID id : codes) {
                audit.recordChange(
                        GoogleConnectHandler.FAILED,
                        GoogleConnect.TABLE,
                        id,
                        GoogleConnectAttempts.CODE_RECEIVED,
                        GoogleConnectAttempts.FAILED,
                        GoogleConnectAttempts.CODE_EXPIRED);
            }
            List<UUID> interrupted = attempts.failInterruptedExchanges();
            for (UUID id : interrupted) {
                audit.recordChange(
                        GoogleConnectHandler.FAILED,
                        GoogleConnect.TABLE,
                        id,
                        GoogleConnectAttempts.EXCHANGING,
                        GoogleConnectAttempts.FAILED,
                        GoogleConnectAttempts.EXCHANGE_INTERRUPTED);
            }
            return new Swept(expired, List.copyOf(codes), List.copyOf(interrupted), attempts.deleteOld());
        });
        for (UUID id : swept.codesExpired()) {
            log.error("google_connect.failed attempt_id={} code={} final=true", id, GoogleConnectAttempts.CODE_EXPIRED);
        }
        for (UUID id : swept.interrupted()) {
            log.error(
                    "google_connect.failed attempt_id={} code={} final=true",
                    id,
                    GoogleConnectAttempts.EXCHANGE_INTERRUPTED);
        }
        log.info(
                "google_connect.swept states_expired={} codes_expired={} interrupted={} deleted={}",
                swept.expired(),
                swept.codesExpired().size(),
                swept.interrupted().size(),
                swept.deleted());
    }
}
